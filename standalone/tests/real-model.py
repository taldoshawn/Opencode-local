"""Opt-in coding benchmarks with an isolated, loopback OpenAI-compatible model."""

import argparse
import base64
import hashlib
import json
import secrets
import selectors
import subprocess
import tempfile
import time
import urllib.request
from pathlib import Path
from urllib.parse import urlsplit


from benchmark_fixtures import FIXTURES
from benchmark_compare import PROTOCOL, LIMITS


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--native-dir", type=Path, required=True)
    parser.add_argument("--model", required=True)
    parser.add_argument("--model-revision", help="Exact model revision for comparison; operator supplied")
    parser.add_argument("--trial", type=int, default=1)
    parser.add_argument("--case", choices=sorted(FIXTURES), default="release-code")
    parser.add_argument("--base-url", default="http://127.0.0.1:48123/v1")
    args = parser.parse_args()
    if not 1 <= args.trial <= 100:
        parser.error("--trial must be between 1 and 100")
    address = urlsplit(args.base_url)
    if address.scheme != "http" or address.hostname not in {"127.0.0.1", "::1"} or address.path.rstrip("/") != "/v1":
        parser.error("--base-url must be a local loopback HTTP endpoint ending in /v1")
    if address.username or address.password or address.query or address.fragment:
        parser.error("Use an isolated endpoint without credentials, query or fragment")
    return args


def api(endpoint, password):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    credentials = base64.b64encode(f"opencode:{password}".encode()).decode()
    headers = {"Content-Type": "application/json", "Authorization": f"Basic {credentials}"}

    def call(path, payload=None):
        body = json.dumps(payload).encode() if payload is not None else None
        req = urllib.request.Request(endpoint + path, headers=headers, data=body)
        with opener.open(req, timeout=90) as response:
            data = response.read()
            return json.loads(data)["data"] if data else None

    return call


def execute(args):
    work = Path("work").resolve()
    work.mkdir(exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="real-model-", dir=work))
    project = root / "project"
    project.mkdir()
    fixture = FIXTURES[args.case]
    fixture.setup(project)
    subprocess.run(["git", "init", "-q", str(project)], check=True)
    password = secrets.token_urlsafe(24)
    model_ref = {"providerID": "fixture", "id": args.model}
    config = {
        "model": f"fixture/{args.model}",
        "providers": {"fixture": {
            "name": "Loopback fixture",
            "package": "@opencode/ai/providers/openai-compatible",
            "settings": {"baseURL": args.base_url.rstrip("/"), "apiKey": "fixture"},
            "models": {args.model: {"name": args.model, "limit": {"context": LIMITS["context"], "output": LIMITS["output"]}}},
        }},
        "agents": {"build": {"mode": "primary", "permissions": fixture.permissions()}},
    }
    config_file = root / "opencode.json"
    config_file.write_text(json.dumps(config), encoding="utf-8")
    native = args.native_dir.resolve()
    env = {
        "PATH": "/usr/bin:/bin", "HOME": str(root), "SHELL": "/bin/sh", "TMPDIR": str(root),
        "OPENCODE_CONFIG": str(config_file), "OPENCODE_PASSWORD": password,
        "OPENCODE_DISABLE_FFF": "1", "OPENCODE_DISABLE_FILEWATCHER": "1", "OPENCODE_DISABLE_MODELS_FETCH": "1",
        "OPENCODE_ANDROID_PTY": str(native / "libocpty.so"),
    }
    for name in ("config", "data", "cache", "state"):
        env[f"XDG_{name.upper()}_HOME"] = str(root / name)

    with (native / "libopencode.so").open("rb") as binary:
        engine_digest = hashlib.file_digest(binary, "sha256").hexdigest()
    started = time.monotonic()
    with (root / "engine-stderr.log").open("wb") as errors:
        engine = subprocess.Popen(
            [native / "libopencode.so", "serve", "--stdio"], cwd=project, env=env,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=errors,
        )
        try:
            with selectors.DefaultSelector() as selector:
                selector.register(engine.stdout, selectors.EVENT_READ)
                if not selector.select(90):
                    raise TimeoutError(f"Engine readiness timeout. Fixture directory: {root}")
                call = api(json.loads(engine.stdout.readline())["url"], password)
            summary = run_session(call, project, model_ref, fixture)
        finally:
            engine.stdin.close()
            try:
                engine.wait(timeout=15)
            except subprocess.TimeoutExpired:
                engine.kill()
                engine.wait()

    summary.update(protocol=PROTOCOL, model=args.model, model_revision=args.model_revision,
                   trial=args.trial, case=fixture.name, fixture_digest=fixture.digest(),
                   engine_digest=engine_digest, limits=LIMITS,
                   fixture_directory=str(root), elapsed_seconds=round(time.monotonic() - started, 2))
    print(json.dumps(summary, ensure_ascii=False))
    return summary["passed"]


def run_session(call, project, model_ref, fixture):
    session = call("/api/session", {})["id"]
    path = f"/api/session/{session}"
    call(f"{path}/model", {"model": model_ref})
    call(f"{path}/prompt", {"text": fixture.prompt})
    deadline = time.monotonic() + LIMITS["task_seconds"]
    assistant, errors = [], []
    latest, finished = {}, False
    while time.monotonic() < deadline:
        time.sleep(2)
        assistant = [message for message in call(f"{path}/message") if message.get("type") == "assistant"]
        errors = [message["error"] for message in assistant if message.get("error")]
        latest = assistant[0] if assistant else {}
        finish = latest.get("finish")
        finished = bool(latest.get("time", {}).get("completed") and finish and finish != "tool-calls")
        if finished or errors:
            break

    calls = []
    for message in reversed(assistant):
        for part in message.get("content", []):
            if part.get("type") != "tool":
                continue
            state = part.get("state", {})
            path_argument = (state.get("input") or part.get("input") or {}).get("path")
            calls.append((part.get("name"), state.get("status"), path_argument))
    observed = [(name, (project / path_argument).resolve()) for name, status, path_argument in calls
                if status == "completed" and isinstance(path_argument, str)]
    if fixture.name == "release-code":
        ordered = iter(observed)
        expected = [("read", project / "source.txt"), ("write", project / "result.txt"), ("read", project / "result.txt")]
        tool_sequence = all(operation in ordered for operation in expected)
    else:
        # Require an observed edit and a subsequent read of each modified file.
        def edited_and_checked(name):
            target = project / name
            positions = [i for i, (tool, file) in enumerate(observed) if file == target and tool in {"write", "edit"}]
            return bool(positions) and ("read", target) in observed[positions[-1]+1:]
        tool_sequence = all(edited_and_checked(name) for name in fixture.editable)
    streamed = any(message.get("time", {}).get("firstToken") and message.get("time", {}).get("streamed") for message in assistant)
    final_reply = bool(finished and any(part.get("type") == "text" and part.get("text") for part in latest.get("content", [])))
    validation = fixture.validate(project)
    return {"calls": calls, "independent_validation": validation,
            "tool_sequence_verified": tool_sequence, "streamed": streamed, "final_reply": final_reply, "errors": errors,
            "passed": tool_sequence and validation["passed"] and streamed and final_reply and not errors}



if __name__ == "__main__":
    raise SystemExit(0 if execute(arguments()) else 1)

"""Measure engine PSS with a deterministic loopback provider across JSC RAM hints.

Linux only. Requires a built host engine (--native-dir) and libocpty.so.
The fixture files are synthetic; no network calls leave loopback.
"""
import argparse
import base64
import gzip
import http.server
import json
import os
import pathlib
import secrets
import selectors
import subprocess
import threading
import time
import urllib.request

CALLS = [
    ("code_intel", {"files": ["main.ts", "math.ts"], "action": "symbols"}),
    ("code_intel", {"files": ["main.ts", "math.ts"], "action": "map"}),
    ("code_intel", {"files": ["main.ts", "math.ts"], "action": "references", "line": 2, "column": 15}),
    ("code_intel", {"files": ["main.ts", "math.ts"], "action": "definition", "line": 2, "column": 37}),
    ("code_intel", {"files": ["main.ts", "math.ts"], "action": "diagnostics"}),
    ("code_intel", {"files": ["math.ts", "main.ts"], "action": "impact"}),
    ("code_intel", {"files": ["math.ts", "main.ts"], "action": "callers", "line": 1, "column": 17, "budgetBytes": 1024}),
    ("code_intel", {"files": ["main.ts", "math.ts"], "action": "callees", "line": 2, "column": 10, "budgetBytes": 1024}),
    ("code_intel", {"files": ["Sample.java"], "action": "symbols"}),
    ("code_intel", {"files": ["Sample.kt"], "action": "symbols"}),
    ("code_intel", {"files": ["sample.py"], "action": "symbols"}),
    ("code_intel", {"files": ["sample.rs"], "action": "symbols"}),
    ("code_intel", {"files": ["Sample.java", "Sample.kt", "sample.py", "sample.rs"], "action": "map"}),
]
FILES = {
    "main.ts": "import {twice} from './math'\nfunction calc(value:number){ return twice(value) }\n",
    "math.ts": "export function twice(x:number){ return x*2 }\n",
    "Sample.java": "import java.util.List; class Sample { void check() {} }",
    "Sample.kt": "import kotlin.math.PI\nclass Sample { fun check() = PI }",
    "sample.py": "import os\nclass Sample:\n    def check(self):\n        return os.name\n",
    "sample.rs": "use std::time::Duration; struct Sample; fn check() {}",
}
VARIANTS = [
    ("default", {}),
    ("force512", {"BUN_JSC_forceRAMSize": str(512 * 1024 * 1024)}),
    ("force384", {"BUN_JSC_forceRAMSize": str(384 * 1024 * 1024)}),
    ("force256", {"BUN_JSC_forceRAMSize": str(256 * 1024 * 1024)}),
    ("force192", {"BUN_JSC_forceRAMSize": str(192 * 1024 * 1024)}),
    ("force128", {"BUN_JSC_forceRAMSize": str(128 * 1024 * 1024)}),
]


class Model(http.server.BaseHTTPRequestHandler):
    requests = []

    def log_message(self, *args):
        pass

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.headers.get("Content-Encoding") == "gzip":
            raw = gzip.decompress(raw)
        body = json.loads(raw)
        type(self).requests.append(body)
        results = [m for m in body.get("messages", []) if m.get("role") == "tool"]
        k = len(results)
        if body.get("tools") and k < len(CALLS):
            name, params = CALLS[k]
            delta = {"role": "assistant", "tool_calls": [{
                "index": 0, "id": "fixture-tool-" + str(k), "type": "function",
                "function": {"name": name, "arguments": json.dumps(params)},
            }]}
            finish = "tool_calls"
        else:
            delta = {"role": "assistant", "content": "FIXTURE_REPLY_OK"}
            finish = "stop"
        if body.get("stream"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            for d, f in [(delta, None), ({}, finish)]:
                frame = {"id": "fixture-chat-1", "object": "chat.completion.chunk", "created": 1,
                         "model": "fixture", "choices": [{"index": 0, "delta": d, "finish_reason": f}]}
                self.wfile.write(("data: " + json.dumps(frame) + "\n\n").encode())
                self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        else:
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"id": "fixture", "object": "chat.completion", "created": 1, "model": "fixture",
                                         "choices": [{"index": 0, "message": delta, "finish_reason": finish}],
                                         "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}).encode())


def pss_kib(pid):
    values = {}
    for line in pathlib.Path(f"/proc/{pid}/smaps_rollup").read_text().splitlines():
        if ":" in line:
            key, value = line.split(":", 1)
            if key in ("Pss", "Pss_Anon", "Pss_File", "Pss_Shmem", "Rss"):
                values[key] = int(value.strip().split()[0])
    return values


def wait_for(pattern, text, timeout=120):
    start = time.monotonic()
    while time.monotonic() - start < timeout:
        if pattern in text:
            return True
        time.sleep(0.1)
    return False


def run_variant(native, model_port, base_root, label, extra_env, repeat):
    base = base_root / f"{label}-{repeat}"
    if base.exists():
        import shutil
        shutil.rmtree(base)
    root = base / "project"
    root.mkdir(parents=True)
    (base / "opencode.json").write_text(json.dumps({
        "model": "fixture/chat",
        "providers": {"fixture": {
            "name": "Loopback fixture",
            "package": "@opencode/ai/providers/openai-compatible",
            "settings": {"baseURL": f"http://127.0.0.1:{model_port}/v1", "apiKey": "local-fixture-key"},
            "models": {"chat": {"name": "Fixture", "limit": {"context": 16384, "output": 1024}}},
        }},
    }))
    for name, text in FILES.items():
        (root / name).write_text(text, encoding="utf-8")
    subprocess.run(["git", "init", "-q", str(root)], check=True)
    password = secrets.token_urlsafe(24)
    env = {
        "PATH": "/usr/bin:/bin", "HOME": str(base), "SHELL": "/bin/sh", "TMPDIR": str(base),
        "XDG_CONFIG_HOME": str(base / "config"), "XDG_DATA_HOME": str(base / "data"),
        "XDG_STATE_HOME": str(base / "state"), "XDG_CACHE_HOME": str(base / "cache"),
        "OPENCODE_PASSWORD": password, "OPENCODE_CONFIG": str(base / "opencode.json"),
        "OPENCODE_ANDROID_PTY": str((native / "libocpty.so").resolve()),
        "OPENCODE_DISABLE_FFF": "1", "OPENCODE_DISABLE_FILEWATCHER": "1",
        "OPENCODE_DISABLE_MODELS_FETCH": "1", "LANG": "C.UTF-8", "TERM": "xterm-256color",
    }
    env.update(extra_env)
    Model.requests = []
    started = time.monotonic()
    with (base / "engine-stderr.log").open("wb") as errors:
        process = subprocess.Popen(
            [str((native / "libopencode.so").resolve()), "serve", "--stdio"],
            cwd=root, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=errors,
        )
        try:
            with selectors.DefaultSelector() as selector:
                selector.register(process.stdout, selectors.EVENT_READ)
                assert selector.select(120), "Engine readiness timeout"
                endpoint = json.loads(process.stdout.readline())["url"]
            credential = base64.b64encode(("opencode:" + password).encode()).decode()
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

            def api(path, payload=None):
                request = urllib.request.Request(
                    endpoint + path,
                    headers={"Authorization": "Basic " + credential, "Content-Type": "application/json"},
                    data=json.dumps(payload).encode() if payload is not None else None,
                )
                with opener.open(request, timeout=120) as response:
                    data = response.read()
                    return json.loads(data)["data"] if data else None

            time.sleep(1)
            ready = pss_kib(process.pid)
            session = api("/api/session", {})["id"]
            api(f"/api/session/{session}/model", {"model": {"providerID": "fixture", "id": "chat"}})
            api(f"/api/session/{session}/prompt", {"text": "Exercise the local analysis fixture, then reply."})
            peak = dict(ready)
            rendered = ""
            deadline = time.monotonic() + 75
            finished = False
            while time.monotonic() < deadline:
                time.sleep(0.2)
                current = pss_kib(process.pid)
                if current.get("Pss", 0) > peak.get("Pss", 0):
                    peak = current
                messages = api(f"/api/session/{session}/message") or []
                assistant = [m for m in messages if m.get("type") == "assistant"]
                rendered = json.dumps(assistant, ensure_ascii=False)
                parts = [p for m in assistant for p in m.get("content", []) if isinstance(p, dict)]
                completed = [p for p in parts if p.get("type") == "tool" and p.get("state", {}).get("status") == "completed"]
                final = any(p.get("type") == "text" and "FIXTURE_REPLY_OK" in p.get("text", "") for p in parts)
                if final:
                    finished = True
                    break
            elapsed = round(time.monotonic() - started, 2)
            settled = pss_kib(process.pid) if process.poll() is None else {"Pss": 0}
            passed = finished and "FIXTURE_REPLY_OK" in rendered and len(completed) == len(CALLS)
            return {
                "variant": label, "repeat": repeat, "passed": passed, "elapsed_s": elapsed,
                "tool_calls": len(completed) if finished else 0,
                "pss_ready_kib": ready["Pss"], "pss_peak_kib": peak["Pss"], "pss_settled_kib": settled["Pss"],
                "rss_settled_kib": settled.get("Rss"),
                "env": extra_env, "requests": len(Model.requests),
            }
        finally:
            process.stdin.close()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--native-dir", type=pathlib.Path, required=True)
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--variants", default="")
    args = parser.parse_args()
    if not 1 <= args.repeat <= 10:
        parser.error("repeat must be 1..10")
    native = args.native_dir.resolve()
    assert (native / "libopencode.so").is_file(), "missing libopencode.so"
    assert (native / "libocpty.so").is_file(), "missing libocpty.so"
    root = pathlib.Path("work") / "engine-memory"
    root.mkdir(parents=True, exist_ok=True)
    model = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Model)
    thread = threading.Thread(target=model.serve_forever, daemon=True)
    thread.start()
    wanted = [name for name in args.variants.split(",") if name] if args.variants else None
    rows = []
    try:
        for repeat in range(args.repeat):
            for label, extra in VARIANTS:
                if wanted and label not in wanted:
                    continue
                try:
                    row = run_variant(native, model.server_port, root, label, extra, repeat)
                except Exception as error:
                    row = {"variant": label, "repeat": repeat, "passed": False, "error": repr(error), "env": extra}
                rows.append(row)
                print("ENGINE_MEMORY " + json.dumps(row, ensure_ascii=False), flush=True)
    finally:
        model.shutdown()
    print("ENGINE_MEMORY_SUMMARY " + json.dumps(rows, ensure_ascii=False), flush=True)
    return 0 if rows and any(row.get("passed") for row in rows) else 1


if __name__ == "__main__":
    raise SystemExit(main())

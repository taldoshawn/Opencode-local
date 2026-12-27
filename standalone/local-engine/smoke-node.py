#!/usr/bin/env python3
"""Host smoke test for the relinked Node engine bundle.

Usage: smoke-node.py <bundle-directory> [--node PATH] [--timeout SECONDS]
Boots `main.mjs serve --stdio`, reads the ready line, checks /api/info,
creates and reads back a session, deletes it and stops the process.
"""
import argparse
import base64
import json
import os
import pathlib
import queue
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request


def request(opener, url, password, method="GET", payload=None, timeout=20.0):
    headers = {"Authorization": "Basic " + base64.b64encode(f"opencode:{password}".encode()).decode()}
    data = None
    if payload is not None:
        data = json.dumps(payload).encode()
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with opener.open(req, timeout=timeout) as response:
            raw = response.read()
            return response.status, raw.decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        raw = error.read(4096).decode("utf-8", "replace")
        return error.code, raw


def parse_json(body, label):
    try:
        value = json.loads(body)
    except json.JSONDecodeError as error:
        raise SystemExit(f"{label}: not JSON ({error}): {body[:400]!r}")
    if not isinstance(value, dict):
        raise SystemExit(f"{label}: expected an object: {body[:400]!r}")
    return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", help="directory produced by relink-node.py")
    parser.add_argument("--node", default=os.environ.get("OC_NODE", "node"))
    parser.add_argument("--timeout", type=float, default=120.0)
    args = parser.parse_args()
    bundle = pathlib.Path(args.bundle).resolve()
    if not (bundle / "main.mjs").is_file():
        raise SystemExit(f"bundle missing main.mjs: {bundle}")

    password = secrets.token_urlsafe(24)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with tempfile.TemporaryDirectory(prefix="oc-engine-smoke-") as directory:
        tmp = pathlib.Path(directory)
        home = tmp / "home"
        workspace = tmp / "workspace"
        for folder in (home, workspace, tmp / "tmp", home / ".config", home / ".local/share", home / ".local/state", tmp / "cache"):
            folder.mkdir(parents=True, exist_ok=True)
        env = {
            "HOME": str(home),
            "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
            "TMPDIR": str(tmp / "tmp"),
            "XDG_CONFIG_HOME": str(home / ".config"),
            "XDG_DATA_HOME": str(home / ".local/share"),
            "XDG_STATE_HOME": str(home / ".local/state"),
            "XDG_CACHE_HOME": str(tmp / "cache"),
            "SHELL": "/bin/sh",
            "OPENCODE_PASSWORD": password,
            "OPENCODE_DISABLE_FFF": "1",
            "OPENCODE_DISABLE_FILEWATCHER": "1",
            "OPENCODE_DISABLE_MODELS_FETCH": "1",
            "NODE_USE_ENV_PROXY": "1",
            "NO_PROXY": "127.0.0.1,localhost,::1",
        }
        if os.environ.get("OC_TOOLS_HOME"):
            env["OC_TOOLS_HOME"] = os.environ["OC_TOOLS_HOME"]
        stderr_path = tmp / "stderr.log"
        command = [args.node, "--no-warnings", str(bundle / "main.mjs"), "serve", "--stdio", "--hostname", "127.0.0.1", "--port", "0"]
        lines = queue.Queue()

        def pump(stream):
            try:
                for line in stream:
                    lines.put(line.rstrip("\n"))
            finally:
                lines.put(None)

        stderr_file = stderr_path.open("wb")
        process = subprocess.Popen(command, cwd=workspace, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=stderr_file, text=True, bufsize=1)
        threading.Thread(target=pump, args=(process.stdout,), daemon=True).start()
        extra = []
        url = None
        try:
            deadline = time.monotonic() + args.timeout
            while time.monotonic() < deadline:
                try:
                    line = lines.get(timeout=max(0.1, min(1.0, deadline - time.monotonic())))
                except queue.Empty:
                    if process.poll() is not None:
                        break
                    continue
                if line is None:
                    break
                try:
                    ready = json.loads(line)
                except json.JSONDecodeError:
                    extra.append(line)
                    continue
                if isinstance(ready, dict) and isinstance(ready.get("url"), str):
                    url = ready["url"]
                    break
                extra.append(line)
            if url is None:
                raise SystemExit(f"engine did not print a ready url (exit={process.poll()}): stdout={extra[-5:]!r}")
            base = url.rstrip("/")
            print(f"ready: {url}")
            status, body = request(opener, f"{base}/api/info", password)
            if status != 200:
                raise SystemExit(f"GET /api/info -> {status}: {body[:400]}")
            info = parse_json(body, "/api/info")
            if not isinstance(info.get("version"), str) or not info["version"] or not isinstance(info.get("pid"), int) or info["pid"] <= 0:
                raise SystemExit(f"/api/info has unexpected fields: {body[:400]}")
            print(f"info: version={info['version']} pid={info['pid']}")
            status, body = request(opener, f"{base}/api/session", password, "POST", {"title": "Node engine smoke"})
            if status != 200:
                raise SystemExit(f"POST /api/session -> {status}: {body[:400]}")
            created = parse_json(body, "POST /api/session").get("data")
            session = created.get("id") if isinstance(created, dict) else None
            if not isinstance(session, str) or not session:
                raise SystemExit(f"POST /api/session returned no session id: {body[:400]}")
            status, body = request(opener, f"{base}/api/session/{session}", password)
            if status != 200:
                raise SystemExit(f"GET /api/session/{session} -> {status}: {body[:400]}")
            fetched = parse_json(body, "GET /api/session").get("data")
            if not isinstance(fetched, dict) or fetched.get("id") != session:
                raise SystemExit(f"GET /api/session/{session} returned a different session: {body[:400]}")
            status, body = request(opener, f"{base}/api/session/{session}", password, "DELETE")
            if status not in (200, 204, 404):
                raise SystemExit(f"DELETE /api/session/{session} -> {status}: {body[:400]}")
            print(f"session: created, read and deleted ({session})")
        finally:
            try:
                if process.stdin:
                    process.stdin.close()
            except OSError:
                pass
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=10)
            stderr_file.close()
            stderr = stderr_path.read_text("utf-8", "replace").strip()
            if extra:
                print("extra stdout:", " | ".join(extra[-5:])[:400])
            if stderr:
                print("stderr:", stderr[-1200:])
    print("Node engine smoke OK")


if __name__ == "__main__":
    main()

"""Run an Android client against the real Linux build through adb reverse."""
import json
import os
from pathlib import Path
import selectors
import subprocess
import sys
import tempfile

def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=120)

with tempfile.TemporaryDirectory() as home:
    env = dict(PATH="/usr/bin:/bin", HOME=home, TMPDIR=home, SHELL="/bin/sh",
               OPENCODE_PASSWORD="fixture-only", OPENCODE_DISABLE_MODELS_FETCH="1",
               OPENCODE_DISABLE_FFF="1", OPENCODE_DISABLE_FILEWATCHER="1")
    engine = subprocess.Popen([Path(sys.argv[1]).resolve(), "serve", "--stdio"],
                              cwd=home, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    try:
        with selectors.DefaultSelector() as selector:
            selector.register(engine.stdout, selectors.EVENT_READ)
            if not selector.select(75):
                raise TimeoutError("Engine did not signal readiness")
        url = json.loads(engine.stdout.readline())["url"]
        port = int(url.rsplit(":", 1)[1])
        adb("reverse", "tcp:44117", f"tcp:{port}")
        try:
            report = adb("shell", "am", "instrument", "-w", "-e", "class",
                         "ai.opencode.app.local.EngineInstrumentedTest#remoteEngineSession,"
                         "ai.opencode.app.local.WorkspaceInstrumentedTest#marksAreIsolatedAndRemovedAfterConfirmedDeletion",
                         "-e", "remoteFixture", "true",
                         "ai.opencode.standalone.recovery.test/androidx.test.runner.AndroidJUnitRunner")
            print(report)
            if "OK (2 tests)" not in report:
                raise RuntimeError("Instrumentation failed")
        finally:
            adb("reverse", "--remove", "tcp:44117")
    finally:
        engine.stdin.close()
        try:
            engine.wait(timeout=10)
        except subprocess.TimeoutExpired:
            engine.kill()
            engine.wait()

"""Verify account-scoped OpenRouter model discovery against a local HTTP fixture."""

import argparse
import base64
import http.server
import json
import os
from pathlib import Path
import selectors
import subprocess
import tempfile
import threading
import time
import urllib.request


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('engine', type=Path)
parser.add_argument('--qemu', type=Path)
parser.add_argument('--bionic-root', type=Path)
args = parser.parse_args()
if bool(args.qemu) != bool(args.bionic_root):
    parser.error('--qemu and --bionic-root must be supplied together')

glm53, latest = 'z-ai/glm-5.3:free', '~z-ai/glm-latest:free'
new_id = 'vendor/future-release:free'
effort_id = 'vendor/future-reasoning:free'
published = threading.Event()
requests = []
bridge_token = 'Bearer ' + 'A' * 43


def chat(model_id):
    return {
        'id': model_id, 'name': model_id, 'created': 1787151053,
        'architecture': {'input_modalities': ['text'], 'output_modalities': ['text']},
        'supported_parameters': ['tools'] + (['reasoning_effort'] if model_id != new_id else []),
        'pricing': {'prompt': '0', 'completion': '0'}, 'context_length': 1048576,
        'top_provider': {'max_completion_tokens': 943718},
        'endpoints': ['/api/v1/chat/completions'],
    }


class Fixture(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, result):
        payload = json.dumps(result).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path != '/v1/models/user?output_modalities=all':
            self.send_error(404)
            return
        if self.headers.get('Authorization') != 'Bearer fixture-key':
            self.send_error(401)
            return
        models = [glm53, new_id, effort_id] if published.is_set() else [glm53, latest]
        requests.append(models)
        self.reply({'data': [chat(model) for model in models]})

    def do_POST(self):
        if self.path != '/mcp' or self.headers.get('Authorization') != bridge_token:
            self.send_error(401)
            return
        request = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        if request['method'].startswith('notifications/'):
            self.send_response(202)
            self.end_headers()
            return
        result = {'tools': []}
        if request['method'] == 'initialize':
            result = {'protocolVersion': '2025-03-26', 'capabilities': {'tools': {}},
                      'serverInfo': {'name': 'Catalog fixture', 'version': '1'}}
        self.reply({'jsonrpc': '2.0', 'id': request['id'], 'result': result})


def until(fn, seconds):
    start = time.monotonic()
    while time.monotonic() - start < seconds:
        result = fn()
        if result:
            return result
        time.sleep(.25)
    raise AssertionError('Catalog refresh timed out')


with tempfile.TemporaryDirectory(prefix='openrouter-refresh-') as state, \
        http.server.ThreadingHTTPServer(('127.0.0.1', 0), Fixture) as fixture:
    threading.Thread(target=fixture.serve_forever, daemon=True).start()
    root = Path(state)
    project = root / 'project'
    project.mkdir()
    subprocess.run(['git', 'init', '-q', str(project)], check=True)
    origin = f'http://127.0.0.1:{fixture.server_port}'
    config = {
        'providers': {'openrouter': {'settings': {'baseURL': origin + '/v1', 'apiKey': 'fixture-key'}}},
        'mcp': {'servers': {'android_device': {'type': 'remote', 'url': origin + '/mcp',
                'headers': {'Authorization': bridge_token}, 'oauth': False, 'protocol': 'legacy'}}},
    }
    env = {key: str(root / key) for key in ('XDG_CONFIG_HOME', 'XDG_DATA_HOME', 'XDG_STATE_HOME', 'XDG_CACHE_HOME')}
    env.update(PATH=os.defpath, HOME=state, TMPDIR=state, SHELL='/bin/sh', OC_ANDROID_MANAGED='1',
               OPENCODE_PASSWORD='fixture-lease', OPENCODE_CONFIG_CONTENT=json.dumps(config),
               OPENCODE_DISABLE_FILEWATCHER='1', OPENCODE_DISABLE_FFF='1', OPENCODE_DISABLE_MODELS_FETCH='1')
    command = [str(args.engine.resolve()), 'serve', '--stdio']
    if args.qemu:
        command = [str(args.qemu.resolve()), '-L', str(args.bionic_root.resolve()),
                   '-E', 'LD_LIBRARY_PATH=/apex/com.android.runtime/lib64/bionic', *command]
        env['BUN_JSC_useJIT'] = 'false'
    with (root / 'engine.log').open('w+') as log:
        engine = subprocess.Popen(command, cwd=project, env=env,
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=log)
        try:
            with selectors.DefaultSelector() as ready:
                ready.register(engine.stdout, selectors.EVENT_READ)
                assert ready.select(90 if args.qemu else 45), 'Engine readiness timeout'
                url = json.loads(engine.stdout.readline())['url']
            headers = {'Authorization': 'Basic ' + base64.b64encode(b'opencode:fixture-lease').decode(),
                       'Content-Type': 'application/json'}
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

            def api(path, data=None):
                payload = json.dumps(data).encode() if data is not None else None
                request = urllib.request.Request(url + path, data=payload, headers=headers)
                return opener.open(request, timeout=120 if args.qemu else 10)

            def catalog(expected):
                with api('/api/model') as result:
                    current = {model['id']: model for model in json.load(result)['data']
                               if model['providerID'] == 'openrouter' and model['enabled']}
                return current if set(current) == set(expected) else None

            initial = until(lambda: catalog([glm53, latest]), 120 if args.qemu else 15)
            assert all(m['cost'][0]['input'] == m['cost'][0]['output'] == 0 for m in initial.values())
            assert all(m['capabilities']['tools'] and m['variants'] for m in initial.values())
            assert all(m['limit']['context'] == 1048576 for m in initial.values())
            with api('/api/session', {}) as result:
                session = json.load(result)['data']['id']
            model_ref = {'providerID': 'openrouter', 'id': latest}
            with api(f'/api/session/{session}/model', {'model': model_ref}):
                pass
            with api(f'/api/session/{session}') as result:
                selected = json.load(result)['data']['model']
            assert all(selected[key] == value for key, value in model_ref.items()), selected
            print('Both free GLMs resolved and GLM Latest was selected by its exact ID.', flush=True)

            event = threading.Event()

            def observe():
                try:
                    request = urllib.request.Request(url + '/api/event?types=model.updated', headers=headers)
                    with opener.open(request, timeout=120 if args.qemu else 45) as stream:
                        for line in stream:
                            if b'"type":"model.updated"' in line and catalog([glm53, new_id, effort_id]):
                                event.set()
                                return
                except (OSError, ValueError):
                    return

            threading.Thread(target=observe, daemon=True).start()
            published.set()
            refreshed = until(lambda: catalog([glm53, new_id, effort_id]), 100 if args.qemu else 42)
            assert refreshed[new_id]['capabilities']['tools'] and refreshed[new_id]['variants'] == []
            assert refreshed[glm53]['variants']
            assert refreshed[effort_id]['capabilities']['tools']
            assert refreshed[effort_id]['variants'] == [
                {'id': level, 'settings': {'reasoning': {'effort': level}}}
                for level in ('low', 'medium', 'high')
            ], refreshed[effort_id]['variants']
            assert event.wait(15 if args.qemu else 5), 'Catalog refresh did not publish model.updated'
            assert len(requests) >= 2 and requests[-1] == [glm53, new_id, effort_id], requests
            print('New release appeared and the withdrawn model disappeared without restarting the engine.', flush=True)
        except BaseException:
            log.seek(0)
            print(log.read()[-6000:])
            raise
        finally:
            engine.terminate()
            try:
                engine.wait(timeout=5)
            except subprocess.TimeoutExpired:
                engine.kill()
                engine.wait()
            fixture.shutdown()

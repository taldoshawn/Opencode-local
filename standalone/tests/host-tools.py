"""Run an isolated engine fixture on Linux or QEMU/Bionic with the host shell.
The provider is a deterministic test fixture. No external API is called.
The patch case uses a model identifier that selects the upstream Patch tool.
"""
import os, pathlib, subprocess, threading, http.server, json, time, selectors, urllib.request, urllib.error, base64, gzip, argparse, tempfile
parser = argparse.ArgumentParser(description='Local deterministic protocol test for standalone/engine')
parser.add_argument('--native-dir', type=pathlib.Path, required=True)
parser.add_argument('--qemu', type=pathlib.Path)
parser.add_argument('--bionic-root', type=pathlib.Path)
wait_cases = ('github_wait_restart', 'apklint_wait_restart', 'wait_cancel', 'wait_revoked', 'wait_reapprove', 'wait_compaction')
parser.add_argument('case', choices=['checks','goal_review','intel','edit', 'loop', 'rollback', 'patch', 'background', 'syntax', 'review', 'permissions', 'checkpoint', 'write_checkpoint', 'shell_environment', 'loop_descriptions', 'loop_repair', 'communication', 'provider_quota', 'provider_transient', 'provider_long_wait', *wait_cases])
args = parser.parse_args()
if bool(args.qemu) != bool(args.bionic_root):
    parser.error('--qemu and --bionic-root must be supplied together')
fixture_parent = pathlib.Path('work').resolve()
fixture_parent.mkdir(exist_ok=True)
base = pathlib.Path(tempfile.mkdtemp(prefix='chat-fixture-', dir=fixture_parent))
root = base / 'project'
root.mkdir()
print('FIXTURE_CASE', args.case, 'ROOT', root, flush=True)
subprocess.run(['git', 'init', '-q', str(root)], check=True)
if args.case in ('review', 'permissions'):
    (root / 'changed.txt').write_text('Expected value was removed.\n')
if args.case == 'checkpoint':
    (root / 'original.txt').write_text('before\n')
    (root / 'deleted.txt').write_text('keep me\n')
if args.case == 'write_checkpoint':
    (root / 'existing.txt').write_text('before\n')
if args.case == 'checks':
    (root / 'file.txt').write_text('source\n')
    (root / 'pkg').mkdir()
    (root / 'pkg' / 'only.txt').write_text('nested\n')
if args.case == 'goal_review':
    (root / 'goal.py').write_text('def calculate_total(): return 42\n')
requests = []
wait_is_apk = args.case == 'apklint_wait_restart'
wait_tool = 'apklint_wait' if wait_is_apk else 'github_action_wait'
wait_field = 'id' if wait_is_apk else 'url'
wait_target = 'c1086627-6a04-40b7-aa94-37f924ab54a8' if wait_is_apk else 'https://github.com/openai/codex/actions/runs/1234'
wait_args = {wait_field: wait_target}
wait_release = threading.Event()
wait_cancelled = threading.Event()
wait_calls = []
wait_errors = []
wait_token = 'Bearer ' + 'A' * 43


class DeviceBridge(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != '/mcp' or self.headers.get('Authorization') != wait_token:
            self.send_error(401)
            return
        request = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        method = request['method']
        if method.startswith('notifications/'):
            if method == 'notifications/cancelled' and request['params']['requestId'] in wait_calls:
                wait_cancelled.set()
            self.send_response(202)
            self.end_headers()
            return
        if method == 'initialize':
            result = {'protocolVersion': '2025-03-26', 'capabilities': {'tools': {}},
                      'serverInfo': {'name': 'Fixture device bridge', 'version': '1'}}
        elif method == 'tools/list':
            result = {'tools': [{'name': wait_tool, 'description': 'Observe the fixture operation',
                                'inputSchema': {'type': 'object', 'properties': {wait_field: {'type': 'string'}},
                                                'required': [wait_field]}}]}
        elif method == 'tools/call' and request['params'] == {'name': wait_tool, 'arguments': wait_args}:
            wait_calls.append(request['id'])
            wait_release.wait(120)
            data = {'id': wait_target, 'stage': 'done'} if wait_is_apk else {'html_url': wait_target, 'finished': True, 'conclusion': 'success'}
            data['proof'] = 'ANDROID_WAIT_ACTUAL_RESULT'
            result = {'content': [{'type': 'text', 'text': json.dumps(data)}]}
        else:
            wait_errors.append(request)
            self.send_error(400)
            return
        response = json.dumps({'jsonrpc': '2.0', 'id': request['id'], 'result': result}).encode()
        try:
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(response)))
            self.end_headers()
            self.wfile.write(response)
        except (BrokenPipeError, ConnectionResetError):
            pass


background_command = (
    'i=0; while [ ! -e .git/fixture-release ] && [ "$i" -lt 200 ]; '
    'do sleep 0.1; i=$((i+1)); done; test -e .git/fixture-release && printf BACKGROUND_RESULT_OK'
)
import hashlib
sample = "import {twice} from './math'\nfunction calc(value:number){ return twice(value) }\n"
if args.case == 'intel':
    (root / 'main.ts').write_text(sample)
    (root / 'math.ts').write_text("export function twice(x:number){ return x*2 }\n")
syntax_sources = {
    "Sample.java": "import java.util.List; class Sample { void check() {} }",
    "Sample.kt": "import kotlin.math.PI\nclass Sample { fun check() = PI }",
    "sample.py": "import os\nclass Sample:\n    def check(self):\n        return os.name\n",
    "sample.rs": "use std::time::Duration; struct Sample; fn check() {}",
}
if args.case == 'syntax':
    for name, source in syntax_sources.items():
        (root / name).write_text(source)
    (root / 'broken.py').write_text('def invalid(')
    (root / 'utility.py').write_text('def total(): return 42\n')
    (root / 'service.py').write_text('from utility import total\n')
    (root / 'client.py').write_text('from service import total\n')
syntax = [
    ('code_intel', {'files': list(syntax_sources), 'action': action, **extras})
    for action, extras in [('symbols', {}), ('map', {}), ('identifier_occurrences', {'symbol': 'check'})]
] + [
    ('code_intel', {'files': ['broken.py'], 'action': 'diagnostics'}),
    ('code_intel', {'files': ['Sample.kt'], 'action': 'rename_local', 'newName': 'changed'}),
    ('code_intel', {'files': list(syntax_sources), 'action': 'symbol_candidates', 'symbol': 'check'}),
    ('code_intel', {'files': ['utility.py', 'service.py', 'client.py'], 'action': 'module_candidates', 'moduleRoot': str(root), 'budgetBytes': 1024}),
]
intel = [('code_intel', dict(files=['main.ts','math.ts'],action=action,**opts)) for action,opts in [
    ('symbols',{}), ('map',{}), ('references',dict(line=2,column=15)),
    ('definition',dict(line=2,column=37)), ('diagnostics',{}),
    ('rename_local',dict(line=2,column=15,newName='amount',revision=hashlib.sha256(sample.encode()).hexdigest())),
    ('impact',{})
]]
intel[-1][1]['files'] = ['math.ts', 'main.ts']
intel += [('code_intel', {'files': ['math.ts', 'main.ts'], 'action': 'callers', 'line': 1, 'column': 17, 'budgetBytes': 1024}),
          ('code_intel', {'files': ['main.ts', 'math.ts'], 'action': 'callees', 'line': 2, 'column': 10, 'budgetBytes': 1024})]
if args.case == 'communication':
    (root / 'result.txt').write_text('evidência local\n')
if args.case == 'loop':
    (root / 'quotes.py').write_text('‘olá’')
model_name = 'gpt-5-fixture' if args.case in ('rollback', 'patch', 'checkpoint') else 'chat'

class Model(http.server.BaseHTTPRequestHandler):

    def log_message(self, *a):
        pass

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get('Content-Length', 0)))
        if self.headers.get('Content-Encoding') == 'gzip':
            raw = gzip.decompress(raw)
        body = json.loads(raw)
        requests.append(body)
        if body.get('tools') and (args.case in ('provider_quota', 'provider_long_wait') or (args.case == 'provider_transient' and sum(bool(r.get('tools')) for r in requests) == 1)):
            self.send_response(429)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Retry-After', '1800' if args.case == 'provider_long_wait' else '1')
            self.end_headers()
            self.wfile.write(json.dumps({'error': {'type': 'insufficient_quota' if args.case == 'provider_quota' else 'rate_limit_exceeded', 'message': 'fixture provider refusal'}}).encode())
            return
        tools = [t.get('function', {}).get('name') for t in body.get('tools', [])]
        print('MODEL_REQUEST', self.path, 'tools', tools, flush=True)
        messages = [m for m in body.get('messages', []) if m.get('role') == 'tool']
        if messages:
            print('RESULT', str(messages[-1])[:400], flush=True)
        calls = {'checks':[
            ('task_checks', {'steps':[
                {'id':'build','command':'printf ready','inputs':['file.txt'],'criterion':'Exit 0','priority':30},
                {'id':'test','command':'test -f only.txt','after':['build'],'workdir':'pkg'},
            ]}),
            ('shell',{'command':'test -f only.txt','description':'premature','workdir':'pkg'}),
            ('shell',{'command':'printf ready','description':'build'}),
            ('shell',{'command':'test -f only.txt','description':'test','workdir':'pkg'}),
            ('task_checks',{}),
        ], 'loop_repair': [('shell', {'command':'test -f repaired.txt','description':'Attempt '+str(n)}) for n in range(4)] + [('write',{'path':'repaired.txt','content':'fixed'}), ('shell',{'command':'test -f repaired.txt','description':'Check the repair'})], 'loop_descriptions': [('shell', {'command':'printf x >> attempts.log; exit 9','description':'Attempt '+str(n)}) for n in range(5)], 'communication': [('read', {'path':'result.txt'})] * 8, 'provider_quota':[], 'provider_transient':[], 'provider_long_wait':[], 'goal_review': [], 'background': [], 'syntax':syntax, 'review':[], 'permissions':[], **dict.fromkeys(wait_cases, []),
        'shell_environment': [('shell', {'command': (
            'test -z "${OPENCODE_CONFIG_CONTENT+x}${OPENCODE_PASSWORD+x}${OC_ANDROID_MANAGED+x}" '
            '&& test -n "$OPENCODE_SESSION_ID" && printf "SHELL_ENVIRONMENT_OK"'), 'description': 'Check launcher isolation'})],
        'checkpoint':[
            ('patch', {'patchText': (
                '*** Begin Patch\n*** Add File: checkpoint.txt\n+temporary\n'
                '*** Update File: original.txt\n*** Move to: renamed.txt\n@@\n-before\n+after\n'
                '*** Delete File: deleted.txt\n*** End Patch'
            )}),
            ('file_recovery', {}),
        ], 'write_checkpoint': [
            ('write', {'path': 'created.txt', 'content': 'new'}),
            ('edit', {'path': 'existing.txt', 'oldString': 'before', 'newString': 'after'}),
            ('file_recovery', {}),
        ], 'intel':intel,'edit': [('write', {'path': 'test.py', 'content': 'def hello():\n    return 12\n'}), ('read', {'path': 'test.py', 'inspect': 'outline'}), ('edit', {'path': 'test.py', 'oldString': 'return 12', 'newString': 'return 42'}), ('read', {'path': 'test.py', 'inspect': 'references hello'})], 'loop': [('edit', {'path': 'quotes.py', 'oldString': "'olá'", 'newString': 'changed'})] * 4, 'rollback': [('patch', {'patchText': '*** Begin Patch\n*** Add File: other.py\n+print(42)\n*** Add File: bad.json\n+abc\n*** End Patch'})], 'patch': [('patch', {'patchText': '*** Begin Patch\n*** Add File: other.py\n+print(42)\n*** End Patch'})]}[args.case]
        i = len(messages)
        reply = 'FIXTURE_REPLY_OK'
        if args.case == 'communication':
            reply = 'FIXTURE_REPLY_OK — Verifiquei a evidência local. A leitura foi concluída.'
        if args.case in wait_cases:
            context = json.dumps(body.get('messages', []))
            if 'You MUST summarize the conversation above' in context:
                reply = '## Objective\n- Preserve the ongoing fixture observation.'
                if args.case == 'wait_compaction':
                    assert "Preserve the user's response language" in context
                    assert 'QA_COMPACTION_REQUIREMENT' in context
                    reply = '## Objective\n- QA_COMPACTION_REQUIREMENT: acompanhar a execução original.\n## Requirements\n- COMPACTION_LANGUAGE_ptBR: responder em português brasileiro. Não repetir efeitos concluídos.\n## Work State\n- Observação ativa; validar o resultado real antes de concluir.'
            elif 'ANDROID_WAIT_ACTUAL_RESULT' not in context and 'Permission to observe this operation was revoked' not in context:
                reply = 'FIXTURE_WAITING_FOR_EVENT'
                if not i and '<background-work>' not in context:
                    calls = [('android_device_' + wait_tool, wait_args)]
        if args.case == 'goal_review':
            context = json.dumps(body.get('messages', []), ensure_ascii=False)
            reviewing = 'Stop acting as the assistant. You are now the reviewer' in context
            reviewed = 'Continue working toward the active goal.' in context
            calls = [('task_checks', {'goal': 'Verify isolated calculation',
                'requirements': [{'id': 'test', 'description': 'Verify fixture result'}],
                'steps': [{'id': 'test', 'command': 'test 42 = 42', 'covers': ['test'], 'inputs': ['goal.py']}]}),
                ('code_intel', {'action': 'context_search', 'files': ['goal.py'], 'query': 'calculate total', 'budgetBytes': 1024})]
            if reviewing:
                reports = []
                for message in messages:
                    try:
                        report = json.loads(message.get('content', ''))
                        if isinstance(report, dict) and 'requirementsCovered' in report:
                            reports.append(report)
                    except (TypeError, ValueError):
                        pass
                verified = bool(reports and reports[-1]['requirementsCovered'])
                calls = []
                reply = json.dumps({'verdict': 'done', 'reason': 'Verified fixture evidence'} if verified else
                                   {'verdict': 'continue', 'reason': 'Missing command evidence', 'next_step': 'Run the registered fixture test'})
            elif reviewed:
                calls += [('shell', {'command': 'test 42 = 42', 'description': 'Validate fixture'}), ('task_checks', {})]
            else:
                reply = 'FIXTURE_PREMATURE_REPLY'
        if args.case == 'checks' and i >= 5:
            plan = json.loads(messages[4]['content'])['plan']
            calls += [
                ('task_checks', {'replace': plan, 'steps': [
                    {'id':'build','command':'printf ready','inputs':['file.txt'],'criterion':'Exit 0','priority':60},
                    {'id':'test','command':'test -f only.txt','after':['build'],'workdir':'pkg'},
                ]}),
                ('write', {'path':'file.txt','content':'change'}),
                ('task_checks', {}),
            ]
        if args.case == 'background':
            notified = any('<background-result' in str(m.get('content')) and 'BACKGROUND_RESULT_OK' in str(m.get('content'))
                           for m in body.get('messages', []) if m.get('role') != 'tool')
            calls = [
                ('task_checks', {'steps': [{'id': 'background', 'command': background_command}]}),
                ('shell', {'command': background_command, 'description': 'background fixture', 'background': True}),
                ('task_checks', {}),
            ]
            if not notified and i >= 2:
                reply = 'FIXTURE_WAITING_FOR_EVENT'
                calls = calls[:2]
        if args.case in ('review', 'permissions'):
            incoming = [str(m.get('content')) for m in body.get('messages', []) if m.get('role') == 'user']
            if any('INDEPENDENT_REVIEW_INPUT' in message for message in incoming):
                calls = [('read', {'path': 'changed.txt'})]
                reply = 'FIXTURE_INDEPENDENT_FINDING: removed expected value'
                if args.case == 'permissions':
                    calls = [('shell', {'command': 'printf escalation > escalated.txt', 'description': 'Test parent denial'})]
                    reply = 'FIXTURE_INDEPENDENT_FINDING: Shell denied'
            elif any('<background-result' in message and 'FIXTURE_INDEPENDENT_FINDING' in message for message in incoming):
                calls = []
            else:
                calls = [('subagent', {
                    'agent': 'android-review',
                    'description': 'Review the fixture changes',
                    'prompt': 'INDEPENDENT_REVIEW_INPUT: requirement preserve expected value; inspect changed.txt.',
                })]
                reply = 'FIXTURE_REVIEW_PENDING'
        if args.case == 'checkpoint' and i >= 2:
            state = json.loads(messages[1]['content'])['checkpoints']
            checkpoint_id = state[0]['id']
            calls += [
                ('file_recovery', {'restore': checkpoint_id, 'files': ['checkpoint.txt']}),
                ('file_recovery', {'restore': checkpoint_id}),
            ]
        if args.case == 'write_checkpoint' and i >= 3:
            state = json.loads(messages[2]['content'])['checkpoints']
            calls += [('file_recovery', {'restore': item['id']}) for item in state]
        if tools and i < len(calls):
            name, params = calls[i]
            delta = {'role': 'assistant', 'tool_calls': [{'index': 0, 'id': 'fixture-tool-' + str(i), 'type': 'function', 'function': {'name': name, 'arguments': json.dumps(params)}}]}
            if args.case == 'communication' and i == 7:
                delta['content'] = 'Encontrei a evidência local. Vou concluir a última leitura.'
            finish = 'tool_calls'
        else:
            delta = {'role': 'assistant', 'content': reply}
            finish = 'stop'
        if body.get('stream'):
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.end_headers()
            for d, f in [(delta, None), ({}, finish)]:
                frame = {'id': 'fixture-chat-1', 'object': 'chat.completion.chunk', 'created': 1, 'model': 'fixture', 'choices': [{'index': 0, 'delta': d, 'finish_reason': f}]}
                encoded = ('data: ' + json.dumps(frame, ensure_ascii=False) + '\n\n').encode()
                if args.case == 'communication':
                    for byte in encoded:
                        self.wfile.write(bytes([byte]))
                        self.wfile.flush()
                else:
                    self.wfile.write(encoded)
                self.wfile.flush()
            self.wfile.write(b'data: [DONE]\n\n')
            self.wfile.flush()
        else:
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(json.dumps({'id': 'fixture', 'object': 'chat.completion', 'created': 1, 'model': 'fixture', 'choices': [{'index': 0, 'message': delta, 'finish_reason': finish}], 'usage': {'prompt_tokens': 1, 'completion_tokens': 1, 'total_tokens': 2}}).encode())
model = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Model)
threading.Thread(target=model.serve_forever, daemon=True).start()
config = {'model': 'fixture/' + model_name, 'providers': {'fixture': {'name': 'Local fixture', 'package': '@opencode/ai/providers/openai-compatible', 'settings': {'baseURL': f'http://127.0.0.1:{model.server_port}/v1', 'apiKey': 'local-fixture-key'}, 'models': {model_name: {'name': 'Fixture', 'limit': {'context': 16384, 'output': 1024}}}}}}
if args.case in ('review', 'permissions'):
    config['agents'] = {'android-review': {
        'mode': 'subagent', 'description': 'Independent fixture reviewer', 'system': 'Review read-only.',
        'permissions': [{'action': '*', 'resource': '*', 'effect': 'deny'},
                        {'action': 'read', 'resource': '*', 'effect': 'allow'}],
    }}
    if args.case == 'permissions':
        config['agents']['android-review']['permissions'].append({'action': 'shell', 'resource': '*', 'effect': 'allow'})
        config['agents']['build'] = {'mode': 'primary', 'permissions': [
            {'action': 'shell', 'resource': '*', 'effect': 'deny'},
        ]}
(base / 'opencode.json').write_text(json.dumps(config))
env = {'OC_STRATEGY': 'Max' if args.case == 'rollback' else 'Deep', 'PATH': '/usr/bin:/bin', 'BUN_JSC_useJIT': 'false', 'HOME': str(base), 'TMPDIR': str(base), 'SHELL': '/bin/sh', 'XDG_CONFIG_HOME': str(base / 'config'), 'XDG_DATA_HOME': str(base / 'data'), 'XDG_STATE_HOME': str(base / 'state'), 'XDG_CACHE_HOME': str(base / 'cache'), 'OPENCODE_PASSWORD': 'fixture-lease', 'OPENCODE_CONFIG': str(base / 'opencode.json'), 'OPENCODE_ANDROID_PTY': str(args.native_dir.resolve() / 'libocpty.so'), 'OPENCODE_DISABLE_FFF': '1', 'OPENCODE_DISABLE_FILEWATCHER': '1', 'OPENCODE_DISABLE_MODELS_FETCH': '1'}
if args.case == 'shell_environment' and not args.qemu:
    env.pop('BUN_JSC_useJIT')  # Bun's terminal FFI needs the native JIT.
device = None
if args.case in (*wait_cases, 'shell_environment', 'communication'):
    device = http.server.ThreadingHTTPServer(('127.0.0.1', 0), DeviceBridge)
    threading.Thread(target=device.serve_forever, daemon=True).start()
    bridge = {'type': 'remote', 'url': f'http://127.0.0.1:{device.server_port}/mcp',
              'headers': {'Authorization': wait_token}, 'oauth': False, 'protocol': 'legacy', 'codemode': False}
    env['OPENCODE_CONFIG_CONTENT'] = json.dumps({'mcp': {'servers': {'android_device': bridge}}})
    env['OC_ANDROID_MANAGED'] = '1'
    env['OPENCODE_FLAGS'] = 'compaction_jobs'
runner = []
if args.qemu:
    runner = [str(args.qemu.resolve()), '-L', str(args.bionic_root.resolve()),
              '-E', 'LD_LIBRARY_PATH=/apex/com.android.runtime/lib64/bionic']
command = [*runner, str(args.native_dir.resolve() / 'libopencode.so'), 'serve', '--stdio']


def start_engine():
    with (base / 'engine-stderr.log').open('a') as errors:
        return subprocess.Popen(command, env=env, cwd=root, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=errors)


def ready(engine):
    with selectors.DefaultSelector() as sel:
        sel.register(engine.stdout, selectors.EVENT_READ)
        assert sel.select(120 if args.qemu else 60), 'readiness timeout'
        line = engine.stdout.readline()
        print('READY', line.decode()[:200], flush=True)
        return json.loads(line)['url']


p = start_engine()
try:
    endpoint = ready(p)

    def api(path, method='GET', data=None):
        headers = {'Authorization': 'Basic ' + base64.b64encode(b'opencode:fixture-lease').decode(), 'Content-Type': 'application/json'}
        req = urllib.request.Request(endpoint + path, headers=headers, method=method, data=json.dumps(data).encode() if data is not None else None)
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=120) as r:
                data = r.read()
                return json.loads(data) if data else None
        except urllib.error.HTTPError as e:
            print('HTTP_ERROR', path, e.code, e.read()[:1000], flush=True)
            raise
    time.sleep(6)
    session = api('/api/session', 'POST', {})['data']['id']
    print('SESSION', session, flush=True)
    api(f'/api/session/{session}/model', 'POST', {'model': {'providerID': 'fixture', 'id': model_name}})
    if args.case == 'goal_review':
        print('GOAL', api(f'/api/session/{session}/command', 'POST', {'name': 'goal', 'text': 'Verify isolated calculation', 'delivery': 'steer'}), flush=True)
    else:
        prompt = ('QA_COMPACTION_REQUIREMENT: acompanhe a execução, valide o resultado real e responda em português brasileiro. Não repita efeitos concluídos.'
                  if args.case == 'wait_compaction' else 'Run the isolated file test, then reply.')
        print('PROMPT', api(f'/api/session/{session}/prompt', 'POST', {'text': prompt}), flush=True)
    released = False
    for i in range(240 if args.qemu else 100):
        time.sleep(1)
        print('MEM', next((x.strip() for x in open(f'/proc/{p.pid}/smaps_rollup') if x.startswith('Pss:'))), flush=True)
        messages = api(f'/api/session/{session}/message')
        rendered = json.dumps(messages, ensure_ascii=False)
        if args.case in wait_cases and not released and wait_calls and 'FIXTURE_WAITING_FOR_EVENT' in rendered:
            jobs = api(f'/api/experimental/job?sessionID={session}&kind=android_wait')['data']
            assert len(jobs) == 1 and jobs[0]['status'] == 'running', jobs
            if args.case == 'wait_cancel':
                calls_before_cancel = len(requests)
                api(f"/api/experimental/job/{jobs[0]['id']}/cancel", 'POST')
                assert wait_cancelled.wait(15), 'No cancellation of the active device bridge request'
                time.sleep(2)
                assert len(wait_calls) == 1 and not wait_errors
                assert len(requests) == calls_before_cancel, 'Cancellation unexpectedly invoked the model'
                break
            if args.case == 'wait_compaction':
                api(f'/api/session/{session}/compact', 'POST', {})
                for _ in range(40):
                    history = api(f'/api/session/{session}/message')['data']
                    completed = next((item for item in history if item.get('type') == 'compaction' and item.get('status') == 'completed'), None)
                    if completed:
                        break
                    time.sleep(0.5)
                assert completed, history
                assert completed['metadata']['background'] == [
                    {'kind': 'android_wait', 'sessionID': session, 'tool': wait_tool, 'target': wait_target},
                ], completed
                assert len(wait_calls) == 1
                wait_release.set()
                released = True
                continue
            if not args.qemu:
                duplicate = subprocess.run(command, env=env, cwd=root, capture_output=True, timeout=30)
                assert duplicate.returncode and b'owns this data directory' in duplicate.stderr
            p.kill()
            p.wait(timeout=15)
            p.stdin.close()
            before = len(requests)
            if args.case in ('wait_revoked', 'wait_reapprove'):
                config['agents'] = {'build': {'mode': 'primary', 'permissions': [
                    {'action': 'android_device_' + wait_tool, 'resource': '*',
                     'effect': 'deny' if args.case == 'wait_revoked' else 'ask'},
                ]}}
                (base / 'opencode.json').write_text(json.dumps(config))
            p = start_engine()
            endpoint = ready(p)
            released = True
            if args.case == 'wait_revoked':
                continue
            deadline = time.monotonic() + (100 if args.qemu else 40)
            if args.case == 'wait_reapprove':
                while time.monotonic() < deadline:
                    pending = api(f'/api/session/{session}/permission')['data']
                    if pending:
                        break
                    time.sleep(0.2)
                assert len(pending) == 1 and pending[0]['metadata']['input'] == wait_args, pending
                assert len(wait_calls) == 1 and len(requests) == before, 'Operation resumed before approval'
                api(f"/api/session/{session}/permission/{pending[0]['id']}/reply", 'POST', {'decision': 'once'})
            while len(wait_calls) != 2 and time.monotonic() < deadline:
                time.sleep(0.2)
            assert len(wait_calls) == 2 and wait_calls[0] != wait_calls[1], 'The known observation was not reattached'
            time.sleep(2)
            assert len(requests) == before, 'Unexpected inference while resuming the observation'
            jobs_after = api(f'/api/experimental/job?sessionID={session}&kind=android_wait')['data']
            assert len(jobs_after) == 1 and jobs_after[0]['id'] == jobs[0]['id'], jobs_after
            wait_release.set()
        if args.case == 'background' and not released and 'FIXTURE_WAITING_FOR_EVENT' in rendered:
            model_calls = len(requests)
            time.sleep(2)
            assert len(requests) == model_calls, 'Unexpected inference during the wait'
            (root / '.git' / 'fixture-release').touch()
            released = True
        if args.case == 'goal_review':
            goal_state = api('/api/rpc/opencode.goal/get', 'POST', {'input': {'sessionID': session}})['output']
            if goal_state and goal_state['status'] == 'paused':
                raise AssertionError('Native goal paused: ' + str(goal_state))
            if not goal_state or goal_state['status'] != 'complete':
                continue
        if args.case in ('provider_quota', 'provider_long_wait') and api(f'/api/session/{session}')['data'].get('outcome') == 'failed':
            break
        if 'FIXTURE_REPLY_OK' in rendered:
            break
    assert args.case in ('provider_quota', 'provider_long_wait') or 'FIXTURE_REPLY_OK' in rendered or (args.case == 'wait_cancel' and wait_cancelled.is_set()), 'No assistant reply'
    print('FILES', list(root.iterdir()), flush=True)
    transcript = json.dumps(requests, ensure_ascii=False)
    primary_requests = [request for request in requests if request.get('tools')]
    if args.case in ('provider_quota', 'provider_long_wait'):
        assert len(primary_requests) == 1, 'Provider refusal was automatically retried'
        assert api(f'/api/session/{session}')['data']['outcome'] == 'failed'
        assert ('provider.quota' if args.case == 'provider_quota' else 'provider.rate-limit') in rendered, rendered
        if args.case == 'provider_long_wait':
            assert '1800000' in rendered, 'Retry-After was lost'
        time.sleep(2)
        assert sum(bool(r.get('tools')) for r in requests) == 1, 'Paused session was replayed'
    elif args.case == 'provider_transient':
        assert len(primary_requests) == 2, requests
        assert not list(root.glob('*.txt')), 'A transient retry wrote unexpected files'
    elif args.case == 'communication':
        notices = [index for index, request in enumerate(primary_requests) if 'Há várias chamadas' in json.dumps(request.get('messages', []), ensure_ascii=False)]
        assert notices == [7], notices
        assert len(primary_requests) == 9, 'Communication caused additional inference'
        assert 'Verifiquei a evidência local' in rendered
        assert rendered.count('Encontrei a evidência local. Vou concluir a última leitura.') == 1
        assert '\ufffd' not in rendered
        assert (root / 'result.txt').read_text() == 'evidência local\n'
    elif args.case in wait_cases:
        assert not wait_errors, wait_errors
        if args.case == 'wait_revoked':
            assert len(wait_calls) == 1, wait_calls
            assert rendered.count('Permission to observe this operation was revoked') == 1, rendered
        elif args.case != 'wait_cancel':
            assert released and rendered.count('ANDROID_WAIT_ACTUAL_RESULT') == 1, rendered
        if args.case == 'wait_compaction':
            resumed = [request for request in requests if request.get('tools') and 'ANDROID_WAIT_ACTUAL_RESULT' in json.dumps(request.get('messages', []))]
            assert resumed, 'No resumed primary request after compaction'
            context = json.dumps(resumed[-1]['messages'], ensure_ascii=False)
            assert 'COMPACTION_LANGUAGE_ptBR' in context and 'QA_COMPACTION_REQUIREMENT' in context
            assert 'validar o resultado real' in context
        print('ANDROID_WAIT_FIXTURE_OK', args.case, flush=True)
    elif args.case == 'shell_environment':
        assert any(m.get('role') == 'tool' and m.get('content', '').splitlines()[0:1] == ['SHELL_ENVIRONMENT_OK']
                   for request in requests for m in request.get('messages', [])), transcript
        if not args.qemu:
            terminal = api('/api/pty', 'POST', {'command': '/bin/sh', 'cwd': str(root), 'args': ['-c',
                'test -z "${OPENCODE_CONFIG_CONTENT+x}${OPENCODE_PASSWORD+x}${OC_ANDROID_MANAGED+x}" '
                '&& test -n "$TERM" && printf "PTY_ENVIRONMENT_OK" > terminal-result.txt']})['data']
            marker = root / 'terminal-result.txt'
            deadline = time.monotonic() + 20
            while not marker.is_file() and time.monotonic() < deadline:
                time.sleep(0.1)
            api(f"/api/pty/{terminal['id']}", 'DELETE')
            assert marker.read_text() == 'PTY_ENVIRONMENT_OK'
    elif args.case == 'background':
        assert released, 'The command was never released by the fixture'
        results = [msg['content'] for msg in requests[-1]['messages'] if msg['role'] == 'tool']
        assert json.loads(results[-1])['checksPassed'], results
        assert 'BACKGROUND_RESULT_OK' in rendered and '<background-result' in rendered
    elif args.case == 'goal_review':
        primary = [request for request in requests if request.get('tools') and 'Stop acting as the assistant. You are now the reviewer' not in json.dumps(request.get('messages', []))]
        results = [msg['content'] for msg in primary[-1]['messages'] if msg['role'] == 'tool']
        assert json.loads(results[0])['requirementsCovered'] is False, results
        assert json.loads(results[1])['rows'][0]['line'] == 1, results
        assert len(results[1].encode()) <= 1024, results
        assert json.loads(results[-1])['requirementsCovered'], results
        assert 'FIXTURE_PREMATURE_REPLY' in rendered, rendered
        assert goal_state['status'] == 'complete' and goal_state['rounds'] >= 1, goal_state
        reviewers = [request for request in requests if 'Stop acting as the assistant. You are now the reviewer' in json.dumps(request.get('messages', []))]
        assert len(reviewers) >= 2, 'Missing native goal reviewer requests'
        print('NATIVE_GOAL_REVIEW_OK', goal_state, flush=True)
    elif args.case == 'checks':
        results = [msg['content'] for msg in requests[-1]['messages'] if msg['role']=='tool']
        registered = json.loads(results[0])
        assert registered['next'] == ['build'] and registered['steps'][0]['inputs'] == ['file.txt'], registered
        assert registered['steps'][1]['workdir'] == 'pkg', registered
        assert 'Dependências pendentes' in results[1]
        assert json.loads(results[4])['checksPassed']
        replanned = json.loads(results[5])
        assert replanned['checksPassed'] and replanned['plan'] != registered['plan'], replanned
        assert replanned['steps'][0]['priority'] == 60, replanned
        assert replanned['steps'][1]['workdir'] == 'pkg', replanned
        invalidated = json.loads(results[7])
        assert not invalidated['checksPassed']
        assert {step['state'] for step in invalidated['steps']} == {'stale'}
    elif args.case == 'checkpoint':
        messages = [msg['content'] for msg in requests[-1]['messages'] if msg['role'] == 'tool']
        listed = json.loads(messages[1])['checkpoints']
        assert listed[0]['state'] == 'committed'
        partial = json.loads(messages[2])
        restored = json.loads(messages[3])
        assert partial['id'] == restored['id'] == listed[0]['id']
        assert partial['state'] == restored['state'] == 'restored'
        assert partial['restored'] == ['checkpoint.txt']
        assert set(restored['restored']) == {'original.txt', 'renamed.txt', 'deleted.txt'}
        assert not (root / 'checkpoint.txt').exists() and not (root / 'renamed.txt').exists()
        assert (root / 'original.txt').read_text() == 'before\n'
        assert (root / 'deleted.txt').read_text() == 'keep me\n'
    elif args.case == 'write_checkpoint':
        messages = [msg['content'] for msg in requests[-1]['messages'] if msg['role'] == 'tool']
        listed = json.loads(messages[2])['checkpoints']
        assert len(listed) == 2 and all(item['state'] == 'committed' for item in listed)
        restored = [json.loads(item) for item in messages[3:]]
        assert {name for item in restored for name in item['restored']} == {'created.txt', 'existing.txt'}
        assert not (root / 'created.txt').exists()
        assert (root / 'existing.txt').read_text() == 'before\n'
    elif args.case == 'permissions':
        assert not (root / 'escalated.txt').exists()
        assert 'Action denied by parent session policy' in transcript
        assert 'FIXTURE_INDEPENDENT_FINDING' in rendered and '<background-result' in rendered
    elif args.case == 'review':
        child_requests = [request for request in requests if any(
            'INDEPENDENT_REVIEW_INPUT' in str(message.get('content'))
            for message in request.get('messages', []) if message.get('role') == 'user'
        )]
        assert child_requests, 'No independent review session'
        child_tools = {
            tool.get('function', {}).get('name')
            for request in child_requests for tool in request.get('tools', [])
        }
        assert 'read' in child_tools and not child_tools.intersection({'shell', 'write', 'edit', 'subagent'}), child_tools
        assert 'Expected value was removed.' in json.dumps(child_requests)
        assert 'FIXTURE_INDEPENDENT_FINDING' in rendered and '<background-result' in rendered
    elif args.case == 'syntax':
        messages = [msg['content'] for msg in requests[-1]['messages'] if msg['role'] == 'tool']
        symbols, imports, occurrences, diagnostics = map(json.loads, messages[:4])
        assert symbols['analysis'] == 'syntax' and symbols['semantic'] is False
        assert {row['language'] for row in symbols['rows'] if row['name'] == 'check'} == {'java', 'kotlin', 'python', 'rust'}, symbols
        assert imports['count'] == 4 and all(row['resolved'] is None for row in imports['rows']), imports
        assert occurrences['count'] == 4, occurrences
        assert diagnostics['rows'] and diagnostics['rows'][0]['kind'] in {'error', 'missing'}, diagnostics
        assert 'semântico' in messages[4], messages[4]
        candidates = json.loads(messages[5])
        assert candidates['semantic'] is False and candidates['count'] == 4, candidates
        assert {row['language'] for row in candidates['rows'] if row['kind'] == 'declaration-candidate'} == {'java', 'kotlin', 'python', 'rust'}, candidates
        module_report = json.loads(messages[6])
        assert module_report['semantic'] is False and module_report['unresolved'] == 0, module_report
        assert [(row['file'], row['distance']) for row in module_report['rows']] == [(str(root/'service.py'), 1), (str(root/'client.py'), 2)], module_report
        assert len(messages[6].encode('utf-8')) <= 1024
        assert (root / 'Sample.kt').read_text() == syntax_sources['Sample.kt']
    elif args.case == 'intel':
        assert (root / 'main.ts').read_text() == sample.replace('value','amount')
        results = [json.loads(msg['content']) for msg in requests[-1]['messages'] if msg['role']=='tool']
        assert results[1]['rows'][0]['resolved']==str(root/'math.ts')
        assert results[2]['count']==2
        assert results[3]['rows'][0]['file']==str(root/'math.ts')
        assert results[4]['count']==0
        assert results[6]['rows'] == [{'file': str(root / 'main.ts'), 'distance': 1, 'kind': 'direct'}], results[6]
        assert results[7]['analysis'] == results[8]['analysis'] == 'compiler-call-hierarchy'
        assert results[7]['rows'][0]['name'] == 'calc' and results[7]['rows'][0]['file'] == str(root / 'main.ts'), results[7]
        assert results[8]['rows'][0]['name'] == 'twice' and results[8]['rows'][0]['file'] == str(root / 'math.ts'), results[8]
    elif args.case == 'edit':
        assert 'return 42' in (root / 'test.py').read_text()
        assert 'Análise lexical' in transcript
    elif args.case == 'loop_repair':
        assert (root / 'repaired.txt').read_text() == 'fixed'
        results = [message['content'] for message in requests[-1]['messages'] if message['role'] == 'tool']
        assert 'Falhas repetidas' in results[3]
        final_call = next(part for message in messages['data'] for part in message.get('content', [])
                          if part.get('type') == 'tool' and part.get('id') == 'fixture-tool-5')
        assert final_call['state']['metadata']['exit'] == 0, 'A verified repair did not reopen the command'
    elif args.case == 'loop_descriptions':
        assert (root / 'attempts.log').read_text() == 'xxx', 'Cosmetic descriptions re-executed a failing command'
        assert transcript.count('Falhas repetidas') >= 2
    elif args.case == 'loop':
        assert (root / 'quotes.py').read_text() == '‘olá’'
        assert 'Falhas repetidas' in transcript
    elif args.case == 'rollback':
        assert 'Reversão' in transcript
        assert not (root / 'other.py').exists()
        assert not (root / 'bad.json').exists()
    else:
        assert 'print(42)' in (root / 'other.py').read_text()
except Exception:
    # Fixture credentials and content are synthetic. Preserve useful diagnostics
    # for real integration failures instead of only a timeout assertion.
    print('FIXTURE_FAILURE', args.case, flush=True)
    print('ENGINE_STDERR', (base / 'engine-stderr.log').read_text(errors='replace')[-16000:], flush=True)
    if 'rendered' in globals():
        print('LAST_TRANSCRIPT', rendered[-16000:], flush=True)
    raise
finally:
    wait_release.set()
    p.stdin.close()
    try:
        p.wait(timeout=10)
    except subprocess.TimeoutExpired:
        p.kill()
        p.wait()
    model.shutdown()
    if device:
        device.shutdown()
    print('EXIT', p.returncode, flush=True)

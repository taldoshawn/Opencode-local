"""Run an isolated engine fixture on Linux or QEMU/Bionic with the host shell.
The provider is a deterministic test fixture. No external API is called.
The patch case uses a model identifier that selects the upstream Patch tool.
"""
import os, pathlib, subprocess, threading, http.server, json, time, selectors, urllib.request, urllib.error, base64, gzip, argparse, tempfile
parser = argparse.ArgumentParser(description='Local deterministic protocol test for standalone/engine')
parser.add_argument('--native-dir', type=pathlib.Path, required=True)
parser.add_argument('--qemu', type=pathlib.Path)
parser.add_argument('--bionic-root', type=pathlib.Path)
wait_cases = ('wait_reuse', 'github_wait_restart', 'apklint_wait_restart', 'wait_cancel', 'wait_revoked', 'wait_reapprove', 'wait_compaction')
parser.add_argument('case', choices=['project_managed','root_status','adb_root_status','adb_status','batch_guard','context_index','delivery','checks','intel','edit', 'loop', 'rollback', 'patch', 'background', 'background_error', 'syntax', 'review', 'permissions', 'checkpoint', 'write_checkpoint', 'shell_environment', *wait_cases])
parser.add_argument('--codex-bin', type=pathlib.Path, help='Official executable or local ARM emulation wrapper')
parser.add_argument('--verify-stream',action='store_true',help='Wait for a visible text delta before releasing the last part of the fixture response')
parser.add_argument('--cancel-child', action='store_true')
parser.add_argument('--coordinator-fixture', type=pathlib.Path)
args = parser.parse_args()
if args.coordinator_fixture and args.case != 'review':
    parser.error('--coordinator-fixture requires review')
if args.cancel_child and not args.coordinator_fixture:
    parser.error('--cancel-child requires --coordinator-fixture')
child_started = threading.Event()
children_released = threading.Event()
if args.verify_stream and (not args.codex_bin or args.case!='shell_environment'):
    parser.error('--verify-stream requires --codex-bin and shell_environment')
partial_visible=threading.Event()
partial_ok=threading.Event()
if bool(args.qemu) != bool(args.bionic_root):
    parser.error('--qemu and --bionic-root must be supplied together')
fixture_parent = pathlib.Path('work').resolve()
fixture_parent.mkdir(exist_ok=True)
base = pathlib.Path(tempfile.mkdtemp(prefix='chat-fixture-', dir=fixture_parent))
root = base / 'project'
root.mkdir()
print('FIXTURE_ROOT', root, flush=True)
subprocess.run(['git', 'init', '-q', str(root)], check=True)
if args.case in ('review', 'permissions'):
    (root / 'changed.txt').write_text('Expected value was removed.\n')
if args.case == 'checkpoint':
    (root / 'original.txt').write_text('before\n')
    (root / 'deleted.txt').write_text('keep me\n')
if args.case == 'write_checkpoint':
    (root / 'existing.txt').write_text('before\n')
if args.case in ('checks','delivery','batch_guard'):
    (root / 'file.txt').write_text('source\n')
requests = []
status_prompts = {'root_status': 'Você tem acesso root?', 'adb_root_status': 'Tem root via ADB?', 'adb_status': 'ADB está ativo?'}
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
        elif method == 'tools/list' and args.case in status_prompts:
            result = {'tools': [{'name': name, 'description': 'Fixture access status',
                        'inputSchema': {'type':'object','properties':{},'additionalProperties':False}}
                        for name in status_prompts]}
        elif method == 'tools/call' and args.case in status_prompts and request['params'].get('name') == args.case and request['params'].get('arguments') == {}:
            wait_calls.append(request['id'])
            proof = {'status':'disabled','chatAllowed':False,'rootVerified':False,
                     'route':'root' if args.case=='root_status' else 'adb_root'}
            if args.case=='adb_status': proof={'connected': True, 'adbChatAllowed':False}
            result = {'content': [{'type':'text','text': json.dumps(proof)}]}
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
if args.case == 'background_error':
    background_command += '; exit 7'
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
if args.case in ('syntax','context_index'):
    for name, source in syntax_sources.items():
        (root / name).write_text(source)
    (root / 'broken.py').write_text('def invalid(')
syntax = [
    ('code_intel', {'files': list(syntax_sources), 'action': action, **extras})
    for action, extras in [('symbols', {}), ('map', {}), ('identifier_occurrences', {'symbol': 'check'})]
] + [
    ('code_intel', {'files': ['broken.py'], 'action': 'diagnostics'}),
    ('code_intel', {'files': ['Sample.kt'], 'action': 'rename_local', 'newName': 'changed'}),
]
intel = [('code_intel', dict(files=['main.ts','math.ts'],action=action,**opts)) for action,opts in [
    ('symbols',{}), ('map',{}), ('references',dict(line=2,column=15)),
    ('definition',dict(line=2,column=37)), ('diagnostics',{}),
    ('rename_local',dict(line=2,column=15,newName='amount',revision=hashlib.sha256(sample.encode()).hexdigest()))
]]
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
        tools = [t.get('function', {}).get('name') for t in body.get('tools', [])]
        print('MODEL_REQUEST', self.path, 'tools', tools, flush=True)
        messages = [m for m in body.get('messages', []) if m.get('role') == 'tool']
        if messages:
            print('RESULT', str(messages[-1])[:400], flush=True)
        calls = {**{name:[('android_device_'+name,{})] for name in status_prompts}, 'batch_guard': [
            ('read', {'path':'file.txt'}), ('write', {'path':'guess.txt','content':'wrong'}),
            ('write', {'path':'result.txt','content':'source'}), ('read', {'path':'result.txt'}),
        ],'context_index':[
            ('project_brief',{}),
            ('code_intel',{'action':'index','files':['Sample.kt','sample.py']}),
            ('code_intel',{'action':'index','files':['Sample.kt','sample.py'],'symbol':'Sample'}),
        ],'delivery':[
            ('task_checks', {'autoContinue':True,'steps':[{'id':'create','command':'printf okay > output.txt',
              'inputs':['file.txt'],'assertions':[{'kind':'regularFile','path':'output.txt','minBytes':4}]}]}),
        ],'checks':[
            ('task_checks', {'steps':[
                {'id':'build','command':'printf ready','inputs':['file.txt'],'criterion':'Exit 0','priority':30},
                {'id':'test','command':'test 2 = 2','after':['build']},
            ]}),
            ('shell',{'command':'test 2 = 2','description':'premature'}),
            ('shell',{'command':'printf ready','description':'build'}),
            ('shell',{'command':'test 2 = 2','description':'test'}),
            ('task_checks',{}),
        ], 'project_managed': [
            ('search_text', {'path':'notes.txt','query':'Confirmado42','mode':'ranked'}),
            ('read',{'path':'../cache/anexo.txt'}),
            ('shell',{'command':'printf SCOPE_OK','description':'Verify work directory'}),
        ], 'background': [], 'background_error': [], 'syntax':syntax, 'review':[], 'permissions':[], **dict.fromkeys(wait_cases, []),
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
        if args.case in wait_cases:
            context = json.dumps(body.get('messages', []))
            if 'You MUST summarize the conversation above' in context:
                reply = '## Objective\n- Preserve the ongoing fixture observation.'
            elif 'ANDROID_WAIT_ACTUAL_RESULT' not in context and 'Permission to observe this operation was revoked' not in context:
                reply = 'FIXTURE_WAITING_FOR_EVENT'
                if not i and '<background-work>' not in context:
                    calls = [('android_device_' + wait_tool, wait_args)]
        if args.case == 'delivery' and i>=1:
            if 'Verificações em aberto' in json.dumps(body.get('messages', []),ensure_ascii=False):
                calls += [('shell',{'command':'printf okay > output.txt','description':'produce file'}),('task_checks',{})]
            else:
                reply='PREMATURE_DONE'
        if args.case == 'checks' and i >= 5:
            plan = json.loads(messages[4]['content'])['plan']
            calls += [
                ('task_checks', {'replace': plan, 'steps': [
                    {'id':'build','command':'printf ready','inputs':['file.txt'],'criterion':'Exit 0','priority':60},
                    {'id':'test','command':'test 2 = 2','after':['build']},
                ]}),
                ('write', {'path':'file.txt','content':'change'}),
                ('task_checks', {}),
            ]
        if args.case in ('background','background_error'):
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
                if args.coordinator_fixture:
                    child_started.set()
                    assert children_released.wait(60), 'Two children never started'
                    if args.cancel_child:
                        return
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
                if args.coordinator_fixture and not args.cancel_child:
                    stages = [('critical', 'android-review'), ('economy', 'android-review'),
                              ('economy', 'android-investigator'), ('balanced', 'android-investigator'),
                              ('balanced', 'android-tester')]
                    calls = [('subagent', dict(calls[0][1], agent=role)) for _, role in stages]
                    if tools and i < len(stages):
                        (base/'level').write_text(stages[i][0])
                    if i == len(stages):
                        children_released.set()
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
            if args.case == 'batch_guard' and i == 0:
                delta['tool_calls'].append({'index':1,'id':'unsafe-write','type':'function',
                    'function':{'name':'write','arguments':json.dumps(calls[1][1])}})
            if args.case == 'wait_reuse':
                delta['tool_calls'].append(dict(delta['tool_calls'][0], index=1, id='fixture-twin'))
            finish = 'tool_calls'
        else:
            delta = {'role': 'assistant', 'content': reply}
            finish = 'stop'
        if body.get('stream'):
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.end_headers()
            verify=args.verify_stream and messages and finish=='stop' and delta.get('content')=='FIXTURE_REPLY_OK'
            if verify:
                first={'id':'fixture-chat-1','object':'chat.completion.chunk','created':1,'model':'fixture','choices':[{'index':0,'delta':{'role':'assistant','content':'PARCIAL_CODEX_130 '},'finish_reason':None}]}
                self.wfile.write(('data: '+json.dumps(first)+'\n\n').encode())
                self.wfile.flush()
                if partial_visible.wait(timeout=12): partial_ok.set()
                delta={'content':'FIXTURE_REPLY_OK'}
            for d, f in [(delta, None), ({}, finish)]:
                frame = {'id': 'fixture-chat-1', 'object': 'chat.completion.chunk', 'created': 1, 'model': 'fixture', 'choices': [{'index': 0, 'delta': d, 'finish_reason': f}]}
                self.wfile.write(('data: ' + json.dumps(frame) + '\n\n').encode())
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
if args.codex_bin:
    config.setdefault('agents',{})['codex']={'mode':'primary','description':'Codex','system':'Use Codex harness.'}
if args.coordinator_fixture:
    config.update(json.loads(args.coordinator_fixture.read_text()))
    config['providers']['fixture']['models']['audit'] = {'name':'Audit','limit':{'context':16384,'output':1024}}
(base / 'opencode.json').write_text(json.dumps(config))
env = {'OC_STRATEGY': 'Max' if args.case == 'rollback' else 'Deep', 'PATH': '/usr/bin:/bin', 'BUN_JSC_useJIT': 'false', 'HOME': str(base), 'TMPDIR': str(base), 'SHELL': '/bin/sh', 'XDG_CONFIG_HOME': str(base / 'config'), 'XDG_DATA_HOME': str(base / 'data'), 'XDG_STATE_HOME': str(base / 'state'), 'XDG_CACHE_HOME': str(base / 'cache'), 'OPENCODE_PASSWORD': 'fixture-lease', 'OPENCODE_CONFIG': str(base / 'opencode.json'), 'OPENCODE_ANDROID_PTY': str(args.native_dir.resolve() / 'libocpty.so'), 'OPENCODE_DISABLE_FFF': '1', 'OPENCODE_DISABLE_FILEWATCHER': '1', 'OPENCODE_DISABLE_MODELS_FETCH': '1'}
if args.coordinator_fixture:
    (base/'level').write_text('balanced')
    env['OC_RESOURCE_LEVEL_FILE'] = str(base/'level')
    env['OC_ANDROID_MANAGED'] = '1'
if args.case=='batch_guard':
    (base/'level').write_text('economy')
    env['OC_RESOURCE_LEVEL_FILE']=str(base/'level')
if args.case=='context_index':
    (base/'brief.md').write_text('Keep the floating button')
    env.update(OC_PROJECT_ROOT=str(root),OC_PROJECT_BRIEF=str(base/'brief.md'))
if args.case == 'shell_environment' and not args.qemu:
    env.pop('BUN_JSC_useJIT')  # Bun's terminal FFI needs the native JIT.
if args.codex_bin:
    env['OC_CODEX_BIN']=str(args.codex_bin.absolute())
    env['OC_ANDROID_MANAGED']='1'
device = None
if args.case == 'project_managed' or args.coordinator_fixture:
    import hashlib
    hub = base / 'project-hub'
    rooms = hub / 'rooms'
    rooms.mkdir(parents=True)
    (rooms / hashlib.sha256(str(root).encode()).hexdigest()).write_text('p-fixture')
    rules = base / 'projects' / 'p-fixture'
    rules.mkdir(parents=True)
    (rules / 'AGENTS.md').write_text('RULE_FIXTURE_058')
    global_rules = base / 'config' / 'opencode'
    global_rules.mkdir(parents=True, exist_ok=True)
    (global_rules / 'AGENTS.md').write_text('GLOBAL_RULE_FIXTURE_314')
    skill = hub / 'data' / 'p-fixture' / 'skills' / 'sample'
    skill.mkdir(parents=True)
    (skill / 'enabled').write_text('1')
    (skill / 'SKILL.md').write_text('SKILL_FIXTURE_067')
    (root / 'notes.txt').write_text('Confirmado42 resultado correto')
    (base / 'cache').mkdir(exist_ok=True)
    (base / 'cache/anexo.txt').write_text('CACHE_FIXTURE_883')
    env['OC_PROJECT_HUB'] = str(hub)
if args.coordinator_fixture or args.codex_bin or args.case in (*wait_cases, *status_prompts, 'shell_environment', 'project_managed'):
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
    session = api('/api/session', 'POST', {'location':{'directory':str(root)}} if args.case == 'project_managed' or args.coordinator_fixture else {})['data']['id']
    print('SESSION', session, flush=True)
    if args.codex_bin:
        import urllib.parse
        location='?'+urllib.parse.urlencode({'location[directory]':str(root)})
        for attempt in range(70):
            plugins=api('/api/plugin'+location)['data']
            if any(a.get('id')=='opencode.config.agent' and a.get('state',{}).get('status')=='active' for a in plugins):
                break
            time.sleep(0.25)
        agents=api('/api/agent'+location)['data']
        print('PRIMARY', [a['id'] for a in agents if a.get('mode')=='primary'], flush=True)
        assert any(a['id']=='codex' and a['mode']=='primary' and not a.get('hidden') for a in agents)
        api(f'/api/session/{session}/agent','POST',{'agent':'codex'})
    api(f'/api/session/{session}/model', 'POST', {'model': {'providerID': 'fixture', 'id': model_name}})
    if args.coordinator_fixture:
        api(f'/api/session/{session}/agent', 'POST', {'agent':'orquestrador-1'})
    print('PROMPT', api(f'/api/session/{session}/prompt', 'POST', {'text': status_prompts.get(args.case,'Run the isolated file test, then reply.')}), flush=True)
    if args.case == 'wait_reuse':
        import sqlite3
        def durable_waits():
            path = base / 'data/opencode/opencode-stable.db'
            db = sqlite3.connect(path.as_uri() + '?mode=ro', uri=True)
            try:
                rows = db.execute("SELECT id, notification_id, status, recovery FROM job WHERE kind='android_wait' ORDER BY id").fetchall()
                return [(job, notice, state, json.loads(payload)) for job, notice, state, payload in rows]
            finally:
                db.close()
        other = api('/api/session', 'POST', {})['data']['id']
        api(f'/api/session/{other}/model', 'POST', {'model': {'providerID': 'fixture', 'id': model_name}})
        api(f'/api/session/{other}/prompt', 'POST', {'text': 'Observe the same fixture in another session.'})
    done_text = ('ADB conectado.' if args.case=='adb_status' else 'desativado no chat.') if args.case in status_prompts else 'FIXTURE_REPLY_OK'
    released = False
    for i in range(240 if args.qemu else 100):
        time.sleep(1)
        print('MEM', next((x.strip() for x in open(f'/proc/{p.pid}/smaps_rollup') if x.startswith('Pss:'))), flush=True)
        messages = api(f'/api/session/{session}/message')
        rendered = json.dumps(messages)
        if args.cancel_child and child_started.is_set():
            job_path = f'/api/experimental/job?sessionID={session}&kind=subagent'
            jobs = api(job_path)['data']
            assert len(jobs) == 1 and jobs[0]['status'] == 'running', jobs
            api(f"/api/experimental/job/{jobs[0]['id']}/cancel", 'POST')
            for _ in range(20):
                state = api(job_path)['data']
                if not state or state[0]['status'] == 'cancelled':
                    break
                time.sleep(0.25)
            assert not state or state[0]['status'] == 'cancelled', state
            print('COORDINATOR cancelled active child', flush=True)
            break
        if args.case in wait_cases and not released and wait_calls and 'FIXTURE_WAITING_FOR_EVENT' in rendered:
            jobs = api(f'/api/experimental/job?sessionID={session}&kind=android_wait')['data']
            assert len(jobs) == 1 and jobs[0]['status'] == 'running', jobs
            if args.case == 'wait_reuse':
                second = json.dumps(api(f'/api/session/{other}/message'))
                if 'FIXTURE_WAITING_FOR_EVENT' not in second:
                    continue
                other_jobs = api(f'/api/experimental/job?sessionID={other}&kind=android_wait')['data']
                assert len(other_jobs) == 1 and other_jobs[0]['id'] != jobs[0]['id']
                for history, job in [(rendered, jobs[0]), (second, other_jobs[0])]:
                    assert history.count('Monitoring GitHub Actions') == 2 and history.count(job['id']) >= 2
                assert len(wait_calls) == 2
                persisted = durable_waits()
                assert len(persisted) == len({r[1] for r in persisted}) == 2
                assert {r[0] for r in persisted} == {jobs[0]['id'], other_jobs[0]['id']}
                assert all(r[2] == 'running' for r in persisted)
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
            expected = 4 if args.case == "wait_reuse" else 2
            while len(wait_calls) != expected and time.monotonic() < deadline:
                time.sleep(0.2)
            assert len(wait_calls) == len(set(wait_calls)) == expected, 'The known observation was not reattached'
            time.sleep(2)
            assert len(requests) == before, 'Unexpected inference while resuming the observation'
            jobs_after = api(f'/api/experimental/job?sessionID={session}&kind=android_wait')['data']
            assert len(jobs_after) == 1 and jobs_after[0]['id'] == jobs[0]['id'], jobs_after
            if args.case == "wait_reuse":
                assert durable_waits() == persisted
            wait_release.set()
        if args.case in ('background','background_error') and not released and 'FIXTURE_WAITING_FOR_EVENT' in rendered:
            model_calls = len(requests)
            time.sleep(2)
            assert len(requests) == model_calls, 'Unexpected inference during the wait'
            (root / '.git' / 'fixture-release').touch()
            released = True
        if args.verify_stream and 'PARCIAL_CODEX_130' in rendered and done_text not in rendered:
            partial_visible.set()
        if done_text in rendered:
            if args.coordinator_fixture and rendered.count('FIXTURE_INDEPENDENT_FINDING') < 2:
                continue
            if args.case == 'wait_reuse':
                second = json.dumps(api(f'/api/session/{other}/message'))
                if 'FIXTURE_REPLY_OK' not in second:
                    continue
                assert second.count('ANDROID_WAIT_ACTUAL_RESULT') == 1 and len(wait_calls) == 4
            break
    if args.cancel_child:
        assert child_started.is_set() and state is not None
        assert 'FIXTURE_INDEPENDENT_FINDING' not in rendered
        raise SystemExit(0)
    assert done_text in rendered or (args.case == 'wait_cancel' and wait_cancelled.is_set()), 'No assistant reply'
    if args.verify_stream:
        assert partial_ok.is_set() and rendered.count('PARCIAL_CODEX_130')==1 and rendered.count('FIXTURE_REPLY_OK')==1, 'Streaming missing or duplicated'
        print('VISIBLE_BEFORE_COMPLETION',flush=True)
    print('FILES', list(root.iterdir()), flush=True)
    transcript = json.dumps(requests, ensure_ascii=False)
    if args.case in wait_cases:
        assert not wait_errors, wait_errors
        if args.case == 'wait_reuse':
            assert not durable_waits()
            p.kill()
            p.wait(timeout=15)
            p.stdin.close()
            p = start_engine()
            endpoint = ready(p)
            time.sleep(6)
            for key in (session, other):
                history = json.dumps(api(f'/api/session/{key}/message'))
                assert history.count('ANDROID_WAIT_ACTUAL_RESULT') == 1 and 'FIXTURE_REPLY_OK' in history
            assert len(wait_calls) == 4 and not durable_waits() and not wait_errors
        if args.case == 'wait_revoked':
            assert len(wait_calls) == 1, wait_calls
            assert rendered.count('Permission to observe this operation was revoked') == 1, rendered
        elif args.case != 'wait_cancel':
            assert released and rendered.count('ANDROID_WAIT_ACTUAL_RESULT') == 1, rendered
        print('ANDROID_WAIT_FIXTURE_OK', args.case, flush=True)
    elif args.case == 'project_managed':
        sent = json.dumps(requests,ensure_ascii=False)
        results = [m['content'] for m in requests[-1]['messages'] if m['role'] == 'tool']
        assert 'RULE_FIXTURE_058' in sent and 'SKILL_FIXTURE_067' in sent
        if not args.codex_bin:
            assert 'GLOBAL_RULE_FIXTURE_314' in sent
        assert 'CACHE_FIXTURE_883' not in json.dumps(requests[0])
        assert 'resultado correto' in results[0] and 'CACHE_FIXTURE_883' in results[1] and 'SCOPE_OK' in results[2], results
        if args.codex_bin:
            assert all(m['tool_call_id'].startswith('cx_') for m in requests[-1]['messages'] if m['role']=='tool')
            assert 'Codex CLI' in sent and 'FIXTURE_REPLY_OK' in rendered
            print('CODEX_MCP_OK')
        print('MANAGED_PROJECT_OK')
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
    elif args.case in ('background','background_error'):
        assert released, 'The command was never released by the fixture'
        results = [msg['content'] for msg in requests[-1]['messages'] if msg['role'] == 'tool']
        last = json.loads(results[-1])
        if args.case == 'background_error':
            assert not last['checksPassed'] and last['steps'][0]['exit'] == 7, results
        else:
            assert last['checksPassed'], results
        assert 'BACKGROUND_RESULT_OK' in rendered and '<background-result' in rendered
    elif args.case in status_prompts:
        assert len(wait_calls)==1 and not wait_errors, (wait_calls,wait_errors)
        assert not any(r.get('tools') for r in requests), 'Unexpected inference for a status question'
        print('LOCAL_STATUS',done_text,flush=True)
    elif args.case == 'batch_guard':
        assert not (root/'guess.txt').exists(), 'Guessed write ran before read result'
        assert 'Deferred without execution' in transcript
        assert (root/'result.txt').read_text() == 'source'
        assert (root/'file.txt').read_text() == 'source\n'
        assert any(r.get('parallel_tool_calls') is False for r in requests if r.get('tools'))
        assert 'source' in [m['content'] for m in requests[-1]['messages'] if m['role']=='tool'][-1]
    elif args.case == 'context_index':
        results=[json.loads(msg['content']) for msg in requests[-1]['messages'] if msg['role']=='tool']
        assert results[0]['notes']=='Keep the floating button', results
        assert results[1]['hits']==0 and results[2]['hits']==2,results
        assert not results[2]['semantic'] and results[2]['count']==2,results
    elif args.case == 'delivery':
        results = [msg["content"] for msg in requests[-1]["messages"] if msg["role"]=="tool"]
        assert (root/'output.txt').read_text()=='okay'
        assert 'PREMATURE_DONE' in rendered and 'Verificações em aberto' in json.dumps(messages,ensure_ascii=False)
        assert json.loads(results[-1])['delivery']=='verified'
        assert sum(bool(r.get('tools')) for r in requests)==5, len(requests)
    elif args.case == 'checks':
        results = [msg['content'] for msg in requests[-1]['messages'] if msg['role']=='tool']
        registered = json.loads(results[0])
        assert registered['next'] == ['build'] and registered['steps'][0]['inputs'] == ['file.txt'], registered
        assert 'Dependências pendentes' in results[1]
        assert json.loads(results[4])['checksPassed']
        replanned = json.loads(results[5])
        assert replanned['checksPassed'] and replanned['plan'] != registered['plan'], replanned
        assert replanned['steps'][0]['priority'] == 60, replanned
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
        if args.coordinator_fixture:
            batch = next([m['content'] for m in r['messages'] if m['role'] == 'tool'] for r in requests
                         if len([m for m in r['messages'] if m['role'] == 'tool']) == 5)
            assert any('ANDROID_COORDINATOR_SUPPLEMENT_123' in str(m.get('content'))
                       for r in requests if r not in child_requests for m in r.get('messages', []) if m.get('role') == 'system')
            # Inspect each real provider request issued by the five delegated sessions.
            markers = ('ANDROID_COORDINATOR_SUPPLEMENT_123', 'GLOBAL_RULE_FIXTURE_314', 'RULE_FIXTURE_058')
            own_markers = {'audit': 'ANDROID_REVIEW_SUPPLEMENT_456', 'chat': 'ANDROID_INVESTIGATOR_SUPPLEMENT_789'}
            tester_marker = 'Proponha casos de teste reproduzíveis'
            for r in child_requests:
                system = '\n'.join(str(m.get('content')) for m in r.get('messages', []) if m.get('role') == 'system')
                assert all(marker in system for marker in markers), (r['model'], system)
                if tester_marker in system:
                    # The fixture leaves android-tester without its own model, so it inherits chat, but
                    # it must keep its tester prompt without the investigator supplement.
                    assert r['model'] == 'chat', r['model']
                    assert all(marker not in system for marker in own_markers.values()), r['model']
                else:
                    assert own_markers[r['model']] in system, (r['model'], system)
                    assert all(marker not in system for model, marker in own_markers.items() if model != r['model']), r['model']
                assert 'Só você edita arquivos e executa testes' not in system, r['model']
                assert 'ANDROID_COLLIDED_CUSTOM_PROMPT_321' not in system, r['model']
                assert system.count('ANDROID_COORDINATOR_SUPPLEMENT_123') == 1, r['model']
            print('COORDINATOR_CHILD_INSTRUCTIONS_OK', flush=True)
            assert rendered.count('FIXTURE_INDEPENDENT_FINDING') >= 2
            assert all('working in the background' in batch[i] for i in range(5))
            assert {request['model'] for request in child_requests
                    if 'Expected value was removed.' in str(request['messages'])} == {'audit', 'chat'}
            assert all('android-programmer:' not in str(tool) for request in requests
                       for tool in request.get('tools', []) if tool['function']['name'] == 'subagent')
            print('COORDINATOR five read-only child sessions admitted, reports delivered')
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
        assert (root / 'Sample.kt').read_text() == syntax_sources['Sample.kt']
    elif args.case == 'intel':
        assert (root / 'main.ts').read_text() == sample.replace('value','amount')
        results = [json.loads(msg['content']) for msg in requests[-1]['messages'] if msg['role']=='tool']
        assert results[1]['rows'][0]['resolved']==str(root/'math.ts')
        assert results[2]['count']==2
        assert results[3]['rows'][0]['file']==str(root/'math.ts')
        assert results[4]['count']==0
    elif args.case == 'edit':
        assert 'return 42' in (root / 'test.py').read_text()
        assert 'Análise lexical' in transcript
    elif args.case == 'loop':
        assert (root / 'quotes.py').read_text() == '‘olá’'
        assert 'Falhas repetidas' in transcript
    elif args.case == 'rollback':
        assert 'Reversão' in transcript
        assert not (root / 'other.py').exists()
        assert not (root / 'bad.json').exists()
    else:
        assert 'print(42)' in (root / 'other.py').read_text()
finally:
    children_released.set()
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

"""Compare two compiled engines with identical deterministic fixtures; no remote model calls."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--baseline', type=Path, required=True, help='Native directory containing the original engine')
parser.add_argument('--candidate', type=Path, required=True)
parser.add_argument('--baseline-ref', required=True)
parser.add_argument('--candidate-ref', required=True)
parser.add_argument('--output', type=Path, required=True)
parser.add_argument('--fixture-script', type=Path, default=Path('standalone/tests/host-tools.py'))
args = parser.parse_args()
args.output.parent.mkdir(parents=True, exist_ok=True)
rows = []
for label, directory, revision in [('baseline', args.baseline, args.baseline_ref), ('candidate', args.candidate, args.candidate_ref)]:
    with (directory / 'libopencode.so').open('rb') as binary:
        digest = hashlib.file_digest(binary, 'sha256').hexdigest()
    for case in ('checks', 'loop', 'wait_compaction'):
        started = time.monotonic()
        log = args.output.parent / f'comparison-{label}-{case}.log'
        with log.open('w') as sink:
            result = subprocess.run([sys.executable, str(args.fixture_script), '--native-dir', str(directory.resolve()), case],
                                    stdout=sink, stderr=subprocess.STDOUT, timeout=240)
        elapsed = time.monotonic() - started
        text = log.read_text()
        pss = [int(value) for value in re.findall(r'MEM Pss:\s+(\d+) kB', text)]
        requests = [line for line in text.splitlines() if line.startswith('MODEL_REQUEST ')]
        rows.append({'engine': label, 'ref': revision, 'binarySHA256': digest, 'fixture': case, 'passed': result.returncode == 0,
                     'elapsedSeconds': round(elapsed, 3), 'modelRequests': len(requests),
                     'primaryRequests': sum(not line.endswith('tools []') for line in requests),
                     'sampledPeakPssKiB': max(pss) if pss else None, 'pssSamples': len(pss), 'log': log.name})
        print(json.dumps(rows[-1]), flush=True)
report = {'fixtureSHA256': hashlib.sha256(args.fixture_script.read_bytes()).hexdigest(), 'method': 'One run per fixture per engine on the same Linux host, deterministic local provider. Durations include process startup and fixture waits. PSS is sampled once per second and excludes Android UI, WARP and child processes; not an Android RAM measurement or statistical performance claim.', 'runs': rows}
args.output.write_text(json.dumps(report, indent=2) + '\n')
if any(not row['passed'] for row in rows):
    sys.exit(1)

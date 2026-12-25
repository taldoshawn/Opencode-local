#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
bash -n standalone/scripts/check-140.sh standalone/scripts/test140.sh standalone/scripts/build-local.sh
python3 -c "import ast; ast.parse(open('scripts/restore-runtime.py', encoding='utf-8').read(), filename='scripts/restore-runtime.py')"
bash standalone/scripts/test130.sh
if ! command -v bun >/dev/null 2>&1; then
  echo "Bun não encontrado; guard.test.ts é obrigatório neste script." >&2
  exit 1
fi
bun test standalone/tests/guard.test.ts

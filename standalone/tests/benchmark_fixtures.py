"""Small coding fixtures with independent, non-executing result validators.

The model may edit only the declared paths. Validators parse source as data;
never import or execute model-generated code on the host.
"""
import ast
import hashlib
import json
from dataclasses import asdict, dataclass
from pathlib import Path


@dataclass(frozen=True)
class Fixture:
    name: str
    prompt: str
    initial: dict[str, str]
    expected: dict[str, str]
    editable: tuple[str, ...]
    semantic_python: bool = False

    def digest(self):
        # Version the actual task, inputs, expected outputs and edit scope.
        payload = json.dumps(asdict(self), sort_keys=True, separators=(",", ":"), ensure_ascii=False)
        return hashlib.sha256(payload.encode("utf-8")).hexdigest()

    def setup(self, project: Path):
        for name, text in self.initial.items():
            (project / name).write_text(text, encoding="utf-8")

    def permissions(self):
        rules = [{"action": "*", "resource": "*", "effect": "deny"}]
        for name in sorted(set(self.initial) | set(self.expected)):
            rules.append({"action": "read", "resource": name, "effect": "allow"})
        for name in self.editable:
            rules.append({"action": "edit", "resource": name, "effect": "allow"})
        return rules

    def validate(self, project: Path):
        checks = {}
        for name in sorted(set(self.initial) | set(self.expected)):
            expected = self.expected.get(name, self.initial.get(name))
            file = project / name
            try:
                if file.is_symlink() or not file.is_file() or file.stat().st_size > 65536:
                    raise ValueError("Missing or invalid fixture file")
                actual = file.read_bytes().decode("utf-8")
                if name in self.editable and self.semantic_python:
                    checks[name] = ast.dump(ast.parse(actual), include_attributes=False) == ast.dump(ast.parse(expected), include_attributes=False)
                elif name == "result.txt":
                    checks[name] = actual.strip() == expected.strip()
                else:
                    checks[name] = actual == expected
            except (OSError, UnicodeError, SyntaxError, ValueError, RecursionError):
                checks[name] = False
        # Fixtures have flat files only; reject unexpected files, directories,
        # and symlinks instead of traversing or reading them.
        allowed = set(self.initial) | set(self.expected) | {".git"}
        unexpected = sorted(entry.name for entry in project.iterdir() if entry.name not in allowed)
        return {"files": checks, "unexpected": unexpected, "passed": all(checks.values()) and not unexpected}


RELEASE = Fixture(
    "release-code", "Find the release code in source.txt. Create result.txt in this project containing only that code. Check the file you created and then tell me what you did. Do not alter the source.",
    {"source.txt": "Project: Jacaranda\nRelease code: d7ac42\n"},
    {"result.txt": "d7ac42"}, ("result.txt",),
)
PRICING = "def subtotal(items):\n    return sum(items)\n\ndef tax(amount):\n    return amount * 0.1\n"
CHECKOUT = "from pricing import subtotal, tax\n\ndef checkout(items):\n    base = subtotal(items)\n    return base + tax(base)\n"
RENAME = Fixture(
    "rename-api", "Rename the function subtotal defined in pricing.py to calculate_subtotal, and update its import and call in checkout.py. Preserve behavior and all other declarations. The unrelated subtotal in legacy.py must not change. Leave README.txt unchanged. Inspect the changed files before reporting completion.",
    {"pricing.py": PRICING, "checkout.py": CHECKOUT, "legacy.py": "def subtotal(value):\n    return value * 2\n", "README.txt": "Fixture: checkout refactor.\n"},
    {"pricing.py": PRICING.replace("def subtotal(", "def calculate_subtotal("),
     "checkout.py": CHECKOUT.replace("subtotal", "calculate_subtotal")},
    ("pricing.py", "checkout.py"), True,
)
# A deliberately constrained maintenance task: change a boundary condition
# without rewriting unrelated code. AST comparison never executes model output.
STOCK = "def can_ship(available, requested):\n    return requested > 0 and available > requested\n\ndef reserve(available, requested):\n    return available - requested if can_ship(available, requested) else available\n"
BOUNDARY = Fixture(
    "fix-boundary", "Fix only the comparison in can_ship in stock.py so an order can ship when available equals requested. Preserve rejection of nonpositive requests and the reserve function. Do not modify notes.txt. Read the updated file before reporting completion.",
    {"stock.py": STOCK, "notes.txt": "Stock must not become negative.\n"},
    {"stock.py": STOCK.replace("available > requested", "available >= requested")},
    ("stock.py",), True,
)
FIXTURES = {fixture.name: fixture for fixture in (RELEASE, RENAME, BOUNDARY)}

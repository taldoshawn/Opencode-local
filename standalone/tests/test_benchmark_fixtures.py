import tempfile
import unittest
from pathlib import Path
from benchmark_fixtures import RELEASE, RENAME, BOUNDARY


class BenchmarkValidation(unittest.TestCase):
    def test_rename_requires_both_files_and_preserves_unrelated_code(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            RENAME.setup(root)
            self.assertFalse(RENAME.validate(root)["passed"])
            (root / "pricing.py").write_text(RENAME.expected["pricing.py"])
            self.assertFalse(RENAME.validate(root)["passed"])
            (root / "checkout.py").write_text(RENAME.expected["checkout.py"] + "\n# formatting is permitted\n")
            self.assertTrue(RENAME.validate(root)["passed"])
            (root / "legacy.py").write_text("def calculate_subtotal(value): return value * 2")
            self.assertFalse(RENAME.validate(root)["passed"])

    def test_rejects_semantic_changes_and_unexpected_outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            RENAME.setup(root)
            for name, text in RENAME.expected.items():
                (root / name).write_text(text)
            (root / "extra.py").write_text("raise RuntimeError('must never execute')")
            self.assertFalse(RENAME.validate(root)["passed"])
            (root / "extra.py").unlink()
            (root / "pricing.py").write_text(RENAME.expected["pricing.py"].replace("sum(items)", "0"))
            self.assertFalse(RENAME.validate(root)["passed"])

    def test_boundary_change_preserves_unrelated_code(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            BOUNDARY.setup(root)
            self.assertFalse(BOUNDARY.validate(root)["passed"])
            (root / "stock.py").write_text(BOUNDARY.expected["stock.py"])
            self.assertTrue(BOUNDARY.validate(root)["passed"])
            (root / "stock.py").write_text(BOUNDARY.expected["stock.py"].replace("requested > 0", "requested >= 0"))
            self.assertFalse(BOUNDARY.validate(root)["passed"])

    def test_release_preserves_source_and_rejects_symlinks(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            RELEASE.setup(root)
            (root / "result.txt").write_text("d7ac42\n")
            self.assertTrue(RELEASE.validate(root)["passed"])
            (root / "result.txt").unlink()
            (root / "result.txt").symlink_to(root / "source.txt")
            self.assertFalse(RELEASE.validate(root)["passed"])


if __name__ == "__main__":
    unittest.main()

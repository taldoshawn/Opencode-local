import copy
import unittest
from benchmark_compare import compare, LIMITS, PROTOCOL
from benchmark_fixtures import FIXTURES


def suite(engine):
    return [{"protocol": PROTOCOL, "limits": LIMITS, "case": name, "fixture_digest": fixture.digest(),
             "trial": trial, "model": "local-model", "model_revision": "pinned-revision", "engine_digest": engine * 64,
             "elapsed_seconds": 10 + trial, "passed": True, "independent_validation": {
                 "files": dict.fromkeys(set(fixture.initial) | set(fixture.expected), True), "unexpected": [], "passed": True},
             "tool_sequence_verified": True, "streamed": True, "final_reply": True, "errors": []}
            for name, fixture in FIXTURES.items() for trial in range(1, 4)]


class ComparisonTests(unittest.TestCase):
    def test_matched_trials_and_regression(self):
        baseline, candidate = suite("a"), suite("b")
        self.assertEqual(compare(baseline, candidate)["candidate"]["passed"], 9)
        candidate[0]["streamed"] = candidate[0]["passed"] = False
        result = compare(baseline, candidate)
        self.assertFalse(result["no_observed_regressions"])
        self.assertFalse(result["all_candidate_passed"])
        self.assertEqual(result["regressions"], [[candidate[0]["case"], candidate[0]["trial"]]])

    def test_equal_failures_do_not_make_the_candidate_pass(self):
        baseline, candidate = suite("a"), suite("b")
        for row in baseline + candidate:
            row["streamed"] = row["passed"] = False
        result = compare(baseline, candidate)
        self.assertTrue(result["no_observed_regressions"])
        self.assertFalse(result["all_candidate_passed"])

    def test_missing_duplicate_and_mismatched_trials(self):
        baseline = suite("a")
        for candidate in (suite("b")[:-1], suite("b") + suite("b")[:1]):
            with self.assertRaises(ValueError):
                compare(baseline, candidate)
        candidate = suite("b")
        for row in candidate:
            row["model_revision"] = "another-revision"
        with self.assertRaises(ValueError):
            compare(baseline, candidate)

    def test_does_not_trust_assertion_of_pass(self):
        baseline = suite("a")
        for change in ("missing_file", "wrong_digest", "false_flag", "unknown_revision"):
            candidate = copy.deepcopy(suite("b"))
            row = candidate[0]
            if change == "missing_file":
                row["independent_validation"]["files"].pop(next(iter(row["independent_validation"]["files"])))
            elif change == "wrong_digest":
                row["fixture_digest"] = "x" * 64
            elif change == "false_flag":
                row["final_reply"] = False
            else:
                row["model_revision"] = None
            with self.assertRaises(ValueError):
                compare(baseline, candidate)


if __name__ == "__main__":
    unittest.main()

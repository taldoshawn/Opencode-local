"""Compare recorded runs of the small, opt-in local coding fixtures.

This is an offline comparison of reports, not an agent runner. Reports are not
attestations: model revision and measurements are supplied by the operator.
"""
import argparse
import json
import math
import re
import statistics
from pathlib import Path
from benchmark_fixtures import FIXTURES

PROTOCOL = "local-coding-fixtures-v2"
LIMITS = {"context": 16384, "output": 1024, "task_seconds": 360}
DIGEST = re.compile(r"[0-9a-f]{64}")
MIN_TRIALS = 3


def load_reports(path):
    # A fixed upper bound prevents accidental ingestion of large logs.
    if path.stat().st_size > 16 * 1024 * 1024:
        raise ValueError("report exceeds 16 MiB")
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def checked_suite(reports):
    if not reports or len(reports) > len(FIXTURES) * 100:
        raise ValueError("empty or oversized suite")
    rows = {}
    identities = set()
    for report in reports:
        case = report.get("case")
        fixture = FIXTURES.get(case)
        trial = report.get("trial")
        if (not fixture or type(trial) is not int or not 1 <= trial <= 100
                or report.get("protocol") != PROTOCOL or report.get("fixture_digest") != fixture.digest()
                or report.get("limits") != LIMITS):
            raise ValueError("incompatible fixture, trial, protocol or limits")
        model, revision, engine = (report.get(key) for key in ("model", "model_revision", "engine_digest"))
        if not isinstance(model, str) or not model.strip() or not isinstance(revision, str) or not revision.strip():
            raise ValueError("exact model revision is required")
        if not isinstance(engine, str) or not DIGEST.fullmatch(engine):
            raise ValueError("invalid engine digest")
        identities.add((model, revision, engine))
        elapsed = report.get("elapsed_seconds")
        if type(elapsed) not in (int, float) or not math.isfinite(elapsed) or elapsed < 0:
            raise ValueError("invalid elapsed time")
        validation = report.get("independent_validation")
        if not isinstance(validation, dict) or not isinstance(validation.get("files"), dict) or not isinstance(validation.get("unexpected"), list):
            raise ValueError("missing independent validation")
        checks = validation["files"]
        if set(checks) != set(fixture.initial) | set(fixture.expected) or any(type(value) is not bool for value in checks.values()):
            raise ValueError("incomplete file evidence")
        independent_pass = all(checks.values()) and not validation["unexpected"]
        if validation.get("passed") is not independent_pass:
            raise ValueError("inconsistent independent validation")
        flags = [report.get(name) for name in ("tool_sequence_verified", "streamed", "final_reply")]
        if any(type(value) is not bool for value in flags) or not isinstance(report.get("errors"), list):
            raise ValueError("incomplete execution evidence")
        passed = independent_pass and all(flags) and not report["errors"]
        if report.get("passed") is not passed:
            raise ValueError("inconsistent pass result")
        if (case, trial) in rows:
            raise ValueError("duplicate case/trial")
        rows[case, trial] = report
    if len(identities) != 1:
        raise ValueError("mixed model or engine identities")
    trials = {trial for _, trial in rows}
    if len(trials) < MIN_TRIALS or trials != set(range(1, len(trials) + 1)) or set(rows) != {(case, trial) for case in FIXTURES for trial in trials}:
        raise ValueError("require a complete suite with at least three consecutive trials per case")
    return rows, next(iter(identities))


def compare(baseline, candidate):
    before, old_identity = checked_suite(baseline)
    after, new_identity = checked_suite(candidate)
    if old_identity[:2] != new_identity[:2] or before.keys() != after.keys():
        raise ValueError("use the same model revision and trials for both engines")
    def summary(rows):
        return {"passed": sum(r["passed"] for r in rows), "total": len(rows),
                "median_seconds": statistics.median(r["elapsed_seconds"] for r in rows)}
    regressions = sorted([list(key) for key in before if before[key]["passed"] and not after[key]["passed"]])
    return {"protocol": PROTOCOL, "model": old_identity[0], "model_revision": old_identity[1],
            "baseline_engine": old_identity[2], "candidate_engine": new_identity[2],
            "baseline": summary(list(before.values())), "candidate": summary(list(after.values())),
            "cases": {case: {"baseline": summary([r for (c, _), r in before.items() if c == case]),
                             "candidate": summary([r for (c, _), r in after.items() if c == case])} for case in sorted(FIXTURES)},
            "regressions": regressions, "no_observed_regressions": not regressions,
            "all_candidate_passed": all(r["passed"] for r in after.values()),
            "scope": "Small constrained fixtures and operator-supplied reports; not proof of general coding parity."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    try:
        result = compare(load_reports(args.baseline), load_reports(args.candidate))
    except (OSError, ValueError, TypeError, AttributeError) as exc:
        parser.error(str(exc))
    print(json.dumps(result, indent=2))
    return 0 if result["no_observed_regressions"] and result["all_candidate_passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

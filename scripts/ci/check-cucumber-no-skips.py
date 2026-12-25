#!/usr/bin/env python3
"""Fail CI if Cucumber JSON report has < 47 scenarios, 0 @adm-* scenarios, or any skipped/pending/undefined/failed step."""
import json
import pathlib
import sys

report_path = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "target/cucumber.json")
if not report_path.is_file():
    print(f"FAIL: missing Cucumber report {report_path}", file=sys.stderr)
    sys.exit(1)

features = json.loads(report_path.read_text(encoding="utf-8"))
total_scenarios = 0
adm_scenarios = 0
bad_steps = []

for feat in features:
    feat_tags = [t.get("name", "") for t in feat.get("tags", [])]
    for elem in feat.get("elements", []):
        if elem.get("type") != "scenario":
            continue
        total_scenarios += 1
        elem_tags = feat_tags + [t.get("name", "") for t in elem.get("tags", [])]
        if any(t.startswith("@adm-") for t in elem_tags):
            adm_scenarios += 1
        for step in elem.get("steps", []):
            status = (step.get("result") or {}).get("status", "undefined")
            if status in ("skipped", "pending", "undefined", "failed"):
                bad_steps.append(f"{feat.get('name')} :: {elem.get('name')} :: {step.get('name')} -> {status}")

print(f"cucumber.json: total_scenarios={total_scenarios}, adm_scenarios={adm_scenarios}, bad_steps={len(bad_steps)}")
if total_scenarios < 47:
    print(f"FAIL: expected >= 47 executed scenarios, found {total_scenarios}", file=sys.stderr)
    sys.exit(1)
if adm_scenarios < 1:
    print("FAIL: expected >= 1 executed @adm-* scenario, found 0", file=sys.stderr)
    sys.exit(1)
if bad_steps:
    for item in bad_steps[:20]:
        print(f"FAIL: {item}", file=sys.stderr)
    sys.exit(1)
print("PASS: >= 47 scenarios (>= 1 @adm-*) executed with 0 skipped/pending/undefined/failed steps.")

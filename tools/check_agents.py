"""Validate scoped capability coverage against Gradle's JUnit XML for the Agents module."""
import csv
from collections import Counter
from pathlib import Path
import sys
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]


def registry():
    with (ROOT / "spec/agents.tsv").open() as f:
        rows = list(csv.DictReader(f, delimiter="\t"))
    seen = set()
    for row in rows:
        for name in row["python"].split(","):
            if not name or name in seen:
                sys.exit(f"Missing or duplicate Agents symbol {name!r}")
            seen.add(name)
        status = row["status"]
        if status in {"missing", "external"}:
            if row["test"] != "-" or row["kotlin"] != "-":
                sys.exit(f"Unexpected mapping: {row}")
        elif status in {"tested", "extension", "partial"}:
            if not row["test"] or not row["kotlin"] or "-" in (row["test"], row["kotlin"]):
                sys.exit(f"Missing Kotlin mapping: {row}")
        else:
            sys.exit(f"Unknown status: {row}")
        if status in {"partial", "external", "missing"} and not row["limits"]:
            sys.exit(f"Missing coverage limits: {row}")
    return rows


def check_exports(exports):
    listed = {name for row in registry() if row["status"] != "extension"
              for name in row["python"].split(",") if "." not in name}
    drift = listed.symmetric_difference(exports)
    if drift:
        sys.exit(f"Agents SDK exports differ from registry: {sorted(drift)}")


if __name__ == "__main__":
    rows = registry()
    results = ROOT / "openai-agents/build/test-results/test"
    passed = set()
    for report in results.glob("TEST-*.xml"):
        for case in ElementTree.parse(report).iter("testcase"):
            if not any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
                cls = case.attrib["classname"].removeprefix("dev.oai.agents.")
                name = case.attrib["name"].removesuffix("()")
                passed.add(f"{cls}.{name}")
    expected = {name for row in rows if row["test"] != "-" for name in row["test"].split(",")}
    if not expected or not expected <= passed:
        sys.exit(f"Missing successful Agents tests (run ./gradlew test): {sorted(expected - passed)}")
    counts = Counter(row["status"] for row in rows)
    print(f"Agents scenarios: {dict(counts)}. Verified {len(expected)} Kotlin tests.")
    if "--strict" in sys.argv and (counts["missing"] or counts["partial"]):
        sys.exit("Agents parity is incomplete. See spec/agents.tsv.")

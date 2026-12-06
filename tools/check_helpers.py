"""Compare Python resource helpers, public Kotlin declarations, and successful JUnit tests."""
import csv
import json
import re
import sys
from collections import Counter
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
CLIENT = ROOT / "openai-client"


def kotlin_methods():
    """Resource members are generated. Handwritten methods are extension functions."""
    sources = CLIENT / "src/main/kotlin/dev/oai/client"
    methods = set()
    resource = None
    for line in (sources / "Resources.kt").read_text().splitlines():
        if line.startswith("class "):
            resource = line.split()[1]
        if line == "}":
            resource = None
        member = re.match(r"    (?:suspend )?fun (\w+)\(", line)
        if resource and member:
            methods.add(f"{resource}.{member.group(1)}")
    for source in sources.glob("*.kt"):
        methods.update(re.findall(r"^(?:suspend )?fun (?:<[^>]+> )?(\w+Resource\.\w+)\(",
                                  source.read_text(), re.M))
    return methods


def main():
    with (ROOT / "spec/helpers.tsv").open() as file:
        rows = list(csv.DictReader(file, delimiter="\t"))
    expected = Counter(json.loads((ROOT / "spec/python.json").read_text())["helpers"])
    listed = Counter(row["python"] for row in rows)
    if not expected or expected != listed:
        sys.exit(f"Helper registry differs from SDK: missing {expected - listed}, extra {listed - expected}")
    methods = kotlin_methods()
    passed = set()
    for path in (CLIENT / "build/test-results/test").glob("TEST-*.xml"):
        for case in ElementTree.parse(path).iter("testcase"):
            if not any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
                cls = case.attrib["classname"].removeprefix("dev.oai.client.")
                passed.add(f"{cls}.{case.attrib['name'].removesuffix('()')}")
    for row in rows:
        if row["status"] not in {"tested", "partial"} or (row["status"] == "partial" and not row["limits"]):
            sys.exit(f"Invalid coverage status: {row}")
        if row["kotlin"] not in methods:
            sys.exit(f"Unknown Kotlin method: {row}")
        if not set(row["test"].split(",")) <= passed:
            sys.exit(f"Missing successful test (run ./gradlew test): {row}")
    counts = Counter(row["status"] for row in rows)
    print(f"{len(rows)} client resource helpers: {dict(counts)}")
    if "--strict" in sys.argv and counts["partial"]:
        sys.exit("Helper parity is incomplete. See spec/helpers.tsv.")


if __name__ == "__main__":
    main()

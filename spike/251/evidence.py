"""Print the harness evidence; fail if an IP address got into it."""
import json, re, sys
from collections import Counter
from pathlib import Path
from xml.etree import ElementTree

text = (Path(sys.argv[1]) / "evidence.jsonl").read_text()
if re.search(r"\b\d{1,3}(\.\d{1,3}){3}\b", text):
    raise SystemExit("An address is in the evidence")
for line in text.splitlines():
    row = json.loads(line)
    print(f"\n[{row['platform']}] {row['scenario']}\n  outcome: {row['outcome']}")
    web = row["web"] or {}
    print("  web pair:", json.dumps(web.get("stats")))
    for signal, count in Counter(row["signals"]).items():
        if " offer: " in signal or " answer: " in signal:
            continue  # SDP attribute names are recorded in run 51567762342
        print(f"  {count}x {signal}")
sys.stdout.flush()
bad = 0
for report in Path(sys.argv[2]).rglob("TEST-*.xml") if len(sys.argv) > 2 else []:
    for case in ElementTree.parse(report).getroot().iter("testcase"):
        failure = case.find("failure")
        bad += failure is not None
        print("FAILED" if failure is not None else "passed", case.attrib["name"], (failure.text or "")[:600] if failure is not None else "")
sys.exit(bool(bad))

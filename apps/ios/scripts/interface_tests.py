"""List one part of the interface tests, so that several Macs can share them.

`interface_tests.py 2 3` prints the second of three parts, one test on each line.
"""

import pathlib
import re
import sys

part, parts = int(sys.argv[1]), int(sys.argv[2])
if not 1 <= part <= parts:
    raise SystemExit("The part must be between 1 and the number of parts")

tests = []
for source in sorted((pathlib.Path(__file__).parent.parent / "PatchworkUITests").glob("*.swift")):
    text = source.read_text()
    names = re.findall(r"^    func (test\w+)\(\)", text, re.M)
    classes = re.findall(r"^final class (\w+): XCTestCase", text, re.M)
    # A test this misses would never run, so anything unusual stops the check.
    if len(names) != len(re.findall(r"\bfunc test", text)) or (names and len(classes) != 1):
        raise SystemExit(f"{source.name}: needs one test class, with each test on a line of its own")
    tests += [f"PatchworkUITests/{classes[0]}/{name}" for name in names]

print("\n".join(tests[part - 1 :: parts]))

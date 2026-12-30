#!/bin/sh
# Lint docs/PRINCIPLES.md and docs/GOALS.md structure.
set -eu
root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
python3 - "$root" <<'PY'
import re, sys
from pathlib import Path
root = Path(sys.argv[1])
principle = re.compile(r"^\d+\. When .+ conflicts with .+, choose .+, because .+( \(待確認\))?$")
errors = []
lines = (root / "docs/PRINCIPLES.md").read_text().splitlines()
numbered = [line for line in lines if re.match(r"^\d+\. ", line)]
if not numbered:
    errors.append("docs/PRINCIPLES.md has no numbered principles")
for line in numbered:
    if not principle.match(line):
        errors.append("bad principle: " + line)
goals = (root / "docs/GOALS.md").read_text()
for name in ("Input / IME", "Frame pacing", "Frame generation", "XR", "Power / thermal"):
    if f"## {name}" not in goals:
        errors.append("missing subsystem " + name)
for field in ("Metric:", "Current:", "Target:", "Must not regress:"):
    if goals.count(field) < 5:
        errors.append("missing field " + field)
agents = (root / "AGENTS.md").read_text()
for token in ("PASS", "CLOSE", "FAIL", "docs/PRINCIPLES.md", "docs/GOALS.md"):
    if token not in agents:
        errors.append("AGENTS.md missing " + token)
if errors:
    print("\n".join(errors))
    sys.exit(1)
print("decision docs: ok")
PY

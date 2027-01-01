#!/bin/sh
# Lint docs/PRINCIPLES.md and docs/GOALS.md structure.
set -eu
root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
python3 - "$root" <<'PY'
import re, sys
from pathlib import Path
root = Path(sys.argv[1])
principle = re.compile(r"^\d+\. When .+ conflicts with .+, choose .+, because .+$")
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
principles_text = (root / "docs/PRINCIPLES.md").read_text()
if "待確認" in principles_text:
    errors.append("docs/PRINCIPLES.md still has a 待確認 mark")

# P12: realtime policies and SGSR must stay out of the app and the GPU governor.
for path in (root / "app/src").rglob("*"):
    if path.suffix not in {".c", ".cpp", ".h", ".java", ".kt"}:
        continue
    text = path.read_text(errors="ignore")
    if "SCHED_FIFO" in text or "SCHED_RR" in text:
        errors.append(f"{path.relative_to(root)} uses SCHED_FIFO or SCHED_RR")
for rel in (
    "app/src/main/runtime/display/GpuLoadCapGovernor.kt",
    "app/src/main/runtime/display/SessionPerformanceController.kt",
):
    text = (root / rel).read_text(errors="ignore")
    if "SGSR" in text or "sgsr" in text:
        errors.append(f"{rel} wires SGSR into the GPU governor path")

# P12: flavor manifests already set appCategory=game. Any other manifest must not add it.
allowed_game_category = {
    "app/src/standard/AndroidManifest.xml",
    "app/src/pubg/AndroidManifest.xml",
}
for path in (root / "app/src").rglob("AndroidManifest.xml"):
    rel = str(path.relative_to(root))
    if 'android:appCategory="game"' in path.read_text(errors="ignore") and rel not in allowed_game_category:
        errors.append(f"{rel} adds android:appCategory=game")

# P11: the pacer test must keep both the 72 Hz divisible combos and custom22 30→60.
pacer = (root / "app/src/test/cpp/lsfg_pacer_combo_test.cpp").read_text()
for needle in (
    "expect_combo(30.0f, 72.0f, 72.0f, 30.0f, 2, 60.0f);",
    "expect_combo(36.0f, 72.0f, 72.0f, 36.0f, 2, 72.0f);",
    "expect_combo(24.0f, 72.0f, 72.0f, 24.0f, 3, 72.0f);",
):
    if needle not in pacer:
        errors.append("lsfg_pacer_combo_test.cpp lost a 72 Hz combo: " + needle)

# P13: Cmod 13.1.1 Proton-10-arm64ec-0 and pure DLL runtime invariants.
launcher_text = (
    root / "app/src/main/runtime/display/environment/components/GuestProgramLauncherComponent.java"
).read_text()
if "wineHasUnixLibLoader" not in launcher_text or "wineSupportsUnixLibs" not in launcher_text:
    errors.append("GuestProgramLauncherComponent.java does not gate fexUnixLibsActive on wineHasUnixLibLoader")

container_mgr_text = (
    root / "app/src/main/runtime/container/ContainerManager.java"
).read_text()
if 'dllName.equals("icu.dll")' in container_mgr_text:
    errors.append("ContainerManager.java still skips icu.dll in extractCommonDlls")

for rel_asset in (
    "app/src/main/assets/fexcore/fexcore-2507.tzst",
    "app/src/main/assets/wowbox64/wowbox64-0.3.7.tzst",
    "app/src/main/assets/graphics_driver/wrapper-v2.tzst",
    "app/src/main/assets/dxwrapper/dxvk-2.4.1.tzst",
    "app/src/main/assets/dxwrapper/vkd3d-2.14.1-0.tzst",
):
    if not (root / rel_asset).is_file():
        errors.append(f"missing bundled Cmod 13.1.1 runtime archive: {rel_asset}")

tag_wf_text = (root / ".github/workflows/tag-apk-artifacts.yml").read_text()
expected_wcp_sha = "b0a0f302b479bffb6a1a24cdc55cbc41e5e610bdfd94702ca3615b5f59c9f64e"
if "proton-10-arm64ec.wcp" not in tag_wf_text or expected_wcp_sha not in tag_wf_text:
    errors.append("tag-apk-artifacts.yml missing verified proton-10-arm64ec.wcp fetch step")

if errors:
    print("\n".join(errors))
    sys.exit(1)
print("decision docs: ok")
PY

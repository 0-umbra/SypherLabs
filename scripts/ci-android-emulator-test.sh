#!/usr/bin/env bash
set -euo pipefail
exec > >(tee emulator-runner.log) 2>&1

MODEL_PATH="${SMOKE_MODEL_PATH:?SMOKE_MODEL_PATH must be set}"
if [ ! -f "$MODEL_PATH" ]; then
  echo "ERROR: Verified test_lm.litertlm missing at $MODEL_PATH" >&2
  exit 1
fi

dump_diagnostics() {
  echo "=== Emulator diagnostics (meminfo / abi / logcat tail) ===" >&2
  adb shell head -n 5 /proc/meminfo 2>/dev/null || true
  adb shell getprop ro.product.cpu.abilist 2>/dev/null || true
  adb logcat -d -t 250 2>/dev/null || true
}
trap dump_diagnostics ERR

echo "Waiting for Android emulator device..."
adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed | tr -d "\r")" != "1" ]; do sleep 2; done'

echo "Checking emulator ABI & memory profile..."
ABI_LIST=$(adb shell getprop ro.product.cpu.abilist | tr -d '\r')
LOW_RAM=$(adb shell getprop ro.config.low_ram | tr -d '\r')
echo "Emulator ABIs: ${ABI_LIST}; ro.config.low_ram=${LOW_RAM}"
adb shell head -n 3 /proc/meminfo
if ! echo "$ABI_LIST" | grep -Eq '(arm64-v8a|x86_64)'; then
  echo "ERROR: Emulator does not advertise a 64-bit LiteRT-LM ABI (arm64-v8a or x86_64): $ABI_LIST" >&2
  exit 1
fi

echo "Building and installing debug + debugAndroidTest APKs..."
./gradlew installDebug installDebugAndroidTest \
  -Psypher.litertlm.smoke.required=true \
  -Pandroid.testInstrumentationRunnerArguments.sypher_litertlm_smoke_required=true \
  --no-daemon --stacktrace

echo "Staging verified test_lm.litertlm into app internal storage (files/local_models/test_lm.litertlm)..."
adb push "$MODEL_PATH" /data/local/tmp/test_lm.litertlm
adb shell "cat /data/local/tmp/test_lm.litertlm | run-as labs.sypher.app sh -c 'mkdir -p files/local_models && cat > files/local_models/test_lm.litertlm && chmod 0600 files/local_models/test_lm.litertlm'"
adb shell rm -f /data/local/tmp/test_lm.litertlm

STAGED_BYTES=$(adb shell "run-as labs.sypher.app stat -c %s files/local_models/test_lm.litertlm" | tr -d '\r\n ')
STAGED_SHA256=$(adb shell "run-as labs.sypher.app sha256sum files/local_models/test_lm.litertlm" | awk '{print $1}' | tr -d '\r\n ')
echo "Staged emulator fixture: bytes=${STAGED_BYTES} sha256=${STAGED_SHA256}"
if [ "$STAGED_BYTES" != "48696498" ] || [ "$STAGED_SHA256" != "36c6cc10f140e5e3526c0838ebb5ce74142b3c0ce8d1356c7d6d0ff50de6a288" ]; then
  echo "ERROR: Staged emulator model fixture checksum/size mismatch!" >&2
  exit 1
fi

adb logcat -c || true

echo "Running connectedDebugAndroidTest (non-skippable LiteRtLmAndroidSmokeTest)..."
./gradlew connectedDebugAndroidTest \
  -Psypher.litertlm.smoke.required=true \
  -Pandroid.testInstrumentationRunnerArguments.sypher_litertlm_smoke_required=true \
  --no-daemon --stacktrace 2>&1 | tee gradle-emulator.log

python3 - <<'PY'
import glob, xml.etree.ElementTree as ET

xml_files = sorted(glob.glob("app/build/outputs/androidTest-results/connected/**/*.xml", recursive=True))
assert xml_files, "No connectedDebugAndroidTest XML results found!"

total = failures = errors = skipped = 0
cases = []
for path in xml_files:
    root = ET.parse(path).getroot()
    suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
    for suite in suites:
        t = int(suite.attrib.get("tests", 0))
        f = int(suite.attrib.get("failures", 0))
        e = int(suite.attrib.get("errors", 0))
        s = int(suite.attrib.get("skipped", 0))
        total += t
        failures += f
        errors += e
        skipped += s
        for tc in suite.findall("testcase"):
            cases.append(f"{tc.attrib.get('classname')}.{tc.attrib.get('name')}")

summary = (
    f"ANDROID EMULATOR INSTRUMENTATION VERIFIED: files={len(xml_files)} "
    f"tests={total} failures={failures} errors={errors} skipped={skipped}"
)
print(summary)
if total < 3 or failures != 0 or errors != 0 or skipped != 0:
    for path in xml_files:
        print(f"=== XML {path} ===")
        print(open(path, errors="replace").read())
    raise AssertionError(
        f"Android instrumentation check failed: files={len(xml_files)} total={total} "
        f"failures={failures} errors={errors} skipped={skipped}"
    )

print(f"::notice::{summary}")
print("::notice::ANDROID CASES: " + ", ".join(cases))
PY

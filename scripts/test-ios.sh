#!/usr/bin/env bash
# Run from the repository root on an Apple Silicon Mac.
set -euo pipefail
artifacts="${IOS_ARTIFACT_DIR:?IOS_ARTIFACT_DIR is required}"
mkdir -p "$artifacts"
# Multiple runtimes can share a runner. Prefer the SDK selected by DEVELOPER_DIR.
export IOS_TEST_SDK="$(xcrun --sdk iphonesimulator --show-sdk-version)"
device=$(xcrun simctl list devices available -j | python3 -c '
import json,os,sys
devices=json.load(sys.stdin)["devices"]
versions=sorted((k for k in devices if ".iOS-" in k), key=lambda k: tuple(map(int, k.split(".iOS-")[1].split("-"))), reverse=True)
preferred=".iOS-"+os.environ["IOS_TEST_SDK"].replace(".", "-")
versions.sort(key=lambda k: not k.endswith(preferred))
runtime,phone=next((k,x) for k in versions for x in devices[k] if "iPhone" in x["name"])
print(runtime,phone["name"],file=sys.stderr)
print(phone["udid"])')
# Simulator-only Keychain group; never use it for device distribution. Xcode
# links simulator entitlements into the executable's __entitlements section and
# signs ad hoc without them. Restricted entitlements inside an ad hoc signature
# make the simulator refuse to launch the app.
entitlements="$artifacts/ios-ci.entitlements"
python3 - "$entitlements" <<'PY'
import plistlib, sys
from pathlib import Path
Path(sys.argv[1]).write_bytes(plistlib.dumps({'keychain-access-groups': ['CI.com.unitrading.demo']}))
PY
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -sdk iphonesimulator -configuration Debug -destination "id=$device" -derivedDataPath "$artifacts/ios-build" ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGN_STYLE=Manual CODE_SIGN_IDENTITY=- CODE_SIGN_ENTITLEMENTS="$entitlements" build
app="$artifacts/ios-build/Build/Products/Debug-iphonesimulator/UniTrading.app"
if ! otool -l "$app/UniTrading" | grep 'sectname __entitlements'; then
  echo "::error::Simulator entitlements were not linked into the app executable"
  exit 1
fi
codesign --verify --deep --strict "$app"
# Start the simulator once the Kotlin/Native linker has released its memory.
xcrun simctl bootstatus "$device" -b
xcrun simctl install "$device" "$app"
python3 - "$device" "$artifacts" <<'PY'
import json, subprocess, sys, time
from pathlib import Path
def diagnostics():
    # Report OS termination reasons and app stack symbols without publishing a full device log.
    time.sleep(4)
    predicate = ('(process == "SpringBoard" OR process == "runningboardd") AND '
                 'eventMessage CONTAINS[c] "unitrading" AND '
                 '(eventMessage CONTAINS[c] "exited" OR eventMessage CONTAINS[c] "watchdog" OR '
                 'eventMessage CONTAINS[c] "terminate" OR eventMessage CONTAINS[c] "killed")')
    result = subprocess.run(['xcrun','simctl','spawn',sys.argv[1],'log','show','--last','3m',
                             '--style','compact','--predicate',predicate],capture_output=True,text=True,timeout=45)
    for line in result.stdout.splitlines()[-12:]:
        print(line[:650])
    reports = Path.home() / 'Library/Logs/DiagnosticReports'
    for path in sorted(reports.glob('UniTrading*.ips'), reverse=True)[:2]:
        if path.stat().st_mtime < started - 1:
            continue
        try:
            data = json.loads(path.read_text().split('\n',1)[1])
            print(str(data.get('exception'))[:300],str(data.get('termination'))[:900])
            frames=data['threads'][data.get('faultingThread',0)]['frames']
            for frame in frames[:18]:
                print(str(frame.get('symbol',frame.get('imageOffset')))[:220])
        except (ValueError,KeyError,IndexError) as error:
            print(type(error).__name__)

for flag, marker, filename in [('--native-platform-self-test', 'NATIVE_PLATFORM_SELF_TEST PASS', 'ios-platform-test.log'), ('--native-ui-self-test', 'NATIVE_UI_SELF_TEST PASS', 'ios-ui-test.log')]:
    started = time.time()
    print('Launching',flag,flush=True)
    try:
        result = subprocess.run(['xcrun', 'simctl', 'launch', '--console', sys.argv[1], 'com.unitrading.demo', flag], text=True, capture_output=True, timeout=90)
    except subprocess.TimeoutExpired as error:
        print((error.stdout or b'').decode(errors='replace'), (error.stderr or b'').decode(errors='replace'))
        Path(sys.argv[2], filename).write_text(f'{flag} timed out; check DEBUG build configuration.')
        subprocess.run(['xcrun', 'simctl', 'terminate', sys.argv[1], 'com.unitrading.demo'], check=False)
        diagnostics()
        raise SystemExit(str(error))
    log = result.stdout + result.stderr
    Path(sys.argv[2], filename).write_text(log)
    print(log, f'simctl status={result.returncode} after {time.time()-started:.1f}s',flush=True)
    if result.returncode != 0 or marker not in log:
        diagnostics()
        raise SystemExit(f'Native self-test did not pass: {flag}')
PY
grep -q 'NATIVE_PLATFORM_SELF_TEST PASS' "$artifacts/ios-platform-test.log"
grep -q 'NATIVE_UI_SELF_TEST activation input edited' "$artifacts/ios-ui-test.log"
grep -q 'NATIVE_UI_SELF_TEST PASS' "$artifacts/ios-ui-test.log"

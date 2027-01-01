#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mode=${1:-fast}
case "$mode" in
  fast)
    tasks=(:app:testStorageCheckUnitTest --rerun :app:assembleStorageCheck
           :ktlintCheck :detektCheck :architectureCheck)
    xml_dirs=(app/build/test-results/testStorageCheckUnitTest)
    ;;
  full)
    tasks=(:app:testDebugUnitTest --rerun :app:testStorageCheckUnitTest --rerun
           :app:assembleDebug :app:assembleStorageCheck :app:assembleRelease
           :app:connectedStorageCheckAndroidTest --rerun :qualityCheck
           :app:dependencies --configuration releaseRuntimeClasspath)
    xml_dirs=(app/build/test-results/testDebugUnitTest
              app/build/test-results/testStorageCheckUnitTest
              app/build/outputs/androidTest-results/connected/storageCheck)
    ;;
  *) echo "Expected fast or full" >&2; exit 2 ;;
esac

# Run fast offline Python verifiers (architecture analyzer, SQLite v7/Room v8 schemas, ktlint baseline).
for py_test in tools/test_check_architecture.py tools/test_storage_v7.py \
               tools/test_room_v8.py tools/test_ktlint_baseline.py; do
  python3 -B "$py_test"
done

# Clear only stale TEST-*.xml in the target result directories without cleaning build trees.
for dir in "${xml_dirs[@]}"; do
  if [ -d "$dir" ]; then
    find "$dir" -type f -name 'TEST-*.xml' -delete
  fi
done

# Keep network resolution for Gradle dependencies separate from JVM fixtures.
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
printf '127.0.0.1 localhost\n' > "$tmp/hosts"
cat > "$tmp/tests.gradle" <<'GRADLE'
allprojects {
    tasks.withType(Test).configureEach {
        systemProperty 'jdk.net.hosts.file', System.getenv('CI_TEST_HOSTS')
    }
}
GRADLE
export CI_TEST_HOSTS="$tmp/hosts"
start_ns=$(python3 -B -c 'import time; print(time.time_ns())')
# Do not publish raw runner output, test XML or application logs.
if ! "${CI_GRADLE:-./gradlew}" -I "$tmp/tests.gradle" --console=plain "${tasks[@]}" > "$tmp/gradle.log" 2>&1; then
  grep -E '^> Task :[a-zA-Z0-9:]+ FAILED$' "$tmp/gradle.log" >&2 || true
  echo "Android $mode failed. Reproduce locally with the tasks in tools/ci.sh." >&2
  exit 1
fi
grep -E '^> Task :[a-zA-Z0-9:]+( UP-TO-DATE| FROM-CACHE)?$|^BUILD SUCCESSFUL' "$tmp/gradle.log"
python3 -B - "$mode" "$start_ns" "$tmp/gradle.log" <<'PY'
import sys
sys.path.insert(0, "tools")
from i5_verify import (APK, DEMO, check_release_runtime_dependencies,
                       inspect_apk, inventory, release_apk, require, verify_xml)
from pathlib import Path
from tempfile import TemporaryDirectory

full = sys.argv[1] == "full"
start_ns = int(sys.argv[2])
gradle_log = Path(sys.argv[3])

inspect_apk(DEMO, True)
checks = [("test-results/testStorageCheckUnitTest", ("test", "testStorageCheck"))]
if full:
    inspect_apk(APK / "debug/app-debug.apk", False)
    inspect_apk(release_apk(), False)
    check_release_runtime_dependencies(gradle_log.read_text(encoding="utf-8", errors="replace"))
    checks += [
        ("test-results/testDebugUnitTest", ("test",)),
        ("outputs/androidTest-results/connected/storageCheck", ("androidTest",)),
    ]
with TemporaryDirectory() as tmp:
    for folder, sources in checks:
        expected = inventory(*sources)
        require(len(expected) > 0, f"Empty source test inventory for {sources}")
        verify_xml(Path("app/build") / folder, expected, start_ns, Path(tmp) / "cases")
PY

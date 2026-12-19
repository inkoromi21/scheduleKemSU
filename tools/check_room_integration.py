"""One local acceptance run. Only StorageCheck is installed, never the main APK."""
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

from check_room_upgrade import ADB, PACKAGE, emulator, output

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "app/build"
SCHEMA = ROOT / "app/schemas/ru.schedulekemsu.app.room.UniversityRoomDatabase/8.json"
EXPECTED = "10bbe33eaa3d190bd4c045443090fff3eb16e946d0fa618e1c9769fc7dbe0089"
KNOWN = {
    "BrowserSessionTest.forbiddenStopsSubsequentReadsAndDoesNotTriggerRefresh",
    "BrowserSessionTest.challengeRestoreRefreshOwnScheduleAndLogout",
    "BrowserSessionTest.accessDenialInJsonAndNonExpiredUnauthorizedStopTheSession",
    "LoginContractTest.passwordLoginKeepsRequestAndAcceptsJsonTokensAndSecureCookies",
}


def summarize(directory, started, android):
    files = [p for p in directory.rglob("TEST-*.xml") if p.stat().st_mtime_ns >= started]
    if not files:
        return "Нет свежего отчёта XML", False
    cases = [case for path in files for case in ET.parse(path).iter("testcase")]
    failed = []
    skipped = integration = regression = 0
    for case in cases:
        suite = case.get("classname", "").split(".")[-1]
        integration += suite == "RoomIntegrationTest"
        regression += suite == "RoomRegressionTest"
        skipped += case.find("skipped") is not None
        if case.find("error") is not None or case.find("failure") is not None:
            failed.append(suite + "." + case.get("name", "?"))
    total = len(cases)
    info = f"{total - len(failed) - skipped}/{total}, ошибок {len(failed)}, пропусков {skipped}"
    if android:
        info += f", из них интеграционных {integration}, новых {regression}"
        for path in directory.rglob("logcat-ru.schedulekemsu.app.Room*Test-*.txt"):
            if path.stat().st_mtime_ns >= started and ("measureCold" in path.name or "directoryRefreshFromMain" in path.name):
                for line in path.read_text(errors="replace").splitlines():
                    timing = re.search(r"Room(?:Integration|Regression) v[78] [a-zA-Z0-9. =]+$", line)
                    if timing:
                        print("  " + timing[0])
    for name in failed:
        print("  " + ("[6.5] " if not android and name in KNOWN else "[ПРОВЕРИТЬ] ") + name)
    expected_counts = (total == 118 and integration == 16 and regression == 2) if android else total == 169
    if not expected_counts:
        info += ", неожиданное число тестов"
    if failed and not android and set(failed) == KNOWN and len(failed) == len(KNOWN):
        info += ", только известные сбои 6.5"
    return info, expected_counts and not failed and not skipped


def main():
    os.chdir(ROOT)
    os.environ.setdefault("ANDROID_HOME", str(Path.home() / "Library/Android/sdk"))
    results = []

    def step(name, command, report=None, android=False, python_tests=None):
        print(f"\n=== {name} ===", flush=True)
        started = time.time_ns()
        info = ""
        valid = True
        try:
            if android:
                serial = emulator()
                if output(ADB, "-s", serial, "shell", "pm", "list", "packages", PACKAGE):
                    raise RuntimeError("StorageCheck already installed. Use a clean test emulator.")
                os.environ["ANDROID_SERIAL"] = serial
            run = subprocess.run(command, capture_output=bool(python_tests), text=True)
            code = run.returncode
            if python_tests:
                test_log = run.stdout + run.stderr
                print(test_log)
                count = re.search(r"Ran (\d+) tests?", test_log)
                valid = bool(count and int(count[1]) == python_tests and test_log.strip().endswith("OK"))
                info = f"{python_tests}/{python_tests}" if valid and not code else "Проверить вывод"
            elif report:
                info, valid = summarize(report, started, android)
        except (OSError, ET.ParseError, RuntimeError, subprocess.SubprocessError) as exc:
            code, info = 1, str(exc)
        if name == "APK v7 → v8" and code == 0:
            info = "7/7 фаз, отдельные процессы"
        print(f"{name} — код {code}  {info}", flush=True)
        results.append((name, code, info, valid))

    def gradle(*tasks):
        return ["./gradlew", *(":app:" + task for task in tasks), "--continue", "--console=plain"]

    step("Git index", ["git", "diff", "--cached", "--check"])
    step("Git diff", ["git", "diff", "--check", "fdac216", "--", "app", "tools", "docs", "build.gradle.kts"])
    # The reviewed deltas in these three files are limited to storage context and cachedCalendar.
    package = "app/src/main/java/ru/schedulekemsu/app"
    reviewed = {
        "ScheduleRepository.kt": "c86262960a27f088ee873360b66fd697f98a538daa059db66b76f23b5e1462d0",
        "ScheduleRuntime.kt": "d4fc938b330614abc9c844e81734f1269529a91c33a0a88ec6a988f060035a55",
        "ScheduleViewModel.kt": "3e30a7b9721dfdd01ebdae2bfb0de1730ea0cbeb2412f60c971776ed3dcc6ebd",
    }
    unchanged = []
    for name, digest in reviewed.items():
        path = ROOT / package / name
        if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            unchanged.append(name)
    results.append(("Контекст 4.8", int(bool(unchanged)), ", ".join(unchanged), True))
    excluded = [*reviewed, "LocalData.kt", "UniversityScheduleDb.kt", "UniversityStorage.kt", "room"]
    step("ЭИОС fdac216", ["git", "diff", "--exit-code", "--name-only", "fdac216", "--",
                            "app/src/main", "app/src/test", *(f":(exclude){package}/{item}" for item in excluded)])
    step("KSP", gradle("kspDebugKotlin", "kspStorageCheckKotlin", "kspReleaseKotlin") + ["--rerun-tasks"])
    step("APK", gradle("assembleDebug", "assembleStorageCheck", "assembleStorageCheckAndroidTest", "assembleRelease"))
    for variant in ("Debug", "StorageCheck"):
        task = f"test{variant}UnitTest"
        step(variant, gradle(task) + ["--rerun"], BUILD / "test-results" / task)
    step("Android", gradle("connectedStorageCheckAndroidTest") + ["--rerun"],
         BUILD / "outputs/androidTest-results/connected/storageCheck", android=True)
    step("APK v7 → v8", [sys.executable, "-B", "tools/check_room_upgrade.py"])
    step("SQLite v7", [sys.executable, "tools/test_storage_v7.py", "-v"], python_tests=5)
    step("Room v8", [sys.executable, "tools/test_room_v8.py", "-v"], python_tests=4)
    digest = hashlib.sha256(SCHEMA.read_bytes()).hexdigest() if SCHEMA.is_file() else "Нет файла"
    results.append(("8.json", int(digest != EXPECTED), digest, True))
    print("\n=== Итоги 4.9 ===")
    for name, code, info, valid in results:
        print(f"{name:14} код {code}  {info}" + ("" if valid else "  [проверить]"))
    return int(any(code or not valid for _, code, _, valid in results))


if __name__ == "__main__":
    sys.exit(main())

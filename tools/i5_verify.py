"""I.5/I.6: install the isolated demo, verify APKs/XML, or run the Pixel_8 checkpoint."""
import collections
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
           or Path.home() / "Library/Android/sdk")
ADB = SDK / "platform-tools/adb"
APK = ROOT / "app/build/outputs/apk"
DEMO = APK / "storageCheck/app-storageCheck.apk"
PACKAGE = "ru.schedulekemsu.app"
ISOLATED = PACKAGE + ".storagecheck"
MODES = ("ONLINE", "OFFLINE", "ERROR", "SLOW", "PARTIAL")
BUILDS = ("compileDebugSources", "compileStorageCheckSources", "compileReleaseSources",
          "assembleDebug", "assembleStorageCheck", "assembleRelease",
          "assembleStorageCheckAndroidTest")
FORBIDDEN_APP_CLASSES = (
    "Lru/schedulekemsu/app/UniversityScheduleDb;",
    "Lru/schedulekemsu/app/UniversityScheduleDbKt;",
)
FORBIDDEN_APP_CLASS_PREFIXES = (
    "Lru/schedulekemsu/app/UniversityScheduleDb$",
    "Lru/schedulekemsu/app/UniversityScheduleDbKt$",
)
FORBIDDEN_RELEASE_DEPS = ("ktor-client-mock", "room-testing", "ui-test-manifest")


def is_forbidden_app_class(descriptor):
    return (descriptor in FORBIDDEN_APP_CLASSES
            or descriptor.startswith(FORBIDDEN_APP_CLASS_PREFIXES))


def check_release_runtime_dependencies(log_text):
    marker = "releaseRuntimeClasspath - "
    require(marker in log_text, "Missing Release runtime dependency graph")
    dep_section = log_text.split(marker, 1)[1].split("\n> Task ", 1)[0]
    for forbidden_dep in FORBIDDEN_RELEASE_DEPS:
        require(forbidden_dep not in dep_section,
                f"Forbidden dependency in releaseRuntimeClasspath: {forbidden_dep}")


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def clear_test_xml(folder):
    """Remove only stale TEST-*.xml files in a specific result folder without cleaning build."""
    if not folder.is_dir():
        return
    for xml in folder.rglob("TEST-*.xml"):
        if xml.is_file():
            xml.unlink()


def release_apk(folder=None):
    """Return the single Release APK deterministically, rejecting missing or ambiguous outputs."""
    target = folder or (APK / "release")
    apks = sorted(p for p in target.glob("*.apk") if p.is_file())
    require(len(apks) == 1, f"Expected exactly 1 Release APK in {target}, found {len(apks)}: "
                            f"{[p.name for p in apks]}")
    return apks[0]


def dex_class_defs(data):
    """Parse DEX class_defs descriptors strictly from the DEX header and ID tables."""
    require(len(data) >= 112 and data[:4] == b"dex\n", "Invalid DEX header")
    string_ids_size, string_ids_off = struct.unpack_from("<II", data, 56)
    type_ids_size, type_ids_off = struct.unpack_from("<II", data, 64)
    class_defs_size, class_defs_off = struct.unpack_from("<II", data, 96)

    def read_string(idx):
        require(idx < string_ids_size, f"DEX string_idx out of bounds: {idx}")
        (str_off,) = struct.unpack_from("<I", data, string_ids_off + idx * 4)
        pos = str_off
        # Skip ULEB128 UTF-16 code-unit length prefix.
        while pos < len(data) and (data[pos] & 0x80):
            pos += 1
        pos += 1
        end = data.index(b"\x00", pos)
        return data[pos:end].decode("utf-8", errors="replace")

    descriptors = set()
    for i in range(class_defs_size):
        (class_idx,) = struct.unpack_from("<I", data, class_defs_off + i * 32)
        require(class_idx < type_ids_size, f"DEX class_idx out of bounds: {class_idx}")
        (desc_idx,) = struct.unpack_from("<I", data, type_ids_off + class_idx * 4)
        descriptors.add(read_string(desc_idx))
    return descriptors


def pixel(log):
    def devices():
        result = subprocess.check_output([ADB, "devices"], text=True)
        return [line.split()[0] for line in result.splitlines()[1:] if line.strip()]

    if not devices():
        subprocess.Popen([SDK / "emulator/emulator", "-avd", "Pixel_8"],
                         stdout=log, stderr=log, start_new_session=True)
    for _ in range(120):
        serials = devices()
        require(len(serials) <= 1, "Leave only Pixel_8 connected for instrumentation")
        if serials:
            serial = serials[0]
            require(serial.startswith("emulator-"), "Expected an emulator")
            adb = [ADB, "-s", serial]
            boot = subprocess.run(adb + ["shell", "getprop", "sys.boot_completed"],
                                  capture_output=True, text=True)
            if boot.stdout.strip() == "1":
                name = subprocess.check_output(adb + ["emu", "avd", "name"], text=True)
                require(name.splitlines()[0].strip() == "Pixel_8", "Expected Pixel_8")
                return adb
        time.sleep(1)
    raise RuntimeError("Pixel_8 did not finish booting")


def inventory(*sets):
    expected = set()
    for source in sets:
        for path in (ROOT / "app/src" / source).rglob("*.kt"):
            text = path.read_text()
            names = re.findall(r"@Test\s+fun (\w+)\(", text)
            require(len(names) == len(re.findall(r"@Test\b", text)), str(path))
            if names:
                package = re.search(r"^package (\S+)", text, re.M)[1]
                expected.update(f"{package}.{path.stem}.{name}" for name in names)
    return expected


def verify_xml(folder, expected, start, out):
    files = list(folder.rglob("TEST-*.xml"))
    require(files and all(f.stat().st_mtime_ns >= start for f in files),
            f"Missing or stale XML: {folder}")
    suites = [ET.parse(f).getroot() for f in files]
    counts = [sum(int(s.attrib[k]) for s in suites)
              for k in ("tests", "failures", "errors", "skipped")]
    cases = [c for suite in suites for c in suite.iter("testcase")]
    names = [c.attrib["classname"] + "." + c.attrib["name"] for c in cases]
    classes = collections.Counter(c.attrib["classname"] for c in cases)
    out.write_text("\n".join(sorted(names)) + "\n")
    print(folder.name, "tests/failures/errors/skipped", counts, flush=True)
    for name, count in sorted(classes.items()):
        print(name, count)
    require(set(names) == expected and len(names) == len(expected),
            f"Missing {expected - set(names)}, unexpected {set(names) - expected} or duplicates")
    require(counts == [len(expected), 0, 0, 0] and not any(
        c.find(tag) is not None for c in cases for tag in ("failure", "error", "skipped")
    ), "Check test failures or skips")


def inspect_apk(path, demo):
    aapt = sorted(SDK.glob("build-tools/*/aapt"))[-1]
    manifest = subprocess.check_output([aapt, "dump", "badging", path], text=True)
    target = ISOLATED if demo else PACKAGE
    require(f"package: name='{target}'" in manifest, "Unexpected application ID")
    require(("android.permission.INTERNET" in manifest) != demo, "Unexpected INTERNET permission")
    with zipfile.ZipFile(path) as apk:
        markers = (b"DemoApplication;", b"DemoTransport;", b"DemoScenarioReceiver;",
                   b"io/ktor/client/engine/mock/MockEngine;", b"demo.invalid")
        found = set()
        forbidden_defs = set()
        dex_count = 0
        for name in apk.namelist():
            if name.endswith(".dex"):
                dex_count += 1
                data = apk.read(name)
                found.update(key for key in markers if key in data)
                forbidden_defs.update(
                    desc for desc in dex_class_defs(data)
                    if is_forbidden_app_class(desc)
                )
        require(dex_count > 0, f"No DEX files found in {path}")
        require(found == (set(markers) if demo else set()), f"Unexpected DEX markers: {found}")
        require(not forbidden_defs,
                f"Forbidden class_defs in {path.name}: {sorted(forbidden_defs)}")
    print(path.name, "package, permission, DEX markers and class_defs checks OK")


def run(action, folder):
    with (folder / "device.log").open("w") as log:
        adb = pixel(log)
        if action in MODES:
            subprocess.run(adb + ["shell", "am", "broadcast", "-n",
                           ISOLATED + "/" + PACKAGE + ".DemoScenarioReceiver",
                           "--es", "mode", action], check=True)
            return
        args = ["./gradlew", "--offline", "--console=plain"]
        result_targets = (
            ("test-results/testDebugUnitTest", ("test",)),
            ("test-results/testStorageCheckUnitTest", ("test", "testStorageCheck")),
            ("outputs/androidTest-results/connected/storageCheck", ("androidTest",)),
        )
        if action == "demo":
            args += [":app:assembleStorageCheck"]
        else:
            for root, _ in result_targets:
                clear_test_xml(ROOT / "app/build" / root)
            args += ["--continue"] + [":app:" + task for task in BUILDS]
            args += ["qualityCheck", ":app:dependencies", "--configuration", "releaseRuntimeClasspath"]
            for task in ("testDebugUnitTest", "testStorageCheckUnitTest",
                         "connectedStorageCheckAndroidTest"):
                args += [":app:" + task, "--rerun"]
        start = time.time_ns()
        with (folder / "gradle.log").open("w") as gradle:
            result = subprocess.run(args, cwd=ROOT, stdout=gradle, stderr=subprocess.STDOUT,
                                    env=dict(os.environ, ANDROID_SERIAL=adb[-1]))
        print("Gradle exit", result.returncode, flush=True)
        if action == "regression":
            errors = []
            for root, sets in result_targets:
                try:
                    expected = inventory(*sets)
                    require(len(expected) > 0, f"Empty source test inventory for {sets}")
                    verify_xml(ROOT / "app/build" / root, expected, start, folder / (sets[-1] + ".txt"))
                except Exception as error:
                    print(root, error)
                    errors.append(root)
            print("XML exit", int(bool(errors)))
            require(not errors, str(errors))
        require(result.returncode == 0, "Inspect gradle.log")
        inspect_apk(DEMO, True)
        if action == "demo":
            subprocess.run(adb + ["install", "-r", DEMO], check=True)
            component = ISOLATED + "/" + PACKAGE + ".MainActivity"
            launch = subprocess.check_output(adb + ["shell", "am", "start", "-S", "-W", "-n",
                                                    component], text=True)
            print(launch)
            require("Status: ok" in launch, "Launch failed")
        else:
            check_release_runtime_dependencies(
                (folder / "gradle.log").read_text(encoding="utf-8", errors="replace")
            )
            inspect_apk(release_apk(), False)
            inspect_apk(APK / "debug/app-debug.apk", False)


if __name__ == "__main__":
    mode = sys.argv[1]
    require(mode in ("demo", "regression", *MODES), "Expected demo, regression or a scenario")
    directory = Path(tempfile.mkdtemp(prefix="Kemsu-I55-", dir=Path.home()))
    print(directory, flush=True)
    with (directory / "summary.log").open("w") as summary:
        try:
            from contextlib import redirect_stdout
            with redirect_stdout(summary):
                run(mode, directory)
        except Exception as exc:
            print("Script exit 1", exc, file=summary)
            raise
        print("Script exit 0", file=summary)
    print(summary.name)

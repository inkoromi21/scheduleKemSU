"""Reproduce the installed v7 -> v8 update on one empty StorageCheck sandbox."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "ru.schedulekemsu.app.storagecheck"
TEST = PACKAGE + ".test"
CHECKPOINT = "7c9ed78abec51fcc7695fe1572cea963ee576f9e"
SDK = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk"))
ADB = SDK / "platform-tools/adb"
APK = "app/build/outputs/apk/storageCheck/app-storageCheck.apk"
RUNNER = "app/build/outputs/apk/androidTest/storageCheck/app-storageCheck-androidTest.apk"


def output(*args):
    return subprocess.check_output(args, text=True, timeout=120).strip()


def emulator():
    devices = [line.split()[0] for line in output(ADB, "devices").splitlines()[1:] if line.strip()]
    if len(devices) != 1 or not devices[0].startswith("emulator-"):
        raise RuntimeError("Connect exactly one test emulator")
    serial = devices[0]
    if output(ADB, "-s", serial, "shell", "getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("Expected an emulator")
    return serial


def prepare(work):
    old, new = work / "old", work / "next"
    bundle = ROOT / "storage-4.7.bundle"
    subprocess.run(["git", "init", "-q", old], check=True)
    objects = Path(output("git", "-C", ROOT, "rev-parse", "--path-format=absolute", "--git-path", "objects"))
    (old / ".git/objects/info/alternates").write_text(str(objects) + "\n")
    if bundle.is_file():
        subprocess.run(["git", "-C", ROOT, "bundle", "verify", bundle], check=True)
        subprocess.run(["git", "-C", old, "fetch", "--no-tags", bundle, "refs/heads/storage-4.7"], check=True)
        if output("git", "-C", old, "rev-parse", "FETCH_HEAD") != CHECKPOINT:
            raise RuntimeError("Unexpected checkpoint")
    subprocess.run(["git", "-C", old, "checkout", "-q", "--detach", CHECKPOINT], check=True)
    print("Checkpoint", output("git", "-C", old, "rev-parse", "HEAD"), flush=True)
    shutil.copy(ROOT / "tools/RoomUpgradeProbe.kt", old / "app/src/androidTest/java/ru/schedulekemsu/app")
    # Same temporary debug signer, independent of the installed user's Debug certificate.
    (new / "app/src").mkdir(parents=True)
    for name in ("gradlew", "settings.gradle.kts", "build.gradle.kts", "gradle.properties", "app/build.gradle.kts"):
        shutil.copy(ROOT / name, new / name)
    for name in ("gradle", "app/src/main"):
        shutil.copytree(ROOT / name, new / name, ignore=shutil.ignore_patterns(".DS_Store"))
    (work / "android").mkdir()
    env = dict(os.environ, ANDROID_HOME=str(SDK), ANDROID_USER_HOME=str(work / "android"))
    for source in (old, new):
        tasks = [":app:assembleStorageCheck"]
        if source == old:
            tasks.append(":app:assembleStorageCheckAndroidTest")
        subprocess.run(["./gradlew", *tasks, "--console=plain"], cwd=source, env=env, check=True)


def exercise(work):
    serial = emulator()
    aapt = sorted((SDK / "build-tools").glob("*/aapt"))[-1]

    def adb(*args):
        return output(ADB, "-s", serial, *args)

    def launch(phase, before=None):
        adb("shell", "am", "force-stop", PACKAGE)
        flags = [] if before is None else ["-e", "before", str(before)]
        response = adb("shell", "am", "instrument", "-w", "-r", *flags, "-e", "class",
                       "ru.schedulekemsu.app.RoomUpgradeProbe#" + phase,
                       TEST + "/androidx.test.runner.AndroidJUnitRunner")
        if "OK (1 test)" not in response or "INSTRUMENTATION_CODE: -1" not in response:
            raise RuntimeError(f"{phase} failed\n{response[-2800:]}")
        metrics = re.search(r"readyMs=\d+ pssBeforeKiB=\d+ pssAfterKiB=\d+", response)
        print(phase, before or "", "OK", metrics[0] if metrics else "", flush=True)

    old, new = work / "old", work / "next"
    for path, expected in ((old / APK, PACKAGE), (old / RUNNER, TEST), (new / APK, PACKAGE)):
        if not output(aapt, "dump", "badging", path).startswith(f"package: name='{expected}' "):
            raise RuntimeError("Unexpected APK package")
    if adb("shell", "pm", "list", "packages", PACKAGE):
        raise RuntimeError("StorageCheck already installed. Use a clean test emulator.")
    for version, initial in ((8, new), (7, old)):
        if adb("shell", "pm", "list", "packages", PACKAGE):
            raise RuntimeError("StorageCheck already installed. Use a clean test emulator.")
        installed = []
        try:
            for path, name in ((initial / APK, PACKAGE), (old / RUNNER, TEST)):
                if "Success" not in adb("install", path):
                    raise RuntimeError("Isolated installation failed")
                installed.append(name)
            start = adb("shell", "am", "start", "-W", "-n", PACKAGE + "/ru.schedulekemsu.app.MainActivity")
            if "Status: ok" not in start:
                raise RuntimeError("Cold launch failed")
            print(f"Clean v{version}", *[line for line in start.splitlines() if line.startswith("TotalTime")], flush=True)
            if version == 8:
                launch("cleanVersionEight")
                continue
            launch("seedVersionSeven")
            launch("launchOffline", 7)
            adb("shell", "am", "force-stop", PACKAGE)
            if "Success" not in adb("install", "-r", new / APK):
                raise RuntimeError("Replacement failed")
            print("StorageCheck v7 -> v8 installed in place", flush=True)
            launch("launchOffline", 7)
            launch("verifyVersionEight")
            launch("launchOffline", 8)
            launch("verifyVersionEight")
        finally:
            # Only the disposable packages created above. Never uninstall a pre-existing package.
            for name in reversed(installed):
                if "Success" not in adb("uninstall", name):
                    raise RuntimeError("StorageCheck teardown failed")
    print("APK update: 7/7 instrumentation phases", flush=True)


if __name__ == "__main__":
    emulator()
    with tempfile.TemporaryDirectory(prefix="kemsu-upgrade-") as directory:
        prepare(Path(directory))
        exercise(Path(directory))

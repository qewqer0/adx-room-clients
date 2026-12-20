"""Finish a completed Unity export with already cached Gradle dependencies."""
import argparse
import os
from pathlib import Path
import shutil
import tempfile
import sys
sys.path.insert(0, str(Path(__file__).resolve().parent))
from build import run, verify


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--work", required=True, type=Path, help="Directory originally passed to build.py maj")
    cli.add_argument("--unity", required=True, type=Path)
    args = cli.parse_args()
    work = args.work.resolve()
    sdk = args.unity.resolve().parent / "Data/PlaybackEngines/AndroidPlayer"
    launcher = next((sdk / "Tools/gradle/lib").glob("gradle-launcher-*.jar"))
    source = work / "MajdataPlay/Library/Bee/Android/Prj/IL2CPP/Gradle"
    lib = source / "unityLibrary/src/main/jniLibs/arm64-v8a/libil2cpp.so"
    if not lib.is_file() or 'applicationId "net.majdata.majdataplay.lan"' not in (source / "launcher/build.gradle").read_text("utf-8"):
        raise ValueError("No complete Maj LAN ARM64 Gradle export")
    apk = work / "MajdataPlay-LAN-offline.apk"
    if apk.exists():
        raise FileExistsError("Use a fresh export or move the prior offline output aside first")
    os.environ.setdefault("GRADLE_USER_HOME", str(work / "GRADLE_USER_HOME"))
    for variable in ("TEMP", "TMP", "TMPDIR"):
        os.environ[variable] = str(work / "tmp")
    os.environ["JAVA_TOOL_OPTIONS"] = os.environ.get("JAVA_TOOL_OPTIONS", "") + f' "-Djava.io.tmpdir={work.as_posix()}/tmp"'
    scratch = Path(tempfile.mkdtemp(prefix="gradle-offline-", dir=work))
    shutil.copytree(source, scratch, dirs_exist_ok=True, ignore=shutil.ignore_patterns(".gradle", "build"))
    run(sdk / "OpenJDK/bin/java.exe", "-cp", launcher, "org.gradle.launcher.GradleMain",
        "--offline", "--no-daemon", "--console=plain", ":launcher:assembleRelease", cwd=scratch)
    result = scratch / "launcher/build/outputs/apk/release/launcher-release.apk"
    tools = next((sdk / "SDK/build-tools").glob("*/lib/apksigner.jar")).parents[1]
    verify(result, tools, sdk / "OpenJDK", "net.majdata.majdataplay.lan")
    shutil.copyfile(result, apk)
    print("Output", apk)


if __name__ == "__main__":
    main()

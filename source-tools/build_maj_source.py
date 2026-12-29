"""Verify or reconstruct a MajdataPlay Online source release without Git. Python 3.11+."""
import argparse
from hashlib import file_digest, sha256
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys

HERE = Path(__file__).resolve().parent
UNITY = "6000.3.17f1"
VARIANTS = ("lan.29", "lan.30", "r31", "r34", "r35", "r36", "r37", "r38")


def safe(root, rel):
    name = PurePosixPath(rel)
    if (not rel or name.is_absolute() or name.as_posix() != rel or ".." in name.parts
            or "\\" in rel or ":" in rel or "\x00" in rel):
        raise ValueError("Invalid release path")
    path = root / rel
    if path.resolve() != path or not path.is_relative_to(root):
        raise ValueError(f"Unexpected link in {name}")
    return path


def digest(path):
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def plan(root, version):
    index = json.loads((root / "versions.json").read_text("utf-8"))
    row = index["versions"][version]
    records = dict(index["defaultFiles"])
    for name in row["omit"]:
        del records[name]
    records.update(row["changes"])
    for name, expected in sorted(records.items()):
        source = "Versions/" + version if name in row["changes"] else "MajdataPlay"
        if not re.fullmatch(r"[a-f0-9]{64}", expected):
            raise ValueError(f"Invalid digest for {name}")
        yield name, safe(root, source + "/" + name), expected


def prepare(root, version, out=None):
    if out is not None:
        if out == root or out.is_relative_to(root):
            raise ValueError("Choose an unused output folder outside the release")
        out.mkdir(parents=True, exist_ok=False)
    count = 0
    for name, source, expected in plan(root, version):
        if out is not None:
            data = source.read_bytes()
            if sha256(data).hexdigest() != expected:
                raise ValueError(f"Source verification failed: {name}")
            dest = safe(out, name)
            dest.parent.mkdir(parents=True, exist_ok=True)
            with dest.open("xb") as target:
                target.write(data)
        elif digest(source) != expected:
            raise ValueError(f"Source verification failed: {name}")
        count += 1
    print("Verified", version, count, "Unity project files", flush=True)


def build(root, version, project, unity):
    if not unity.is_file() or unity.name.lower() != "unity.exe":
        raise ValueError("Use Unity.exe from Unity " + UNITY)
    if UNITY not in subprocess.check_output([unity, "-version"], text=True, timeout=90):
        raise ValueError("Use Unity " + UNITY)
    android = unity.parent / "Data/PlaybackEngines/AndroidPlayer"
    if not all((android / name).exists() for name in ("SDK", "NDK", "OpenJDK/bin/java.exe")):
        raise ValueError("Install Android Build Support, SDK, NDK and OpenJDK")
    spec = json.loads((root / "versions.json").read_text("utf-8"))["versions"][version]
    target = project.parent / ("MajdataPlay-Online-2.1.3-" + version + "-local.apk")
    if target.exists():
        raise FileExistsError(target)
    work = project.parent / (project.name + "-build")
    work.mkdir(exist_ok=False)
    tmp = work / "Temp"
    tmp.mkdir()
    env = dict(os.environ, TEMP=str(tmp), TMP=str(tmp), TMPDIR=str(tmp))
    for key in ("UPM_CACHE_ROOT", "DOTNET_CLI_HOME", "GRADLE_USER_HOME"):
        env.setdefault(key, str(work / key))
    log = work / "unity.log"
    subprocess.run([unity, "-batchmode", "-nographics", "-quit", "-projectPath", project,
                    "-giCustomCacheLocation", work / "GI", "-upmLogFile", work / "upm.log",
                    "-buildTarget", "Android", "-executeMethod", "MajdataPlay.Editor.CustomBuild.BuildRelease",
                    "-customBuildName", "MajdataPlay", "-customBuildPath", target, "-buildVersion",
                    "2.1.3-" + version, "-androidVersionCode", str(spec["versionCode"]), "-logFile", log],
                   check=True, env=env)
    if not target.is_file() or "Build succeeded!" not in log.read_text("utf8", errors="replace"):
        raise RuntimeError(f"Build not verified. Inspect {log}")
    tool = next((android / "SDK/build-tools").glob("*/lib/apksigner.jar"))
    subprocess.run([android / "OpenJDK/bin/java.exe", "-jar", tool, "verify", "--verbose", target], check=True)
    actual = subprocess.check_output([tool.parents[1] / "aapt.exe", "dump", "badging", target.name],
                                     cwd=target.parent, encoding="utf8", errors="replace")
    if not all(k in actual for k in ["name='net.majdata.majdataplay.lan'", "versionName='2.1.3-" + version + "'",
                                     "versionCode='" + str(spec["versionCode"]) + "'", "native-code: 'arm64-v8a'"]):
        raise ValueError("APK version, package or ABI mismatch")
    print("Verified", target, digest(target))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", choices=VARIANTS, default="r38")
    parser.add_argument("--root", type=Path, default=HERE, help="Unzipped release root containing versions.json")
    parser.add_argument("--out", type=Path, help="Create a new, editable project. Omit to only verify sources")
    parser.add_argument("--unity", type=Path, help="Optional Unity.exe to build an arm64 APK after preparing")
    parser.add_argument("--bundled-upm", action="store_true", help="Use the five bundled Unity Git packages")
    args = parser.parse_args()
    root = args.root.resolve()
    project = args.out.resolve() if args.out else None
    if not (root / "versions.json").is_file():
        parser.error("Unpack the MajdataPlay source asset from GitHub Releases first, then point --root at it")
    if not project and (args.unity or args.bundled_upm):
        parser.error("--out is required for building or installing dependencies")
    prepare(root, args.version, project)
    if args.bundled_upm:
        sys.path.insert(0, str(root / "BuildTools"))
        import majupm
        majupm.apply(project, root / "Unity-Git")
    if args.unity:
        build(root, args.version, project, args.unity.resolve())


if __name__ == "__main__":
    main()

"""Build one Android client in a new, private workspace. Python 3.11.4+."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
from urllib.parse import urlsplit
from zipfile import ZipFile

ASSETS = Path(__file__).resolve().parents[1] / "assets"
REV = "f854bc47c71bac056c53cbed23f1f7785badac0e"
UNITY = "6000.3.17f1"
APK_HASH = "314447d1196fc661b295bca428259239241782776db6e44668c3e6d3f036a6e9"
DEFAULT = "https://rooms.example.org"
EDGE = "https://edge.example.org"
MIRROR = "https://mirror.example.org"
MAJ_VERSION = "2.1.3-r35"
MAJ_VERSION_CODE = "48"


def run(*args, cwd=None):
    subprocess.run(list(map(str, args)), cwd=cwd, check=True)


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args], encoding="utf-8").strip()


def replace(file, old, new):
    text = file.read_text("utf-8")
    if old not in text:
        raise ValueError(f"Missing expected setting {old} in {file}")
    file.write_text(text.replace(old, new), encoding="utf-8", newline="\n")


def digest(file):
    with file.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def export(repo, revision, dest, *paths):
    # Export only tracked blobs at pinned commits, ignoring all local edits and extra files.
    if not (repo / ".git").exists():
        raise ValueError(f"Missing Git checkout {repo}. Initialize recursive submodules first.")
    if git(repo, "rev-parse", "--verify", revision + "^{commit}") != revision:
        raise ValueError(f"Missing commit {revision} in {repo}")
    print("Exporting", repo.name, revision, flush=True)
    dest.mkdir(parents=True, exist_ok=True)
    with subprocess.Popen(["git", "-C", str(repo), "-c", "core.autocrlf=false", "-c", "core.eol=lf", "archive", "--format=tar", revision, *paths],
                          stdout=subprocess.PIPE) as proc:
        with tarfile.open(fileobj=proc.stdout, mode="r|") as archive:
            archive.extractall(dest, filter="data")
        if proc.wait():
            raise RuntimeError(f"git archive failed for {repo}")
    for line in git(repo, "ls-tree", "-r", revision, "--", *paths).splitlines():
        if line.startswith("160000 commit "):
            entry, sub = line.split("\t", 1)
            export(repo / sub, entry.split()[-1], dest / sub)


def local_packages(project, previous):
    """Reuse Git and version-matched registry dependencies from a trusted imported project."""
    manifest = project / "Packages/manifest.json"
    data = json.loads(manifest.read_text("utf-8"))
    lock = json.loads((project / "Packages/packages-lock.json").read_text("utf-8"))["dependencies"]
    for name, spec in lock.items():
        if spec["source"] not in ("git", "registry"):
            continue
        paths = list((previous / "Library/PackageCache").glob(name + "@*"))
        if name == "com.gilzoide.sqlite-net" and not paths:
            paths = [previous / "ThirdParty/SQLiteNet"]
        if len(paths) != 1:
            raise ValueError(f"Need one cached copy of {name} in {previous}")
        info = json.loads((paths[0] / "package.json").read_text("utf-8-sig"))
        if (info["name"] != name or (name == "com.gilzoide.sqlite-net" and info["version"] != "1.3.2")
                or (spec["source"] == "registry" and info["version"] != spec["version"])):
            raise ValueError(f"Unexpected local package {name}")
        shutil.copytree(paths[0], project / "ThirdParty" / name, ignore=shutil.ignore_patterns(".git"))
        data["dependencies"][name] = "file:../ThirdParty/" + name
    manifest.write_text(json.dumps(data, indent=2), encoding="utf-8")


def prepare_maj(args):
    project = args.work / "MajdataPlay"
    os.environ["GIT_LFS_SKIP_SMUDGE"] = "1"  # Large XML documentation is not an Android build input.
    if args.portable_cache:
        sys.path.insert(0, str(ASSETS.parents[2] / "launcher"))
        import majfiles, majupm
        majfiles.export_verified(args.source, project)
    else:
        export(args.source, REV, project, "Assets", "Packages", "ProjectSettings", "ThirdParty", "Tools", "LICENSE", ".gitattributes")
    source = ASSETS / "maj"
    # git archive may honor a user's Windows eol attributes even outside a checkout.
    for relative in re.findall(r"^\+\+\+ b/(.+)$", (source / "integration.patch").read_text("utf-8"), re.M):
        target = (project / relative).resolve()
        if not target.is_relative_to(project):
            raise ValueError("Unexpected patch path")
        target.write_bytes(target.read_bytes().replace(b"\r\n", b"\n"))
    # A parent Git repository would otherwise make git apply silently skip files.
    os.environ["GIT_CEILING_DIRECTORIES"] = str(project.parent)
    for flag in (["--check"], []):
        run("git", "apply", "--whitespace=nowarn", *flag, source / "integration.patch", cwd=project)
    if "LanRoomPanel" not in (project / "Assets/Scripts/Scenes/List/ListManager.cs").read_text("utf-8"):
        raise ValueError("The scene integration patch was not applied")
    shutil.copytree(source / "overlay", project, dirs_exist_ok=True)
    configure_maj(project, args.server, args.edge, args.mirror)
    if args.packages_from:
        local_packages(project, args.packages_from)
    if args.portable_cache:
        majupm.apply(project, args.portable_cache / "maj-upm")
    print("Prepared", project, flush=True)
    return project


def configure_maj(project, server, edge, mirror):
    """Match both the standalone Unity project and the Android build command."""
    lan = project / "Assets/Scripts/Misc/Net/Lan"
    panel = lan / "LanRoomPanel.Adx.cs"
    client = lan / "LanLibraryClient.cs"
    # Replace placeholders in one pass even if the requested host equals another placeholder.
    for path, mapping in [(panel, {DEFAULT: server, EDGE: edge}), (client, {EDGE: edge, MIRROR: mirror})]:
        text = path.read_text("utf-8")
        if any(text.count(origin) != 1 for origin in mapping):
            raise ValueError(f"Unexpected origin templates in {path.name}")
        text = re.sub("|".join(map(re.escape, mapping)), lambda match: mapping[match[0]], text)
        path.write_text(text, encoding="utf-8", newline="\n")
    settings = project / "ProjectSettings/ProjectSettings.asset"
    replace(settings, "AndroidTargetArchitectures: 3", "AndroidTargetArchitectures: 2")
    replace(settings, "AndroidBuildApkPerCpuArchitecture: 1", "AndroidBuildApkPerCpuArchitecture: 0")
    replace(settings, "Android: net.majdata.majdataplay\n", "Android: net.majdata.majdataplay.lan\n")
    replace(settings, "productName: MajdataPlay\n", "productName: MajdataPlay 联机版\n")
    replace(project / "Assets/Plugins/Android/MajdataShortcuts.androidlib/src/main/res/xml/shortcuts.xml",
            'android:targetPackage="net.majdata.majdataplay"', 'android:targetPackage="net.majdata.majdataplay.lan"')
    raw = settings.read_text("utf-8")
    for name, value in [("bundleVersion", MAJ_VERSION), ("AndroidBundleVersionCode", MAJ_VERSION_CODE)]:
        raw, count = re.subn(rf"(?m)^  {name}: .+$", f"  {name}: {value}", raw)
        if count != 1:
            raise ValueError(f"Missing or ambiguous Android setting: {name}")
    settings.write_text(raw, encoding="utf-8", newline="\n")


def build_maj(args):
    if args.resume:
        project = args.work / "MajdataPlay"
        if not (project / "Assets/Scripts/Misc/Net/Lan/LanRoomSession.cs").is_file():
            raise ValueError("Resume only a project prepared by this script.")
    else:
        project = prepare_maj(args)
    if args.prepare_only:
        return
    version = (project / "ProjectSettings/ProjectVersion.txt").read_text().splitlines()[0].split()[-1]
    if version != UNITY or not args.unity:
        raise ValueError(f"Specify --unity pointing to Unity {UNITY} Unity.exe")
    android = args.unity.parent / "Data/PlaybackEngines/AndroidPlayer"
    if not (android / "NDK").is_dir() or not (android / "SDK").is_dir():
        raise ValueError("Install Unity Android Build Support with SDK, NDK and OpenJDK.")
    probe = subprocess.check_output([args.unity, "-version"], text=True, timeout=60)
    if UNITY not in probe:
        raise ValueError(f"Required editor {UNITY}, got {probe.strip()}")
    apk = args.work / "MajdataPlay-LAN.apk"
    if apk.exists():
        raise FileExistsError(apk)
    log = args.work / "unity.log"
    print("Building Android, see", log, flush=True)
    run(args.unity, "-batchmode", "-nographics", "-quit", "-projectPath", project,
        "-giCustomCacheLocation", args.work / "GI", "-upmLogFile", args.work / "upm.log",
        "-buildTarget", "Android", "-executeMethod", "MajdataPlay.Editor.CustomBuild.BuildRelease",
        "-customBuildPath", apk, "-customBuildName", "MajdataPlay", "-buildVersion", MAJ_VERSION,
        "-androidVersionCode", MAJ_VERSION_CODE, "-logFile", log)
    if "Build succeeded!" not in log.read_text("utf-8", errors="replace"):
        raise RuntimeError(f"Unity did not report success. Inspect {log}")
    tools = next((android / "SDK/build-tools").glob("*/lib/apksigner.jar")).parents[1]
    verify(apk, tools, android / "OpenJDK", "net.majdata.majdataplay.lan")


def verify(apk, tools, jdk, package):
    run(jdk / "bin/java.exe", "-jar", tools / "lib/apksigner.jar", "verify", "--verbose", apk)
    info = subprocess.check_output([tools / "aapt.exe", "dump", "badging", apk.name], cwd=apk.parent, encoding="utf-8", errors="replace")
    if f"package: name='{package}'" not in info:
        raise ValueError("Wrong application ID")
    if package == "net.majdata.majdataplay.lan" and (
        f"versionCode='{MAJ_VERSION_CODE}'" not in info or f"versionName='{MAJ_VERSION}'" not in info
        or "native-code: 'arm64-v8a'" not in info
    ):
        raise ValueError("Unexpected MajdataPlay version or ABI")
    with ZipFile(apk) as z:
        for name in ["classes.dex", "lib/arm64-v8a/libil2cpp.so"]:
            z.getinfo(name)
        if package == "io.chartroom.adxpatch":
            recipe = (ASSETS / "adx/repack.py").read_text("utf-8")
            for field in ("versionName", "versionCode"):
                value = next(line for line in recipe.splitlines() if '("manifest", "' + field + '"):' in line)
                expected = value.rsplit(", ", 1)[-1].split(")")[0].strip('"')
                if f"{field}='{expected}'" not in info:
                    raise ValueError(f"Unexpected ADX {field}")
            z.getinfo("org/conscrypt/conscrypt.properties")
            for abi in ["arm64-v8a", "armeabi-v7a"]:
                for native in ["libspake2.so", "libconscrypt_jni.so"]:
                    z.getinfo(f"lib/{abi}/{native}")
            for name in ["classes2.dex", "assets/adx-room-ui.der", "lib/arm64-v8a/libadxselection.so",
                         "lib/armeabi-v7a/libadxselection.so"]:
                z.getinfo(name)
    print("Verified", apk, package, "SHA256", digest(apk), flush=True)


def adx_dependencies(args, source, jar):
    """Resolve the same dependency set for CLI and desktop. Check every file before use."""
    from urllib.request import urlopen
    deps = json.loads((source / "dependencies.json").read_text("utf-8"))
    jars = [jar]
    for dep in deps:
        filename = dep["url"].rsplit("/", 1)[1]
        if not re.fullmatch(r"[A-Za-z0-9._+-]+\.(aar|jar)", filename):
            raise ValueError("Invalid dependency filename")
        item = (args.dependencies or args.work) / filename
        if not args.dependencies:
            with urlopen(dep["url"], timeout=120) as response, item.open("xb") as out:
                if urlsplit(response.geturl()).scheme != "https":
                    raise ValueError("Insecure dependency redirect")
                shutil.copyfileobj(response, out)
        if not item.is_file() or digest(item) != dep["sha256"]:
            raise ValueError(f"Missing or invalid pinned dependency: {filename}")
        if item.suffix == ".jar":
            jars.append(item)
            continue
        with ZipFile(item) as aar:
            target = args.work / (item.stem + ".jar")
            target.write_bytes(aar.read("classes.jar"))
            jars.append(target)
            if "library" in dep:
                for abi in ["arm64-v8a", "armeabi-v7a"]:
                    lib = dep["library"]
                    if lib not in {"libspake2.so", "libconscrypt_jni.so"}:
                        raise ValueError("Unexpected native library")
                    (args.work / "native" / abi / lib).write_bytes(aar.read(f"jni/{abi}/{lib}"))
            if dep.get("library") == "libconscrypt_jni.so":
                with ZipFile(target) as z:
                    (args.work / "conscrypt.properties").write_bytes(z.read("org/conscrypt/conscrypt.properties"))
    return jars


def configure_adx(args, source):
    folder = source / "src/io/chartroom/adxpatch"
    profiles = folder / "RoomServerProfiles.java"
    mapping = {DEFAULT: args.server, EDGE: args.edge}
    data = profiles.read_text("utf-8")
    if any(data.count(k) != 1 for k in mapping):
        raise ValueError("Unexpected Android room profiles")
    data = re.sub("|".join(map(re.escape, mapping)), lambda match: mapping[match[0]], data)
    profiles.write_text(data, encoding="utf-8", newline="\n")
    replace(folder / "RoomClient.java", MIRROR, args.mirror)
    if args.lan_pin:
        import ipaddress
        ip = ipaddress.ip_address(urlsplit(args.server).hostname)
        networks = ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"]
        if not any(ip in ipaddress.ip_network(net) for net in networks) or not re.fullmatch("[0-9a-fA-F]{64}", args.lan_pin):
            raise ValueError("Expected a LAN IP and SHA-256 certificate fingerprint")
        replace(profiles, 'SELF_HOST, ""', f'SELF_HOST, "{args.lan_pin}"')
        replace(folder / "RoomDialog.java", 'profiles.current(previous, preferences.getString("pin", ""))',
                'profiles.current(previous, preferences.getString("pin", RoomServerProfiles.SELF_HOST.equals(previous) ? "'
                + args.lan_pin + '" : ""))')


def build_adx(args):
    from urllib.request import urlopen

    work, tools = args.work, args.tools
    source = work / "addon"
    shutil.copytree(ASSETS / "adx", source)
    configure_adx(args, source)
    jdk = args.jdk / "bin"
    java = jdk / "java.exe"
    clang = args.ndk / "toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe"
    for path in [clang, java, jdk / "javac.exe", tools / "lib/d8.jar", tools / "zipalign.exe",
                 tools / "lib/apksigner.jar", tools / "aapt.exe", args.platform]:
        if not path.is_file():
            raise FileNotFoundError(path)
    jar = args.jar or work / "nv-websocket-client-2.14.jar"
    if not args.jar:
        url = "https://repo.maven.apache.org/maven2/com/neovisionaries/nv-websocket-client/2.14/" + jar.name
        with urlopen(url, timeout=60) as response, jar.open("xb") as out:
            shutil.copyfileobj(response, out)
    if digest(jar) != "eed0fb6f5ef5db17d087039f1e829cfe827363b2863265258a96f0ed323313b7":
        raise ValueError("Unexpected nv-websocket-client 2.14 digest")
    for abi, target in [("arm64-v8a", "aarch64-linux-android25"), ("armeabi-v7a", "armv7a-linux-androideabi25")]:
        native = work / "native" / abi
        native.mkdir(parents=True)
        run(clang, "--target=" + target, "-fPIC", "-shared", "-O2", "-Wall", "-Wextra", "-Werror",
            "-Wl,-z,max-page-size=16384", "-Wl,-soname,libadxselection.so", source / "native/selection.c",
            "-ldl", "-llog", "-o", native / "libadxselection.so")
    jars = adx_dependencies(args, source, jar)
    stub, classes, dex = [work / d for d in ("stubs", "classes", "dex")]
    for path in (stub, classes, dex):
        path.mkdir()
    javac = [jdk / "javac.exe", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options"]
    run(*javac, "-cp", args.platform, "-d", stub, source / "compile-only/com/unity3d/player/UnityPlayerActivity.java")
    run(*javac, "-cp", os.pathsep.join(map(str, (args.platform, stub, *jars))), "-d", classes,
        *sorted((source / "src").rglob("*.java")))
    addon = work / "addon.jar"
    run(jdk / "jar.exe", "cf", addon, "-C", classes, "io")
    run(java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--release", "--min-api", "25",
        "--lib", args.platform, "--classpath", stub, "--output", dex, addon, *jars)
    # Persist only the local builder's own identity across versioned output directories.
    identity = args.identity or work
    identity.mkdir(parents=True, exist_ok=True)
    ui_keys = identity / "room-ui-signing" if args.identity else source / ".build/room-ui-signing"
    os.environ["ADX_ROOM_UI_LOCAL"] = str(ui_keys)
    run(sys.executable, "-B", source / "room_ui_pack.py", "init-key")
    unsigned, aligned, apk = [work / name for name in ("unsigned.apk", "aligned.apk", "ADX-LAN.apk")]
    run(sys.executable, "-B", source / "repack.py", args.source, dex, unsigned, "--native", work / "native",
        "--conscrypt", work / "conscrypt.properties", "--room-ui-key", ui_keys / "public.der")
    run(tools / "zipalign.exe", "-P", "16", "4", unsigned, aligned)
    key = identity / "local-test.p12"
    if not key.exists():
        run(jdk / "keytool.exe", "-genkeypair", "-keystore", key, "-alias", "local-test", "-storetype", "PKCS12",
            "-storepass", "android", "-keypass", "android", "-keyalg", "RSA", "-keysize", "2048",
            "-validity", "3650", "-dname", "CN=Local Room Test")
    run(java, "-jar", tools / "lib/apksigner.jar", "sign", "--ks", key, "--ks-key-alias", "local-test",
        "--ks-pass", "pass:android", "--v4-signing-enabled", "false", "--out", apk, aligned)
    run(tools / "zipalign.exe", "-c", "-P", "16", "4", apk)
    verify(apk, tools, args.jdk, "io.chartroom.adxpatch")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="client", required=True)
    maj = sub.add_parser("maj")
    maj.add_argument("--unity", type=Path)
    maj.add_argument("--portable-cache", type=Path, help="Use the bundled verified upstream ZIP and pinned UPM cache instead of Git export")
    maj.add_argument("--edge", default=EDGE, help="Optional second room server and Cloudflare archive origin")
    maj.add_argument("--mirror", default=MIRROR, help="Optional trusted ZIP mirror origin")
    maj.add_argument("--packages-from", type=Path, help="Optional trusted imported Unity project for local Git and registry packages")
    maj.add_argument("--prepare-only", action="store_true")
    maj.add_argument("--resume", action="store_true", help="Continue an existing prepared project, keeping its settings")
    adx = sub.add_parser("adx")
    for key in ("jdk", "tools", "platform", "ndk"):
        adx.add_argument("--" + key, required=True, type=Path)
    adx.add_argument("--edge", default=EDGE)
    adx.add_argument("--mirror", default=MIRROR)
    adx.add_argument("--lan-pin", help="Private LAN certificate fingerprint, only for a local IP")
    adx.add_argument("--dependencies", type=Path, help="Optional offline cache keyed by the original filenames in dependencies.json")
    adx.add_argument("--identity", type=Path, help="Optional private signing directory to reuse for your own devices")
    adx.add_argument("--jar", type=Path, help="Optional offline nv-websocket-client 2.14 JAR")
    for cmd in (maj, adx):
        cmd.add_argument("--work", required=True, type=Path, help="New private directory outside source and skill")
        cmd.add_argument("--source", required=True, type=Path)
        cmd.add_argument("--server", default=DEFAULT, help="Public HTTPS origin without path or credentials")
    args = parser.parse_args()
    for key, value in vars(args).items():
        if isinstance(value, Path):
            setattr(args, key, value.resolve())
    for option in ("server", "edge", "mirror"):
        if not hasattr(args, option):
            continue
        origin = getattr(args, option)
        try:
            valid = bool(re.fullmatch(r"https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?", origin))
            valid = valid and urlsplit(origin).port != 0 and not urlsplit(origin).hostname.endswith(".")
        except (AttributeError, ValueError):
            valid = False
        if not valid:
            parser.error(f"--{option} requires an HTTPS hostname and optional port only")
    if getattr(args, "identity", None) and (args.identity.is_relative_to(ASSETS.parent) or args.identity.is_relative_to(args.source)):
        parser.error("Select a private signing directory outside the repository and original files")
    if args.work.is_relative_to(ASSETS.parent) or args.work.is_relative_to(args.source):
        parser.error("Keep the build directory outside both inputs")
    if args.client == "maj" and not args.prepare_only and not args.unity:
        parser.error("Supply --unity or request --prepare-only")
    if args.client == "adx" and digest(args.source) != APK_HASH:
        parser.error("Expected AstroDX 2.2.0.0023 SHA256 " + APK_HASH)
    if not getattr(args, "resume", False):
        args.work.mkdir(parents=True, exist_ok=False)
    cache = args.work / "tmp"
    cache.mkdir(exist_ok=True)
    for var in ("TEMP", "TMP", "TMPDIR"):
        os.environ[var] = str(cache)
    for key in ("GRADLE_USER_HOME", "UPM_CACHE_ROOT", "DOTNET_CLI_HOME"):
        os.environ.setdefault(key, str(args.work / key))
    os.environ["JAVA_TOOL_OPTIONS"] = os.environ.get("JAVA_TOOL_OPTIONS", "") + f' "-Djava.io.tmpdir={cache.as_posix()}"'
    if args.client == "maj":
        build_maj(args)
    else:
        build_adx(args)


if __name__ == "__main__":
    main()

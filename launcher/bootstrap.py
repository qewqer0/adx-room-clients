"""Small, dependency-free Windows starter. Only the maintainer's fixed GitHub projects can supply updates."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
GIT = ROOT / "run/git"
SOURCE = "https://codeload.github.com/qewqer0/"
MAX_ZIP = 12 * 1024 * 1024
MAX_FILES = 2500
MAX_UNPACKED = 48 * 1024 * 1024


def check(condition, why):
    if not condition:
        raise ValueError(why)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def tree_hash(files):
    return sha("".join(f"{sha(files[n])}  {n}\n" for n in sorted(files)).encode())


def oid(value):
    check(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value), "Invalid git commit")
    return value


def safe(name):
    path = PurePosixPath(name)
    check(len(name) < 256 and path.parts and path.as_posix() == name and not path.is_absolute(), "Invalid path")
    for p in path.parts:
        check(p not in (".", "..", ".git", ".env") and not p.endswith((" ", ".")), "Invalid component")
        check(not re.search(r'[\x00-\x1f<>:"/\\|?*]', p), "Unsafe filename")
        check(not re.fullmatch(r"(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\..*)?", p), "Reserved filename")
    return name


def archive(raw, project):
    check(0 < len(raw) <= MAX_ZIP, "Unexpected snapshot size")
    files, seen = {}, set()
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        rev = oid(z.comment.decode("ascii"))
        items = z.infolist()
        check(0 < len(items) <= MAX_FILES and sum(i.file_size for i in items) <= MAX_UNPACKED, "Oversized snapshot")
        prefix = items[0].filename.split("/", 1)[0]
        check(prefix.startswith(project + "-"), "Wrong repository")
        safe(prefix)
        for i in items:
            check(i.filename.startswith(prefix + "/") and not stat.S_ISLNK(i.external_attr >> 16), "Unexpected root or symlink")
            if i.is_dir():
                continue
            n = safe(i.filename[len(prefix) + 1:])
            check(n.casefold() not in seen, "Overlapping archive entries")
            seen.add(n.casefold())
            files[n] = z.read(i)
        timestamp = tuple(items[0].date_time)
    return rev, files, timestamp


def fetch(project, revision):
    check(project in ("adx-room-clients", "adx-room-server"), "Unknown project")
    if revision != "refs/heads/main":
        oid(revision)
    url = SOURCE + project + "/zip/" + revision
    curl = Path(os.environ["SystemRoot"]) / "System32/curl.exe"
    # No user curl configuration, Git credentials, private repositories, arbitrary URLs or insecure TLS.
    result = subprocess.run([curl, "-q", "--proto", "=https", "--fail", "--silent", "--show-error",
                             "--connect-timeout", "7", "--max-time", "30", "--max-filesize", str(MAX_ZIP), url],
                            capture_output=True, timeout=36)
    check(not result.returncode, "GitHub connection failed")
    return result.stdout


def unpack_local(folder, lock):
    check(len(lock["files"]) <= MAX_FILES, "Bundled file list invalid")
    files = {}
    for name in lock["files"]:
        p = folder / safe(name)
        check(p.resolve().is_relative_to(folder.resolve()) and p.is_file(), "Missing bundled file")
        files[name] = p.read_bytes()
    check(tree_hash(files) == lock["sha256"], "The bundled snapshot was changed")
    return oid(lock["commit"]), files, (0,)


def channel(files):
    d = json.loads(files["launcher/channel.json"])
    check(d["schema"] == 1, "This version needs a new starter")
    oid(d["server"])
    check(re.fullmatch("[a-f0-9]{64}", d["serverTree"]), "Invalid server digest")
    for n in ("launcher/guide.py", "launcher/home.html", "launcher/originals.py", "launcher/downloads.json",
              "skills/build-adx-room/scripts/build.py", "skills/build-adx-room/assets/adx/repack.py",
              "skills/build-adx-room/assets/maj/integration.patch", "LICENSE"):
        check(files.get(n), "Incomplete client source")
    for n, b in files.items():
        if n.endswith(".py") and n.startswith(("launcher/", "skills/build-adx-room/")):
            compile(b, n, "exec")
    return d


def versions(files):
    """Use the Android build numbers to reject an accidentally reverted branch."""
    folder = "skills/build-adx-room/"
    a = files[folder + "assets/adx/repack.py"]
    m = files[folder + "scripts/build.py"]
    adx = re.search(rb'\("manifest", "versionCode"\): \(\d+, (\d+)\)', a)
    maj = re.search(rb'(?m)^MAJ_VERSION_CODE = "(\d+)"', m)
    check(adx and maj, "Unknown Android metadata")
    return int(adx[1]), int(maj[1])


def atomic(path, data):
    path.parent.mkdir(exist_ok=True, parents=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as temp:
        temp.write(data)
    os.replace(temp.name, path)


def read_cache(kind, digest):
    check(bool(re.fullmatch(r"[0-9a-f]{64}", digest)), "Invalid local cache index")
    p = GIT / (kind + "-" + digest + ".zip")
    check(p.stat().st_size <= MAX_ZIP, "Cache size invalid")
    b = p.read_bytes()
    check(sha(b) == digest, "Cache verification failed")
    return b


def select(bundled=False, offline=False):
    lock = json.loads((ROOT / "bundle.json").read_text("utf-8"))
    def server_for(client_files, earlier, online):
        d = channel(client_files)
        if d["server"] == lock["server"]["commit"]:
            server = unpack_local(ROOT / "server", lock["server"])
            raw = None
        else:
            try:
                raw = read_cache("server", earlier["server"])
                server = archive(raw, "adx-room-server")
                check(server[0] == d["server"], "Update required")
            except (KeyError, ValueError, OSError, zipfile.BadZipFile):
                if not online:
                    raise
                raw = fetch("adx-room-server", d["server"])
                server = archive(raw, "adx-room-server")
        check(server[0] == d["server"] and tree_hash(server[1]) == d["serverTree"], "Server source does not match the client")
        return server, raw

    def baseline():
        client = unpack_local(ROOT / "clients", lock["clients"])
        return client, server_for(client[1], {}, False)[0]

    if bundled:
        return (*baseline(), "bundled")
    last, cached = {}, None
    try:
        index = json.loads((GIT / "last.json").read_text("utf-8"))
        prior = archive(read_cache("clients", index["clients"]), "adx-room-clients")
        check(prior[0] == index["commit"], "Cached commit mismatch")
        cached = prior, server_for(prior[1], index, False)[0]
        last = index
    except (KeyError, ValueError, OSError, TypeError, SyntaxError, zipfile.BadZipFile):
        pass
    if not offline:
        try:
            print("正在从 GitHub 检查联机版更新…", flush=True)
            raw = fetch("adx-room-clients", "refs/heads/main")
            client = archive(raw, "adx-room-clients")
            floor = versions(cached[0][1]) if cached else tuple(lock["versionCodes"])
            check(all(a >= b for a, b in zip(versions(client[1]), floor)), "An older Android build was returned")
            if cached:
                check(client[2] >= cached[0][2], "An older snapshot was returned")
            if client[0] == lock["clients"]["commit"]:
                check(tree_hash(client[1]) == lock["clients"]["sha256"], "Bundled and online sources differ")
            server, server_raw = server_for(client[1], last, True)
            new = {"commit": client[0]}
            for k, b in [("clients", raw), ("server", server_raw)]:
                if b is not None:
                    digest = sha(b)
                    new[k] = digest
                    if last.get(k) != digest:
                        atomic(GIT / (k + "-" + digest + ".zip"), b)
            atomic(GIT / "last.json", json.dumps(new).encode())
            return client, server, "github"
        except (OSError, ValueError, TypeError, KeyError, SyntaxError, zipfile.BadZipFile, subprocess.TimeoutExpired) as ex:
            print("未能确认 GitHub 最新版，将检查本地快照。", type(ex).__name__, flush=True)
    return (*cached, "cache") if cached else (*baseline(), "offline")


def materialize(folder, items):
    for n, b in items.items():
        target = folder / safe(n)
        check(target.resolve().is_relative_to(folder.resolve()), "Unsafe output path")
        if not target.is_file() or target.read_bytes() != b:
            atomic(target, b)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--bundled", action="store_true", help="Only use the original packaged source")
    ap.add_argument("--offline", action="store_true", help="Skip the source check and prefer verified cache")
    ap.add_argument("--check", action="store_true", help="Check version pairing, then exit")
    args = ap.parse_args()
    client, server, status = select(args.bundled, args.offline)
    print(status, "clients", client[0], "server", server[0], "Android codes", versions(client[1]), flush=True)
    if args.check:
        return 0
    run = ROOT / "run"
    run.mkdir(exist_ok=True)
    # Recreate scripts in a private versioned working directory. Never execute files from input or output.
    with tempfile.TemporaryDirectory(prefix="v", dir=run, ignore_cleanup_errors=True) as temp:
        area = Path(temp)
        materialize(area, client[1])
        materialize(run / ("server-" + server[0][:12]), server[1])
        cmd = [sys.executable, "-B", "-X", "utf8", area / "launcher/guide.py", str(ROOT), client[0], server[0], status]
        return subprocess.call(cmd, cwd=ROOT)


if __name__ == "__main__":
    sys.exit(main())

"""Lock a compatible public server by its committed file tree. Never read its working copy."""
import argparse
from pathlib import Path
import io
import json
import subprocess
import zipfile
from bootstrap import oid, safe, tree_hash


def pin(repo, commit, config):
    revision = oid(commit)
    prefix = ["git", "-C", str(repo)]
    ref = subprocess.check_output(prefix + ["rev-parse", revision + "^{commit}"]).decode().strip()
    if ref != revision:
        raise ValueError("Expected a commit ID, not a tag object")
    raw = subprocess.check_output(prefix + ["archive", "--format=zip", revision])
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        files = {safe(n): archive.read(n) for n in archive.namelist() if not n.endswith("/")}
    if not {"package.json", "gateway.mjs", "deploy/verify.mjs", "cloudflare/README.md"} <= files.keys():
        raise ValueError("Expected public room server source")
    channel = json.loads(config.read_text("utf8"))
    before = channel["server"]
    channel.update(server=revision, serverTree=tree_hash(files))
    config.write_text(json.dumps(channel, indent=2) + "\n", encoding="utf8", newline="\n")
    prompt = config.parent / "服务器交给AI.txt"
    if prompt.is_file():
        text = prompt.read_text("utf8").replace(before, revision)
        prompt.write_text(text, encoding="utf8", newline="\n")
    print("Server", revision, len(files), "files", channel["serverTree"])


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo", type=Path, required=True)
    ap.add_argument("--commit", required=True)
    options = ap.parse_args()
    pin(options.repo, options.commit, Path(__file__).with_name("channel.json"))

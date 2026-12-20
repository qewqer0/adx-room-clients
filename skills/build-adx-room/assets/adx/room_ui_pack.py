import argparse
import base64
import json
import os
import tempfile
from pathlib import Path

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa


ROOT = Path(__file__).resolve().parent
KEY_DIR = Path(os.environ.get("ADX_ROOM_UI_LOCAL", ROOT / ".build" / "room-ui-signing"))
PRIVATE = KEY_DIR / "private.pem"
PUBLIC = KEY_DIR / "public.der"


def atomic_write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".room-ui-", delete=False) as handle:
        temporary = Path(handle.name)
        try:
            handle.write(data)
        except BaseException:
            handle.close()
            temporary.unlink(missing_ok=True)
            raise
    try:
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def private_key(path):
    key = serialization.load_pem_private_key(path.read_bytes(), password=None)
    if not isinstance(key, rsa.RSAPrivateKey) or key.key_size != 3072:
        raise ValueError("房间界面发布需要 3072 位 RSA 私钥")
    return key


def initialize():
    KEY_DIR.mkdir(parents=True, exist_ok=True)
    if not PRIVATE.is_file():
        if PUBLIC.exists():
            raise ValueError("公钥已存在。请恢复原发布私钥，避免让现有客户端失去更新能力")
        key = rsa.generate_private_key(public_exponent=65537, key_size=3072)
        encoded = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                    serialization.NoEncryption())
        with os.fdopen(os.open(PRIVATE, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as handle:
            handle.write(encoded)
    public = private_key(PRIVATE).public_key().public_bytes(serialization.Encoding.DER,
                                                            serialization.PublicFormat.SubjectPublicKeyInfo)
    if PUBLIC.is_file() and PUBLIC.read_bytes() != public:
        raise ValueError("发布私钥与现有公钥不匹配")
    atomic_write(PUBLIC, public)


def build(source, output, signing_key):
    config = json.loads(source.read_text(encoding="utf-8-sig"))
    if (not isinstance(config, dict) or config.get("schema") != 1
            or type(config.get("version")) is not int or not 1 <= config["version"] <= 2_147_483_647
            or not isinstance(config.get("room"), dict) or not isinstance(config.get("draw"), dict)):
        raise ValueError("界面包需要 schema、version、room 和 draw")
    payload = json.dumps(config, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode()
    if len(payload) > 8192:
        raise ValueError("界面包配置超过 8 KiB")
    signature = private_key(signing_key).sign(payload, padding.PKCS1v15(), hashes.SHA256())
    artifact = {"payload": base64.b64encode(payload).decode(), "signature": base64.b64encode(signature).decode()}
    atomic_write(output, json.dumps(artifact, separators=(",", ":")).encode())
    print(output.resolve())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="签署 ADX 房间界面热更新包")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("init-key")
    pack = commands.add_parser("pack")
    pack.add_argument("source", type=Path)
    pack.add_argument("output", type=Path)
    pack.add_argument("--key", type=Path, default=PRIVATE)
    args = parser.parse_args()
    if args.command == "init-key":
        initialize()
    else:
        build(args.source, args.output, args.key)

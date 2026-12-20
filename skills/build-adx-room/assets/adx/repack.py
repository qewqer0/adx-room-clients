import argparse
import hashlib
import re
import struct
import zipfile
from pathlib import Path


SOURCE_HASH = "314447d1196fc661b295bca428259239241782776db6e44668c3e6d3f036a6e9"
ORIGINAL = "com.Reflektone.AstroDX"
PRIVATE = "io.chartroom.adxpatch"
UNITY_ACTIVITY = "com.unity3d.player.UnityPlayerActivity"
PATCH_ACTIVITY = "io.chartroom.adxpatch.PatchActivity"
GATE_ACTIVITY = "io.chartroom.adxpatch.StorageGateActivity"
PATCH_APPLICATION = "io.chartroom.adxpatch.PatchApplication"
ANDROID_NS = "http://schemas.android.com/apk/res/android"
NO_INDEX = 0xFFFFFFFF
SIGNATURE = re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC))", re.I)


def u16(data, at):
    return struct.unpack_from("<H", data, at)[0]


def u32(data, at):
    return struct.unpack_from("<I", data, at)[0]


def chunks(data, container_type):
    if u16(data, 0) != container_type or u32(data, 4) != len(data):
        raise ValueError(f"Unexpected Android resource container {container_type:#x}")
    pos = u16(data, 2)
    while pos < len(data):
        kind, header, size = struct.unpack_from("<HHI", data, pos)
        if not 8 <= header <= size <= len(data) - pos:
            raise ValueError("Invalid Android resource chunk")
        yield pos, kind, header, size
        pos += size


class StringPool:
    """UTF-16 value pool used by this exact compiled Android manifest."""

    def __init__(self, data):
        self.strings = []
        count, styles, flags, offset, _ = struct.unpack_from("<5I", data, 8)
        if u16(data, 2) != 28 or styles or flags:
            raise ValueError("Unexpected manifest string pool encoding")
        for i in range(count):
            pos = offset + u32(data, 28 + i * 4)
            length = u16(data, pos)
            if length & 0x8000 or pos + length * 2 + 4 > len(data):
                raise ValueError("Invalid manifest string length")
            self.strings.append(data[pos + 2:pos + 2 + length * 2].decode("utf-16le"))

    def intern(self, value):
        if value not in self.strings:
            self.strings.append(value)
        return self.strings.index(value)

    def encode(self):
        offsets = bytearray()
        values = bytearray()
        for string in self.strings:
            payload = string.encode("utf-16le")
            offsets.extend(struct.pack("<I", len(values)))
            values.extend(struct.pack("<H", len(payload) // 2))
            values.extend(payload + b"\0\0")
        values.extend(b"\0" * (-len(values) % 4))
        offset = 28 + len(offsets)
        return struct.pack("<HH6I", 1, 28, offset + len(values), len(self.strings),
                           0, 0, offset, 0) + offsets + values


def patch_manifest(original):
    data = bytearray(original)
    replacements = {
        ("manifest", "package"): (ORIGINAL, PRIVATE),
        ("manifest", "versionCode"): (4, 39),
        ("manifest", "versionName"): ("2.2.0.0023", "2.2.0.0023-r28"),
        ("application", "label"): (0x7F040005, "AstroDX 联机版"),
        ("activity", "name"): (UNITY_ACTIVITY, PATCH_ACTIVITY),
        ("provider", "authorities"): (
            f"com.keiwando.nativefileso.{ORIGINAL}.fileprovider",
            f"com.keiwando.nativefileso.{PRIVATE}.fileprovider",
        ),
    }
    found = set()
    pool_at = pool_size = None
    pool = None
    for pos, kind, _, size in chunks(data, 3):
        if kind == 1:
            pool_at, pool_size = pos, size
            pool = StringPool(data[pos:pos + size])
        elif kind == 0x102:
            if pool is None:
                raise ValueError("Expected manifest string pool before XML elements")
            element = pool.strings[u32(data, pos + 20)]
            start, width, count = struct.unpack_from("<3H", data, pos + 24)
            if width != 20 or pos + 16 + start + count * width > pos + size:
                raise ValueError("Unexpected manifest attribute layout")
            for entry in range(count):
                at = pos + 16 + start + entry * width
                key = (element, pool.strings[u32(data, at + 4)])
                if key not in replacements:
                    continue
                expected, replacement = replacements[key]
                value = u32(data, at + 16)
                actual = pool.strings[value] if data[at + 15] == 3 else value
                if actual != expected:
                    continue
                if key in found:
                    raise ValueError(f"Ambiguous manifest attribute {key}")
                if isinstance(replacement, str):
                    index = pool.intern(replacement)
                    struct.pack_into("<IHBBI", data, at + 8, index, 8, 0, 3, index)
                else:
                    struct.pack_into("<I", data, at + 16, replacement)
                found.add(key)
    if found != set(replacements):
        raise ValueError(f"Missing original manifest attributes: {set(replacements) - found}")
    def attribute(name, value):
        if isinstance(value, str):
            raw = encoded = pool.intern(value)
            value_type = 3
        else:
            raw = NO_INDEX
            encoded = NO_INDEX if value else 0
            value_type = 0x12
        return struct.pack("<IIIHBBI", pool.intern(ANDROID_NS), pool.intern(name),
                           raw, 8, 0, value_type, encoded)

    resource_map_at = next(pos for pos, kind, _, _ in chunks(data, 3) if kind == 0x180)
    ids = list(struct.unpack_from(f"<{(u32(data, resource_map_at + 4) - 8) // 4}I", data,
                                  resource_map_at + 8))
    def start_element(tag, attrs, line=0):
        attrs = sorted(attrs, key=lambda attr: ids[u32(attr, 4)])
        return (struct.pack("<HHIII", 0x102, 16, 36 + 20 * len(attrs), line, NO_INDEX)
                + struct.pack("<II6H", NO_INDEX, pool.intern(tag), 20, 20, len(attrs), 0, 0, 0)
                + b"".join(attrs))

    def end_element(tag):
        return struct.pack("<HHIIIII", 0x103, 16, 24, 0, NO_INDEX, NO_INDEX, pool.intern(tag))

    def element(tag, **attrs):
        return start_element(tag, [attribute(name, value) for name, value in attrs.items()]) + end_element(tag)

    parts = []
    in_launcher = False
    launcher_children = []
    patch_start = None
    for pos, kind, _, size in chunks(data, 3):
        chunk = bytes(data[pos:pos + size])
        if kind in (0x102, 0x103):
            tag = pool.strings[u32(chunk, 20)]
        if kind == 0x102:
            start, _, count = struct.unpack_from("<3H", chunk, 24)
            attrs = [chunk[i:i + 20] for i in range(16 + start, 16 + start + 20 * count, 20)]
            names = [pool.strings[u32(attr, 4)] for attr in attrs]
            if tag == "application":
                parts.extend([
                    element("uses-permission", name="android.permission.MANAGE_EXTERNAL_STORAGE"),
                    element("uses-permission", name="android.permission.ACCESS_WIFI_STATE"),
                    element("uses-permission", name="android.permission.POST_NOTIFICATIONS"),
                ])
                if "name" in names:
                    raise ValueError("The original APK already supplies an Application class")
                chunk = start_element(tag, attrs + [attribute("name", PATCH_APPLICATION)])
                parts.extend([
                    chunk,
                    element("receiver", name="io.chartroom.adxpatch.DebugPairingReply",
                            enabled=True, exported=False),
                ])
                continue
            if (tag == "activity" and "name" in names
                    and u32(attrs[names.index("name")], 16) == pool.strings.index(PATCH_ACTIVITY)):
                in_launcher = True
                patch_attrs = attrs.copy()
                patch_attrs[names.index("exported")] = attribute("exported", False)
                patch_start = start_element(tag, patch_attrs)
                attrs[names.index("name")] = attribute("name", GATE_ACTIVITY)
                launch_mode = bytearray(attrs[names.index("launchMode")])
                struct.pack_into("<I", launch_mode, 16, 0)
                attrs[names.index("launchMode")] = launch_mode
                chunk = start_element(tag, attrs)
            elif in_launcher and tag in ("meta-data", "layout"):
                launcher_children.append(chunk)
        elif kind == 0x103 and in_launcher:
            if tag in ("meta-data", "layout"):
                launcher_children.append(chunk)
            if tag == "activity":
                parts.extend([chunk, patch_start, *launcher_children, end_element("activity")])
                in_launcher = False
                continue
        parts.append(None if pos == pool_at else chunk)

    if patch_start is None:
        raise ValueError("Unity activity not copied")
    encoded = b"".join(pool.encode() if part is None else part for part in parts)
    return data[:4] + struct.pack("<I", 8 + len(encoded)) + encoded


def patch_resource_package(original):
    data = bytearray(original)
    names = [pos + 12 for pos, kind, header, _ in chunks(data, 2)
             if kind == 0x200 and header >= 268 and u32(data, pos + 8) == 0x7F]
    if len(names) != 1:
        raise ValueError("Unexpected app resource package count")
    at = names[0]
    name = data[at:at + 256].decode("utf-16le").split("\0", 1)[0]
    if name != ORIGINAL:
        raise ValueError("Unexpected app resource package name")
    data[at:at + 256] = PRIVATE.encode("utf-16le").ljust(256, b"\0")
    return data


def repack(source, dex, output, room_config=None, native=None, conscrypt=None, room_ui_key=None):
    if source.resolve() == output.resolve():
        raise ValueError("Requested output must differ from the original APK")
    with source.open("rb") as stream:
        source_hash = hashlib.file_digest(stream, "sha256").hexdigest()
    if source_hash != SOURCE_HASH:
        raise ValueError(f"This patch targets the supplied 2.2.0.0023 APK, SHA-256 {SOURCE_HASH}")
    dex_files = [dex] if dex.is_file() else sorted(dex.glob("classes*.dex"),
                                                  key=lambda p: int(p.stem[7:] or "1"))
    if not dex_files or any(not file.read_bytes().startswith(b"dex\n") for file in dex_files):
        raise ValueError("D8 did not produce a DEX file")
    with zipfile.ZipFile(source) as incoming:
        if "classes2.dex" in incoming.namelist():
            raise ValueError("Additional DEX slot already exists")
        manifest = patch_manifest(incoming.read("AndroidManifest.xml"))
        resources = patch_resource_package(incoming.read("resources.arsc"))
        with zipfile.ZipFile(output, "w", allowZip64=False) as outgoing:
            for item in incoming.infolist():
                if not SIGNATURE.fullmatch(item.filename):
                    if item.filename == "AndroidManifest.xml":
                        content = manifest
                    elif item.filename == "resources.arsc":
                        content = resources
                    else:
                        content = incoming.read(item)
                    outgoing.writestr(item, content)
            for number, file in enumerate(dex_files, start=2):
                outgoing.write(file, f"classes{number}.dex", zipfile.ZIP_DEFLATED)
            if conscrypt is not None:
                outgoing.write(conscrypt, "org/conscrypt/conscrypt.properties", zipfile.ZIP_DEFLATED)
                outgoing.write(Path(__file__).with_name("wireless-dependencies.txt"),
                               "assets/adx-wireless-dependencies.txt", zipfile.ZIP_DEFLATED)
            if room_config is not None:
                outgoing.writestr("assets/adx-room.json", room_config.read_bytes(), zipfile.ZIP_DEFLATED)
            if room_ui_key is not None:
                outgoing.write(room_ui_key, "assets/adx-room-ui.der", zipfile.ZIP_DEFLATED)
            if native is not None:
                for abi in ("arm64-v8a", "armeabi-v7a"):
                    for library in sorted((native / abi).glob("*.so")):
                        target = f"lib/{abi}/{library.name}"
                        if target in incoming.namelist():
                            raise ValueError(f"Native dependency conflicts with original APK: {target}")
                        outgoing.write(library, target, zipfile.ZIP_DEFLATED)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Build an unsigned patch from the supplied APK")
    parser.add_argument("source", type=Path)
    parser.add_argument("dex", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--room-config", type=Path)
    parser.add_argument("--native", type=Path)
    parser.add_argument("--conscrypt", type=Path)
    parser.add_argument("--room-ui-key", type=Path)
    args = parser.parse_args()
    repack(args.source, args.dex, args.output, args.room_config, args.native, args.conscrypt, args.room_ui_key)

"""Check V1 serialized model fields actually declared in minified release DEX files.

Only reads local APK ZIPs; no Android device or signing keys required.
"""
import argparse
import struct
import zipfile
from pathlib import Path

EXPECTED = {
    "Lcom/zfdang/touchhelper/PackageWidgetDescription;": {
        "packageName": "Ljava/lang/String;", "activityName": "Ljava/lang/String;",
        "className": "Ljava/lang/String;", "idName": "Ljava/lang/String;",
        "description": "Ljava/lang/String;", "text": "Ljava/lang/String;",
        "position": "Landroid/graphics/Rect;", "clickable": "Z", "onlyClick": "Z",
    },
    "Lcom/zfdang/touchhelper/PackagePositionDescription;": {
        "packageName": "Ljava/lang/String;", "activityName": "Ljava/lang/String;",
        "x": "I", "y": "I",
    },
}


def verify(path: Path) -> None:
    found = {}
    with zipfile.ZipFile(path) as apk:
        if any(name.endswith("libtouchhelper_jni.so") for name in apk.namelist()):
            raise ValueError("Unexpected Rust library")
        for name in apk.namelist():
            if not name.startswith("classes") or not name.endswith(".dex"):
                continue
            data = apk.read(name)
            if not data.startswith(b"dex\n"):
                raise ValueError("Unsupported DEX")
            def u32(p):
                return struct.unpack_from("<I", data, p)[0]

            def leb(p):
                value = shift = 0
                while shift < 35:
                    byte = data[p]
                    p += 1
                    value |= (byte & 127) << shift
                    if byte < 128:
                        return value, p
                    shift += 7
                raise ValueError("Invalid ULEB128")

            string_count, string_offset = u32(56), u32(60)
            type_count, type_offset = u32(64), u32(68)
            field_count, field_offset = u32(80), u32(84)
            class_count, class_offset = u32(96), u32(100)

            def string(i):
                if i >= string_count:
                    raise ValueError("Invalid string index")
                _, p = leb(u32(string_offset + 4 * i))
                # Model field names and descriptors are ASCII DEX strings.
                return data[p:data.index(0, p)].decode("utf-8", errors="replace")

            def typename(i):
                if i >= type_count:
                    raise ValueError("Invalid type index")
                return string(u32(type_offset + 4 * i))

            for i in range(class_count):
                p = class_offset + 32 * i
                descriptor = typename(u32(p))
                if descriptor not in EXPECTED:
                    continue
                cursor = u32(p + 24)
                if not cursor:
                    raise ValueError("Model has no class data")
                static, cursor = leb(cursor)
                instance, cursor = leb(cursor)
                _, cursor = leb(cursor)
                _, cursor = leb(cursor)
                fields = {}
                for count in (static, instance):
                    idx = 0
                    for _ in range(count):
                        delta, cursor = leb(cursor)
                        idx += delta
                        _, cursor = leb(cursor)
                        if idx >= field_count:
                            raise ValueError("Invalid field index")
                        owner, field_type, string_idx = struct.unpack_from(
                            "<HHI", data, field_offset + 8 * idx)
                        if typename(owner) != descriptor:
                            raise ValueError("Unexpected declaring class")
                        fields[string(string_idx)] = typename(field_type)
                found[descriptor] = fields
    for descriptor, expected in EXPECTED.items():
        actual = found.get(descriptor, {})
        if any(actual.get(key) != value for key, value in expected.items()):
            raise ValueError(f"V1 declared field mismatch: {descriptor}")
    print(f"{path.name}: {sum(map(len, EXPECTED.values()))} V1 declared DEX fields verified")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apks", nargs="+", type=Path)
    for apk_path in parser.parse_args().apks:
        verify(apk_path)

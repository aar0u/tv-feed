import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


ANDROID = "http://schemas.android.com/apk/res/android"
VERSION = re.compile(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)")


def tags(*args):
    return subprocess.check_output(["git", "tag", "--list", *args], text=True).splitlines()


def main(output_manifest, rolling_version):
    manifest = ET.parse("AndroidManifest.xml")
    root = manifest.getroot()
    name_key, code_key = (f"{{{ANDROID}}}{name}" for name in ("versionName", "versionCode"))
    base = VERSION.fullmatch(root.attrib[name_key])
    if base is None:
        raise SystemExit("Expected a numeric major.minor.patch versionName")
    base_code = int(root.attrib[code_key])

    major, minor, base_patch = map(int, base.groups())
    prefix = f"v{major}.{minor}."
    published = [int(tag[len(prefix):]) for tag in tags(prefix + "*") if VERSION.fullmatch(tag[1:])]
    if rolling_version:
        previous = VERSION.fullmatch(rolling_version)
        if previous is None:
            raise SystemExit("Expected a numeric version in the rolling release title")
        previous_major, previous_minor, previous_patch = map(int, previous.groups())
        if (previous_major, previous_minor) == (major, minor):
            published.append(previous_patch)
    patch = max(base_patch, max(published, default=-1) + 1)
    code = base_code + patch - base_patch
    if base_code < 1 or code > 2_100_000_000:
        raise SystemExit("APK versionCode is outside the supported range")

    version = f"{major}.{minor}.{patch}"
    root.set(name_key, version)
    root.set(code_key, str(code))
    ET.register_namespace("android", ANDROID)
    manifest.write(output_manifest, encoding="utf-8", xml_declaration=True)
    print(f"Release {version} (versionCode {code})", file=sys.stderr)
    print(f"name={version}\ncode={code}")


if __name__ == "__main__":
    main(Path(sys.argv[1]), sys.argv[2] if len(sys.argv) > 2 else "")

#!/usr/bin/env python3
"""Download clean upstream Android/Java dependencies for P6-06 Media from Maven Central & Google Maven."""
import os
import sys
import urllib.request

DEPS_DIR = os.path.expanduser("~/.p606media-deps/raw")

ARTIFACTS = [
    # LibVLC Android (official AAR with arm64-v8a + armeabi-v7a .so, assets, res, classes.jar)
    ("libvlc-all-3.6.0.aar", "https://repo1.maven.org/maven2/org/videolan/android/libvlc-all/3.6.0/libvlc-all-3.6.0.aar"),
    # SMBJ & transitive dependencies
    ("smbj-0.13.0.jar", "https://repo1.maven.org/maven2/com/hierynomus/smbj/0.13.0/smbj-0.13.0.jar"),
    ("asn-one-0.6.0.jar", "https://repo1.maven.org/maven2/com/hierynomus/asn-one/0.6.0/asn-one-0.6.0.jar"),
    ("mbassador-1.3.0.jar", "https://repo1.maven.org/maven2/net/engio/mbassador/1.3.0/mbassador-1.3.0.jar"),
    ("bcprov-jdk18on-1.77.jar", "https://repo1.maven.org/maven2/org/bouncycastle/bcprov-jdk18on/1.77/bcprov-jdk18on-1.77.jar"),
    ("slf4j-api-1.7.36.jar", "https://repo1.maven.org/maven2/org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar"),
    ("slf4j-nop-1.7.36.jar", "https://repo1.maven.org/maven2/org/slf4j/slf4j-nop/1.7.36/slf4j-nop-1.7.36.jar"),
    # AndroidX DocumentFile (for SAF CD ripping to USB/SD) & Annotation
    ("documentfile-1.0.1.aar", "https://dl.google.com/dl/android/maven2/androidx/documentfile/documentfile/1.0.1/documentfile-1.0.1.aar"),
    ("annotation-1.7.1.jar", "https://dl.google.com/dl/android/maven2/androidx/annotation/annotation/1.7.1/annotation-1.7.1.jar"),
    ("core-1.9.0.aar", "https://dl.google.com/dl/android/maven2/androidx/core/core/1.9.0/core-1.9.0.aar"),
]


def download(name: str, url: str) -> None:
    os.makedirs(DEPS_DIR, exist_ok=True)
    dest = os.path.join(DEPS_DIR, name)
    if os.path.isfile(dest) and os.path.getsize(dest) > 1024:
        print(f"[cached] {name} ({os.path.getsize(dest) // 1024} KB)")
        return
    tmp = dest + ".part"
    print(f"[fetch ] {name} ...")
    req = urllib.request.Request(url, headers={"User-Agent": "P606MediaBuilder/1.0"})
    with urllib.request.urlopen(req, timeout=120) as resp, open(tmp, "wb") as out:
        total = 0
        while True:
            chunk = resp.read(262144)
            if not chunk:
                break
            out.write(chunk)
            total += len(chunk)
    os.replace(tmp, dest)
    print(f"[  ok  ] {name} ({total // 1024} KB)")


def main() -> int:
    for name, url in ARTIFACTS:
        download(name, url)
    print("All dependencies ready in", DEPS_DIR)
    return 0


if __name__ == "__main__":
    sys.exit(main())

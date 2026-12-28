#!/usr/bin/env python3
"""Build, align, sign, and verify the optional Svale Media companion APK (dk.svale.media).

Must be signed with the same keystore as Svale (`dk.svale.v2`) so signature-level IPC
verification between Svale and Svale Media succeeds. Requests ONLY android.permission.INTERNET,
keeping the Svale keyboard strictly zero-permission.
"""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import zipfile

COMPANION_ROOT = Path(__file__).resolve().parent
REPO_ROOT = COMPANION_ROOT.parent


def find_sdk(explicit: Path | None) -> Path:
    if explicit:
        return explicit.resolve()
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(var)
        if val and Path(val).is_dir():
            return Path(val).resolve()
    raise FileNotFoundError(
        "Android SDK not found. Set ANDROID_HOME or pass --sdk /path/to/android-sdk."
    )


def find_jdk_tool(name: str) -> str:
    ext = ".exe" if os.name == "nt" else ""
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        cand = Path(java_home) / "bin" / (name + ext)
        if cand.is_file():
            return str(cand)
    found = shutil.which(name)
    if found:
        return found
    if os.name == "nt":
        for root in (Path(r"C:\Program Files\Eclipse Adoptium"), Path(r"C:\Program Files\Java")):
            if root.is_dir():
                for cand in sorted(root.glob(f"jdk-*/bin/{name}.exe"), reverse=True):
                    return str(cand)
    raise FileNotFoundError(f"JDK tool '{name}' not found. Install JDK 17+ and set JAVA_HOME or PATH.")


def pick_build_tools(sdk: Path) -> Path:
    bt_root = sdk / "build-tools"
    versions = sorted((p for p in bt_root.iterdir() if p.is_dir()), reverse=True)
    for v in versions:
        major = v.name.split(".")[0]
        if major.isdigit() and int(major) >= 35:
            return v
    raise FileNotFoundError(f"Android Build Tools >= 35.0.0 required in {bt_root}")


def pick_android_jar(sdk: Path) -> Path:
    for api in ("android-35", "android-36"):
        jar = sdk / "platforms" / api / "android.jar"
        if jar.is_file():
            return jar
    raise FileNotFoundError(f"Android Platform 35 (or 36) android.jar not found under {sdk / 'platforms'}")


def build(work: Path, sdk: Path, key_path: Path, out_apk: Path):
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True, exist_ok=True)

    tools = pick_build_tools(sdk)
    jar = pick_android_jar(sdk)
    javac = find_jdk_tool("javac")

    def run(program: str, *args: str, env=None):
        if program == "javac":
            tool = javac
        else:
            suffix = (".bat" if program in ("d8", "apksigner") else ".exe") if os.name == "nt" else ""
            tool = str(tools / (program + suffix))
        subprocess.run([tool, *args], cwd=work, check=True, env=env)

    # 1. Compile resources & link base APK
    run("aapt2", "compile", "--dir", str(COMPANION_ROOT / "res"), "-o", "res.zip")
    run(
        "aapt2", "link", "-I", str(jar), "--manifest", str(COMPANION_ROOT / "AndroidManifest.xml"),
        "--java", "gen", "-o", "base.apk", "res.zip",
    )

    # 2. Compile Java 8 -> classes.dex (min API 29)
    sources = [str(f) for folder in (COMPANION_ROOT / "src", work / "gen") for f in sorted(folder.rglob("*.java"))]
    (work / "classes").mkdir()
    (work / "dex").mkdir()
    run(
        "javac", "--release", "8", "-Xlint:-options", "-encoding", "UTF-8",
        "-cp", str(jar), "-d", "classes", *sources,
    )
    with zipfile.ZipFile(work / "classes.jar", "w") as zf:
        for p in (work / "classes").rglob("*.class"):
            zf.write(p, p.relative_to(work / "classes"))
    run("d8", "--release", "--min-api", "29", "--lib", str(jar), "--output", "dex", "classes.jar")
    with zipfile.ZipFile(work / "base.apk", "a") as zf:
        zf.write(work / "dex" / "classes.dex", "classes.dex", compress_type=zipfile.ZIP_DEFLATED)

    # 3. Align & sign with the exact same keystore as Svale
    run("zipalign", "-f", "-p", "4", "base.apk", "aligned.apk")
    pass_file = key_path.with_suffix(".p12.password")
    if not key_path.is_file() or not pass_file.is_file():
        raise FileNotFoundError(
            f"Expected Svale signing keystore and password file at {key_path} (build Svale first or pass --keystore)."
        )
    env = os.environ.copy()
    env["SVALE_KS_PASS"] = pass_file.read_text(encoding="utf-8").strip()
    out_apk.parent.mkdir(parents=True, exist_ok=True)
    run(
        "apksigner", "sign", "--ks", str(key_path), "--ks-pass", "env:SVALE_KS_PASS",
        "--v4-signing-enabled", "false", "--out", str(out_apk), "aligned.apk", env=env,
    )

    # 4. Verify signature, alignment, and INTERNET-only permission
    run("apksigner", "verify", "--verbose", str(out_apk))
    run("zipalign", "-c", "4", str(out_apk))
    aapt2 = str(tools / ("aapt2.exe" if os.name == "nt" else "aapt2"))
    perm_out = subprocess.check_output([aapt2, "dump", "permissions", str(out_apk)], text=True)
    print("Companion Permissions:\n" + perm_out.strip(), flush=True)
    for line in perm_out.splitlines():
        if "uses-permission" in line and "android.permission.INTERNET" not in line:
            raise ValueError(f"Unexpected companion permission: {line}")

    sha = hashlib.sha256(out_apk.read_bytes()).hexdigest()
    kb = out_apk.stat().st_size / 1024
    print(f"BUILT SVALE MEDIA COMPANION APK: {out_apk} ({kb:.1f} KiB) sha256={sha}", flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--sdk", type=Path, default=None, help="Android SDK path (defaults to ANDROID_HOME)")
    ap.add_argument("--keystore", "--key", dest="keystore", type=Path, default=REPO_ROOT / "build" / "svale-local.p12", help="Same PKCS12 keystore used for Svale")
    ap.add_argument("--work", type=Path, default=REPO_ROOT / "build" / "companion_staging", help="Temporary staging directory")
    ap.add_argument("--out", type=Path, default=REPO_ROOT / "build" / "Svale-Media-1.0.0.apk", help="Output companion APK path")
    args = ap.parse_args()
    build(args.work.resolve(), find_sdk(args.sdk), args.keystore.resolve(), args.out.resolve())


if __name__ == "__main__":
    main()

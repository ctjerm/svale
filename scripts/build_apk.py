#!/usr/bin/env python3
"""Build, 16 KB page-align, sign, and verify the Svale V3.2.1 Android APK.

Enforces:
  - Strictly ZERO Android permissions (`aapt2 dump permissions`)
  - Disabled Android backup & debugging (`allowBackup="false"`)
  - 16 KB ELF page-aligned native libraries (`zipalign -c -P 16 4`, `extractNativeLibs="false"`)
  - Uncompressed (`ZIP_STORED`) zero-copy mmap model assets (`.svlm`, `.svc2`, `.svm2`, `.svs2`)
"""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
from xml.etree import ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ANDROID = "http://schemas.android.com/apk/res/android"
A = "{" + ANDROID + "}"

# Stored uncompressed (ZIP_STORED) for zero-copy POSIX mmap & AssetManager.openFd().
UNCOMPRESSED_EXTS = (".svlm", ".svc1", ".svc2", ".svm1", ".svm2", ".svs2")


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
    if not bt_root.is_dir():
        raise FileNotFoundError(f"Missing build-tools under {sdk}")
    versions = sorted((p for p in bt_root.iterdir() if p.is_dir()), reverse=True)
    for v in versions:
        major = v.name.split(".")[0]
        if major.isdigit() and int(major) >= 35:
            return v
    raise FileNotFoundError(f"Android Build Tools >= 35.0.0 required (for zipalign -P 16) in {bt_root}")


def pick_android_jar(sdk: Path) -> Path:
    for api in ("android-35", "android-36"):
        jar = sdk / "platforms" / api / "android.jar"
        if jar.is_file():
            return jar
    raise FileNotFoundError(f"Android Platform 35 (or 36) android.jar not found under {sdk / 'platforms'}")


def validate_manifest(src: Path, dst: Path):
    ET.register_namespace("android", ANDROID)
    doc = ET.parse(src)
    root = doc.getroot()
    if any(el.tag.startswith("uses-permission") for el in root):
        raise ValueError("Svale APK must request strictly zero Android permissions")
    app = root.find("application")
    if app is None:
        raise ValueError("Missing <application> element in AndroidManifest.xml")
    if app.get(A + "allowBackup") != "false" or app.get(A + "debuggable") == "true":
        raise ValueError("Svale APK must disable backup and debugging")
    if app.get(A + "extractNativeLibs") != "false":
        raise ValueError("Svale APK must set android:extractNativeLibs=\"false\" for 16 KB alignment")
    doc.write(dst, encoding="utf-8", xml_declaration=True)


def stage_assets(dest: Path, models_dir: Path):
    dest.mkdir(parents=True, exist_ok=True)
    # 1. Copy base runtime assets tracked in git (dictionaries, orthography, emoji, credits)
    for item in (ROOT / "assets").iterdir():
        if item.is_file():
            shutil.copy2(item, dest / item.name)

    # 2. Copy V3 neural model binaries from --models-dir (from GitHub Release svale-v3-models.zip)
    rank_src = models_dir / "rank.svs2"
    if not rank_src.is_file():
        rank_src = models_dir / "model_v3" / "rank.svs2"
    required_models = [
        (models_dir / "conformer192_v3.svc2", "conformer192_v3.svc2"),
        (models_dir / "matcher_mini_v3.svm2", "matcher_mini_v3.svm2"),
        (models_dir / "gemma3_270m_v3_enda32k_q4q8.svlm", "gemma3_270m_v3_enda32k_q4q8.svlm"),
        (rank_src, "rank.svs2"),
    ]
    missing = [str(src) for src, _ in required_models if not src.is_file()]
    if missing:
        raise FileNotFoundError(
            "Missing required V3 model files. Extract svale-v3-models.zip into --models-dir:\n  "
            + "\n  ".join(missing)
        )
    for src, dst_name in required_models:
        shutil.copy2(src, dest / dst_name)


def ensure_keystore(key_path: Path, pass_file: Path) -> str:
    if key_path.is_file() and pass_file.is_file():
        return pass_file.read_text(encoding="utf-8").strip()
    key_path.parent.mkdir(parents=True, exist_ok=True)
    if not pass_file.is_file():
        pw = hashlib.sha256(os.urandom(32)).hexdigest()[:32]
        pass_file.write_text(pw, encoding="utf-8")
    else:
        pw = pass_file.read_text(encoding="utf-8").strip()
    if not key_path.is_file():
        keytool = find_jdk_tool("keytool")
        env = os.environ.copy()
        env["SVALE_KS_PASS"] = pw
        subprocess.run([
            keytool, "-genkeypair", "-keystore", str(key_path), "-storetype", "PKCS12",
            "-alias", "svale", "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000",
            "-dname", "CN=Svale Local Build", "-storepass:env", "SVALE_KS_PASS",
        ], check=True, env=env)
    return pw


def build(
    work: Path,
    models_dir: Path,
    libs_dir: Path,
    sdk: Path,
    key_path: Path,
    out_apk: Path,
    include_x86_64: bool = True,
):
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

    validate_manifest(ROOT / "AndroidManifest.xml", work / "AndroidManifest.xml")
    assets_dir = work / "assets"
    stage_assets(assets_dir, models_dir)

    # 1. Compile resources & link base APK (store V3 model assets uncompressed for zero-copy mmap)
    run("aapt2", "compile", "--dir", str(ROOT / "res"), "-o", "res.zip")
    link_args = [
        "link", "-I", str(jar), "--manifest", "AndroidManifest.xml",
        "-A", str(assets_dir), "--custom-package", "dk.svale.study",
        "--java", "gen", "-o", "base.apk", "res.zip",
    ]
    for ext in UNCOMPRESSED_EXTS:
        link_args.extend(["-0", ext])
    run("aapt2", *link_args)

    # 2. Compile Java 8 sources -> classes.dex (min API 29)
    sources = [str(f) for folder in (ROOT / "src", work / "gen") for f in sorted(folder.rglob("*.java"))]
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

    # 3. Pack classes.dex (deflated) + native 16 KB-aligned .so libraries (ZIP_STORED)
    abis = ["arm64-v8a", "x86_64"] if include_x86_64 else ["arm64-v8a"]
    expected_sos = ("libsvale_conformer_v2.so", "libsvale_matcher_mini.so", "libsvale_lm.so")
    with zipfile.ZipFile(work / "base.apk", "a") as zf:
        zf.write(work / "dex" / "classes.dex", "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
        for abi in abis:
            abi_dir = libs_dir / abi
            for so_name in expected_sos:
                so = abi_dir / so_name
                if not so.is_file():
                    raise FileNotFoundError(
                        f"Missing native library {so}. Run `python scripts/build_native.py` first."
                    )
                zf.write(so, f"lib/{abi}/{so.name}", compress_type=zipfile.ZIP_STORED)

    # 4. 16 KB page-align native libs & 4-byte align uncompressed assets (-P 16 4)
    run("zipalign", "-f", "-P", "16", "4", "base.apk", "aligned.apk")

    # 5. Sign APK (v2 + v3 scheme)
    pass_file = key_path.with_suffix(".p12.password")
    pw = ensure_keystore(key_path, pass_file)
    env = os.environ.copy()
    env["SVALE_KS_PASS"] = pw
    out_apk.parent.mkdir(parents=True, exist_ok=True)
    run(
        "apksigner", "sign", "--ks", str(key_path), "--ks-pass", "env:SVALE_KS_PASS",
        "--v4-signing-enabled", "false", "--out", str(out_apk), "aligned.apk", env=env,
    )

    # 6. Automated post-build verification
    run("apksigner", "verify", "--verbose", str(out_apk))
    run("zipalign", "-c", "-P", "16", "4", str(out_apk))
    aapt2 = str(tools / ("aapt2.exe" if os.name == "nt" else "aapt2"))
    perm_out = subprocess.check_output([aapt2, "dump", "permissions", str(out_apk)], text=True)
    print("Permissions:\n" + perm_out.strip(), flush=True)
    for line in perm_out.splitlines():
        if "uses-permission" in line:
            raise ValueError(f"APK must request zero permissions, found: {line}")

    with zipfile.ZipFile(out_apk, "r") as zf:
        for info in zf.infolist():
            if info.filename.endswith(UNCOMPRESSED_EXTS) or info.filename.endswith(".so"):
                if info.compress_type != zipfile.ZIP_STORED:
                    raise ValueError(f"Expected ZIP_STORED for {info.filename}, got {info.compress_type}")

    sha = hashlib.sha256(out_apk.read_bytes()).hexdigest()
    mb = out_apk.stat().st_size / (1024 * 1024)
    print(f"BUILT SVALE APK: {out_apk} ({mb:.2f} MiB) sha256={sha}", flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--models-dir", type=Path, default=ROOT / "models", help="Directory containing V3 model weights")
    ap.add_argument("--libs-dir", type=Path, default=ROOT / "build" / "native", help="Directory containing arm64-v8a/ and x86_64/ .so files")
    ap.add_argument("--sdk", type=Path, default=None, help="Android SDK path (defaults to ANDROID_HOME)")
    ap.add_argument("--keystore", "--key", dest="keystore", type=Path, default=ROOT / "build" / "svale-local.p12", help="PKCS12 signing keystore")
    ap.add_argument("--work", type=Path, default=ROOT / "build" / "apk_staging", help="Temporary staging directory")
    ap.add_argument("--out", type=Path, default=ROOT / "build" / "Svale-V3.2.1.apk", help="Output APK path")
    ap.add_argument("--arm64-only", action="store_true", help="Bundle arm64-v8a native libs only")
    args = ap.parse_args()
    sdk = find_sdk(args.sdk)
    build(
        args.work.resolve(),
        args.models_dir.resolve(),
        args.libs_dir.resolve(),
        sdk,
        args.keystore.resolve(),
        args.out.resolve(),
        include_x86_64=not args.arm64_only,
    )


if __name__ == "__main__":
    main()

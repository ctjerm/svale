#!/usr/bin/env python3
"""Compile Svale V3 native zero-STL C++17 SIMD JNI libraries for Android (arm64-v8a & x86_64).

Produces 16 KB ELF page-aligned shared libraries (`-Wl,-z,max-page-size=16384`) with
zero C++ STL runtime dependency (links only against Android libc.so and libm.so):
  - libsvale_conformer_v2.so  (Universal 29-key Conformer gesture encoder, SVC2)
  - libsvale_matcher_mini.so  (PathWordMatcher-Mini cross-attention scorer, SVM2)
  - libsvale_lm.so            (Gemma-3 KV-cached Q4/Q8 language model engine, SVLM)
"""
import argparse
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]

TARGETS = [
    ("conformer_v2.cpp", "libsvale_conformer_v2.so"),
    ("matcher_mini.cpp", "libsvale_matcher_mini.so"),
    ("svale_lm.cpp", "libsvale_lm.so"),
]


def host_prebuilt_tag() -> str:
    sys_name = platform.system().lower()
    if sys_name == "windows":
        return "windows-x86_64"
    if sys_name == "darwin":
        return "darwin-x86_64"
    return "linux-x86_64"


def find_ndk(explicit: Path | None, sdk: Path | None) -> Path:
    candidates: list[Path] = []
    if explicit:
        candidates.append(explicit)
    for var in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
        val = os.environ.get(var)
        if val:
            candidates.append(Path(val))
    sdk_root = sdk
    if sdk_root is None:
        for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
            val = os.environ.get(var)
            if val:
                sdk_root = Path(val)
                break
    if sdk_root is not None:
        ndk_dir = sdk_root / "ndk"
        if ndk_dir.is_dir():
            versions = sorted((p for p in ndk_dir.iterdir() if p.is_dir()), reverse=True)
            candidates.extend(versions)
    for cand in candidates:
        llvm_bin = cand / "toolchains" / "llvm" / "prebuilt" / host_prebuilt_tag() / "bin"
        if llvm_bin.is_dir():
            return cand
    raise FileNotFoundError(
        "Android NDK not found. Pass --ndk or set ANDROID_NDK_HOME / ANDROID_HOME."
    )


def verify_elf(readelf: Path, so_path: Path):
    out = subprocess.check_output([str(readelf), "-l", "-d", str(so_path)], text=True)
    load_lines = [ln for ln in out.splitlines() if ln.strip().startswith("LOAD")]
    if not load_lines:
        raise RuntimeError(f"No LOAD segments in {so_path}")
    for ln in load_lines:
        if not ln.strip().endswith("0x4000"):
            raise RuntimeError(f"Expected 16 KB (0x4000) ELF alignment in {so_path}: {ln}")
    if "libc++_shared.so" in out:
        raise RuntimeError(f"Unexpected C++ STL runtime dependency in {so_path}")


def build_abi(llvm_bin: Path, abi: str, out_dir: Path, api: int = 29):
    ext = ".cmd" if os.name == "nt" else ""
    if abi == "arm64-v8a":
        compiler = llvm_bin / f"aarch64-linux-android{api}-clang++{ext}"
        arch_flags = ["-march=armv8.2-a+dotprod"]
    elif abi == "x86_64":
        compiler = llvm_bin / f"x86_64-linux-android{api}-clang++{ext}"
        arch_flags = []
    else:
        raise ValueError(f"Unsupported ABI: {abi}")

    if not compiler.is_file():
        raise FileNotFoundError(f"NDK compiler not found: {compiler}")

    readelf = llvm_bin / ("llvm-readelf.exe" if os.name == "nt" else "llvm-readelf")
    abi_out = out_dir / abi
    abi_out.mkdir(parents=True, exist_ok=True)

    common_flags = [
        "-O3",
        "-std=c++17",
        "-fPIC",
        "-shared",
        "-DSVALE_WITH_JNI",
        "-fno-exceptions",
        "-fno-rtti",
        "-nostdlib++",
        "-Wl,-z,max-page-size=16384",
        "-Wl,-s",
    ]

    for src_name, so_name in TARGETS:
        src = ROOT / "native" / src_name
        dst = abi_out / so_name
        cmd = [str(compiler), *common_flags, *arch_flags, str(src), "-lm", "-o", str(dst)]
        print(f"[{abi}] {src_name} -> {so_name}", flush=True)
        subprocess.run(cmd, check=True)
        if readelf.is_file():
            verify_elf(readelf, dst)
        kb = dst.stat().st_size / 1024
        print(f"  OK ({kb:.1f} KiB, 16 KB aligned, zero STL)", flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--ndk", type=Path, default=None, help="Path to Android NDK directory")
    ap.add_argument("--sdk", type=Path, default=None, help="Path to Android SDK directory")
    ap.add_argument("--out", type=Path, default=ROOT / "build" / "native", help="Output libs directory")
    ap.add_argument("--abis", nargs="+", default=["arm64-v8a", "x86_64"], choices=["arm64-v8a", "x86_64"])
    ap.add_argument("--api", type=int, default=29, help="Minimum Android API level (default: 29)")
    args = ap.parse_args()

    ndk = find_ndk(args.ndk, args.sdk)
    llvm_bin = ndk / "toolchains" / "llvm" / "prebuilt" / host_prebuilt_tag() / "bin"
    print(f"Using Android NDK: {ndk}", flush=True)
    for abi in args.abis:
        build_abi(llvm_bin, abi, args.out.resolve(), api=args.api)


if __name__ == "__main__":
    main()

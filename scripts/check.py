#!/usr/bin/env python3
"""Compile and run Svale's Java verification suites (cross-platform).

Runs all pure-Java engine, lexicon, phrase, motion, personalization, meaning, study,
and V3 unit checks out of the box. Pass `--models-dir <dir>` (containing V3 model
weights and desktop native libraries) to also execute the full native V3 end-to-end suite.
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]

PURE_JAVA_SOURCES = [
    "Alignment.java",
    "Coefficients.java",
    "ConformerStroke.java",
    "ContextRanker.java",
    "Engine.java",
    "FastStroke.java",
    "FirstRanker.java",
    "Joint.java",
    "LabSession.java",
    "LiveReview.java",
    "Meaning.java",
    "Motion.java",
    "NextContext.java",
    "PathMatcher.java",
    "PhraseScore.java",
    "Phrases.java",
    "Recovery.java",
    "Review.java",
    "ReviewOptions.java",
    "SecondRead.java",
    "Sentence.java",
    "SetRanker.java",
    "ShortGesture.java",
    "SingleLetter.java",
    "SpellingSearch.java",
    "StrokeModel.java",
    "StudyData.java",
    "SvaleLM.java",
    "SwipeRank.java",
    "ThumbCalibration.java",
    "V2Engine.java",
    "V2Orthography.java",
    "V2Personal.java",
    "V2Prior.java",
    "WordIndex.java",
]

SUITES = [
    "dk.svale.ime.Checks",
    "dk.svale.ime.PhraseTest",
    "dk.svale.ime.PhraseScoreChecks",
    "dk.svale.ime.MotionChecks",
    "dk.svale.ime.PersonalChecks",
    "dk.svale.ime.MeaningChecks",
    "dk.svale.ime.SecondChecks",
    "dk.svale.ime.StudyChecks",
    "dk.svale.ime.Replay",
    "dk.svale.ime.V2EngineChecks",
]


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


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument(
        "--models-dir",
        type=Path,
        default=None,
        help="Optional directory with V3 model weights & desktop native libs for full V2EngineChecks",
    )
    ap.add_argument("--only", nargs="+", default=None, help="Run only specific suite short names (e.g. V2EngineChecks)")
    args = ap.parse_args()

    javac = find_jdk_tool("javac")
    java = find_jdk_tool("java")

    out_dir = ROOT / "build" / "test"
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    sources = [str(ROOT / "src" / "dk" / "svale" / "ime" / f) for f in PURE_JAVA_SOURCES]
    sources.extend(str(p) for p in sorted((ROOT / "tests").glob("*.java")))

    print(f"Compiling {len(sources)} Java files...", flush=True)
    subprocess.run(
        [javac, "--release", "8", "-Xlint:-options", "-encoding", "UTF-8", "-d", str(out_dir), *sources],
        cwd=ROOT,
        check=True,
    )

    models_dir = args.models_dir or (Path(os.environ["SVALE_MODELS_DIR"]) if os.environ.get("SVALE_MODELS_DIR") else None)
    selected = SUITES
    if args.only:
        wanted = set(args.only)
        selected = [s for s in SUITES if s in wanted or s.rsplit(".", 1)[-1] in wanted]
        if not selected:
            raise ValueError(f"No matching test suites for {args.only}")

    for suite in selected:
        print(f"\n=== {suite} ===", flush=True)
        cmd = [java, "-cp", str(out_dir), suite]
        if suite == "dk.svale.ime.V2EngineChecks" and models_dir is not None:
            cmd.append(str(models_dir.resolve()))
        subprocess.run(cmd, cwd=ROOT, check=True)

    print(f"\nALL {len(selected)} TEST SUITES PASSED.", flush=True)


if __name__ == "__main__":
    main()

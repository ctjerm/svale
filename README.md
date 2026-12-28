# Svale

**Svale** is an offline, zero-permission Android swipe keyboard (API 29+, Android 10–16) powered by on-device **Conformer + Gemma 3 Transformers** for fast English and Danish word and sentence autocorrection.

All gesture recognition, language modeling, next-word prediction, and retrospective sentence correction run 100% locally on your device using custom zero-STL C++17 SIMD kernels (ARM64 NEON + dotprod and x86_64).

## Highlights

- **Strictly zero Android permissions:** The keyboard APK (`dk.svale.v2`) requests **no** `INTERNET`, storage, contacts, or telemetry permissions, disables Android cloud backup, and never sends text off the phone. See [PRIVACY.md](PRIVACY.md).
- **Universal 29-key English & Danish V3 AI Engine:**
  - **Conformer-192 (`SVC2`):** Layout-agnostic 29-key (a–z + æ, ø, å) gesture encoder with tapered 120 Hz swipe trail and missing-initial-contact recovery.
  - **PathWordMatcher-Mini (`SVM2`):** Cross-attention candidate path scorer matching candidate spellings directly against the gesture trajectory.
  - **SvaleLM (`SVLM`):** On-device quantized Gemma 3 270M (pruned 32k EN+DA vocabulary, Q4_0/Q8_0, prefix KV-cached) for language-guided candidate search, next-word prediction, and Bayesian clause review.
  - **SetRanker (`SVS2`):** Cross-candidate attention fusion combining gesture, language, orthography, and personalization evidence.
- **Retrospective correction & smart retry:** Automatically fixes earlier ambiguous swipes using right-hand context (with instant one-tap undo) and suppresses rejected words when you delete and re-swipe.
- **Adaptive thumb calibration & privacy-bounded personalization:** Learns per-layout thumb offsets and RAM-only session vocabulary while strictly isolating passwords, PINs, OTPs, and Incognito fields.
- **Modern Android keyboard UX:** Edge-to-edge navigation bar blending, Material You dynamic colors + AMOLED Black + borderless key themes, 3×4 numpad, one-handed docking, Spacebar cursor scrubbing, Backspace word-delete gesture, clipboard snippet pill & history, and unified **Emoji / GIF / Sticker** drawer (including on-device sticker creation and ZIP pack import).
- **Optional isolated GIF & Sticker companion (`companion/`):** `dk.svale.media` (~29 KiB) isolates `INTERNET` permission in a separate signature-verified companion app for KLIPY/GIPHY search while keeping Svale itself 100% zero-permission.

## Architecture

```
Finger Swipe (120 Hz)
        │
        ▼
ThumbCalibration ──► Conformer-192 (SVC2, C++ NEON) ──► Lexicon Trie Search
                                                               │
        ┌──────────────────────┬───────────────────────────────┤
        ▼                      ▼                               ▼
PathWordMatcher-Mini     SvaleLM (Gemma 3 270M,          V2Personal &
  (SVM2, C++ NEON)         Q4/Q8 KV-Cached)            V2Orthography
        │                      │                               │
        └──────────────────────┼───────────────────────────────┘
                               ▼
                     SetRanker Fusion (SVS2)
                               │
              ┌────────────────┴────────────────┐
              ▼                                 ▼
     Immediate Insertion              Top-3 Suggestion Bar
              │
              ▼
   Retrospective Lookahead & Clause Review (Confidence-Gated + Undo)
```

## Installing from Releases

Download the pre-built APKs from the GitHub Releases page:

1. **`Svale-V3.2.1.apk`** — Complete offline keyboard with bundled V3 neural models and 16 KB page-aligned native libraries (Android 10+ / API 29+).
2. **`Svale-Media-1.0.0.apk`** *(optional)* — Companion app for online GIF and sticker search (must be signed with the same key as Svale).

Verify checksums against `SHA256SUMS.txt` before installing.

## Building from Source

### Prerequisites

- **JDK 17 or 21** (`javac`, `java`, `keytool` on `PATH` or via `JAVA_HOME`)
- **Python 3.10+**
- **Android SDK** (`ANDROID_HOME` set) with:
  - Platform `android-35` (or `android-36`)
  - Build Tools `35.0.0` (or newer, for 16 KB `zipalign -P 16`)
  - **Android NDK** (`ANDROID_NDK_HOME` or installed under `$ANDROID_HOME/ndk/`)
- **V3 Model Pack (`svale-v3-models.zip`)** from the GitHub Release, extracted into `./models/`:
  - `conformer192_v3.svc2`
  - `matcher_mini_v3.svm2`
  - `gemma3_270m_v3_enda32k_q4q8.svlm`
  - `rank.svs2`

### 1. Build 16 KB Page-Aligned Native Libraries

```sh
python scripts/build_native.py
```

Outputs `build/native/arm64-v8a/*.so` and `build/native/x86_64/*.so` and verifies 16 KB ELF segment alignment (`0x4000`) and zero `libc++_shared.so` dependency.

### 2. Build & Verify the Svale APK

```sh
python scripts/build_apk.py --models-dir models
```

On first run, this creates a local PKCS12 signing key at `build/svale-local.p12` (or pass `--keystore path/to/your.p12`). The script compiles resources, links uncompressed zero-copy mmap model assets, builds `classes.dex`, 16 KB-aligns the APK, signs with APK Signature Scheme v3, and automatically verifies:
- `apksigner verify --verbose`
- `zipalign -c -P 16 4`
- `aapt2 dump permissions` == **0 permissions**
- `ZIP_STORED` storage for all `.svlm`, `.svc2`, `.svm2`, `.svs2`, and `.so` entries

### 3. Build the Optional Svale Media Companion APK

Sign with the **same keystore** as Svale so signature-level IPC verification passes:

```sh
python companion/build_companion_apk.py --keystore build/svale-local.p12
```

## Running Tests

Run the full Java verification suite from the repository root:

```sh
python scripts/check.py
```

To also execute the full native V3 end-to-end tests (`V2EngineChecks`) using desktop native libraries and V3 model weights:

```sh
python scripts/check.py --models-dir /path/to/models-and-desktop-libs
```

## Repository Layout

```
├── AndroidManifest.xml      # Zero-permission V3.2.1 IME manifest
├── src/dk/svale/ime/        # Android IME, UI panels, V3 engine & personalization
├── res/                     # Vector drawables, Material themes, IME metadata
├── native/                  # Zero-STL C++17 SIMD inference engines (NEON / AVX2)
├── assets/                  # Lexicons, orthography, compact readers, emoji & credits
├── companion/               # Optional INTERNET-only Svale Media companion app
├── scripts/                 # Cross-platform native, APK, and test runners
├── tests/                   # Automated verification suites & fixtures
├── LICENSE                  # Apache License 2.0
├── NOTICE                   # Third-party attributions & Gemma Terms of Use notice
└── PRIVACY.md               # Privacy & permission boundary specification
```

## License & Third-Party Notices

- **Source code & native C++ inference engines:** Licensed under the [Apache License, Version 2.0](LICENSE).
- **Pre-trained language model (`SvaleLM`):** Derived from Google's Gemma 3 270M. **Gemma is provided under and subject to the Gemma Terms of Use found at [ai.google.dev/gemma/terms](https://ai.google.dev/gemma/terms).** Gemma is a trademark of Google LLC.
- **Language data, lexicons & gesture datasets:** Derived from FUTO donated swipe data (MIT), wordfreq & Tatoeba (CC BY-SA 4.0 / CC BY 2.0 FR / CC0), Google BERT & DistilBERT (Apache 2.0), and Unicode Emoji 16.0 (Unicode License v3).

See [NOTICE](NOTICE) and [assets/credits.txt](assets/credits.txt) for complete license texts, modification disclosures, and upstream attributions.

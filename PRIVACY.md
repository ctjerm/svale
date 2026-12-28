# Privacy Architecture

Svale is built as a **strictly offline, zero-permission Android keyboard**.

## Permission Guarantee

| Package | Purpose | Android Permissions | Backup | Cleartext HTTP |
| --- | --- | --- | --- | --- |
| `dk.svale.v2` (**Svale**) | Keyboard IME & on-device AI engine | **None (0 permissions)** | Disabled (`allowBackup="false"`) | Disabled |
| `dk.svale.media` (**Svale Media**, optional) | Isolated GIF & sticker search proxy | `android.permission.INTERNET` only | Disabled (`allowBackup="false"`) | Disabled (HTTPS only) |

Verify directly on any built APK with Android's `aapt2`:

```sh
aapt2 dump permissions Svale-V3.2.1.apk
aapt2 dump permissions Svale-Media-1.0.0.apk
```

`AndroidManifest.xml` includes `<queries><package android:name="dk.svale.media"/></queries>` so Android 11+ allows Svale to detect whether the optional companion app is installed. `<queries>` is a package-visibility declaration, not a permission, and grants zero network, storage, or device access.

## How Svale Handles Text

- **100% on-device inference:** Conformer-192 gesture decoding, PathWordMatcher-Mini rescoring, Gemma-3 270M language modeling (`SvaleLM`), SetRanker candidate fusion, and retrospective clause review execute locally on CPU via zero-STL C++17 native libraries. No keystrokes, swipes, context windows, or crash telemetry ever leave the device.
- **Short in-memory working window:** During normal typing, Svale reads at most 128 UTF-16 characters before the cursor to score gestures and context. Undo and phrase-review buffers live strictly in RAM, expire after 45 seconds of inactivity, and are cleared when the input connection closes.
- **RAM-only session vocabulary:** Recently typed words can assist recognition within the active session (15-minute TTL) and are never written to disk.
- **Explicit local storage only:** Only settings, manually added personal words, clipboard pins/history you keep, optional thumb calibration offsets, and explicitly opted-in learning preferences persist in private app storage (excluded from Android cloud backup).

## Strict Confidential-Field Isolation

Svale inspects Android `EditorInfo` input types and flags on every field focus:

- **Passwords, PINs, OTPs, and Chrome Incognito (`IME_FLAG_NO_PERSONALIZED_LEARNING`):**
  - Disables all personalization, session memory, personal words, swipe-shape profiles, thumb calibration writes, and learning.
  - Password and PIN fields use literal taps only, with suggestions, gesture trails, and retrospective edits disabled.
  - Switching into a private or incognito field immediately clears the cached LM prefix state (`V2Engine.resetPrivate()`).
- **Email fields:** Literal tap mode by default.
- **Browser address bars (`TYPE_TEXT_VARIATION_URI`):** Allows read-only swiping and tap completions while disabling automatic learning, retroactive rewrites, and personal-word writes.

## Optional Svale Media Companion Boundary

If you choose to install `Svale-Media-1.0.0.apk` for GIF and sticker search:

1. **Signature-verified IPC:** `MediaProvider` verifies the caller's signing certificate SHA-256 (`SigningInfo`) against its own signature before answering any query. Unrelated apps cannot query it.
2. **Scoped queries only:** Svale sends only the explicit search keyword you type inside the GIF/Sticker drawer (never editor text, surrounding sentences, or app names).
3. **No hidden network access:** Without installing Svale Media, the GIF tab stays offline and Svale remains physically incapable of opening a network socket.

# Android fork development status

The Android fork adds remote caption/video editing, track and ripple operations,
caption styling, font management, viewport and overlay controls, keyframes and
wave effects, persistent edit history, and verified delta APK updates.

## 0.2.45 diagnostic status

The Android ARM64 diagnostic build compiled, was signed and deployed successfully.
The selected-range recognition API can optionally return a timing-only diagnostic
trace: decoded samples, actual model, voice-activity detection spans, raw Whisper
timestamps, speech-reel mapping, and final timeline timestamps.
A Korean sample recognized using Whisper large-v3-turbo-q5_0 returned fixed
two-second intervals at the raw Whisper stage. Silero VAD returned zero spans.
Timeline mapping preserved the original timing; the root cause remains unresolved.
Do not infer accurate caption timing from that result or apply it without review.

The publisher prunes obsolete unreferenced patch files after manifest verification.
Cleanup regression checks passed; the next real publication with automatic pruning
has not yet been tested. Private content-production notes, local handoff histories,
host-specific configuration and build artifacts remain outside this public snapshot.

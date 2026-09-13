# Offline recognizer working rules

Before changing this directory, read `ARCHITECTURE.md` and the latest entries in `CHANGELOG.md`.

- This directory is the lightweight algorithm laboratory. Do not change Android application sources, app versions, signing, packaging, or GitHub releases unless the user explicitly requests that separately.
- Keep the recognizer executable without Android, ML Kit, or a device. New heavy dependencies require an explicit reason in the change log.
- Start with named smoke cases. Do not run the full historical dataset unless the user asks for it or a broad regression is necessary.
- Preserve structured JSON fields when possible. Document any output-schema change in both `ARCHITECTURE.md` and `CHANGELOG.md`.
- Every algorithm change must append a `CHANGELOG.md` entry containing: requirement, files changed, algorithm/threshold changes, samples run, before/after result, known risks, and Android synchronization impact.
- Store generated results below `outputs/offline-recognizer/`; do not put generated overlays into this source directory.
- When reporting algorithm work, summarize the requirement, files and thresholds changed, samples run, before/after results, known risks, and Android synchronization impact.

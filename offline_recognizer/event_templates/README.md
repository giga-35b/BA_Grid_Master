# Event template library

This directory contains the local, reviewable template database used to develop event-aware recognition before it is ported to the Android app.

- `library.json` is the generated database consumed by local tooling.
- `sources/<event>/collection.json` records Wiki provenance and download hashes.
- `sources/<event>/raw/*.png` contains the original third-party artwork and is intentionally Git-ignored.
- `review_gallery/*.png` contains the 35 generated, consecutively sortable human-review images.
- `tools/build_event_template_library.mjs` rebuilds and validates `library.json`.
- `tools/render_event_template_review.py` rebuilds the review gallery.

## Stable mappings

Event IDs follow first implementation order: SCHALE Settlement (`总决算`) is `0`, Descent of the Five Senses (`五尘来降`) is `1`, Secret Midnight Party (`千年睡衣`) is `2`, A Flower Blooms Among The Hundred (`百花缭乱泳装`) is `3`, and Dive into OCEAN (`潜水部`) is `4`.

Item indices are stable across every event:

1. `2x1`
2. `3x1`
3. `4x1`
4. `2x2`
5. `3x2`
6. `4x2`
7. `3x3`

The canonical size always writes the longer side first. `nativeGrid` and `initialOrientation` preserve the source PNG orientation. For example, a canonical `3x1` item may have a native `1x3` vertical canvas.

## Rebuild

```powershell
node tools/build_event_template_library.mjs
python tools/render_event_template_review.py
```

The build fails if an event is missing one of the seven sizes, duplicates a size, has a canvas inconsistent with its declared shape, lacks an alpha channel, or no longer matches its recorded SHA-256.

## Local matching audit

After an App parity run has produced `results.json`, run:

```powershell
python -m offline_recognizer.event_template_match path\to\results.json --out path\to\audit
```

The matcher compares only the unique same-size item from each event, confirms an event only from at least two visible cards, and never lets a Finish card vote. Once an event is confirmed, a Finish card may be associated with the event's unique same-size source image as an explicit inference. The audit writes `event-template-match.json` and one flat `annotated` directory; it does not modify App parity observations.
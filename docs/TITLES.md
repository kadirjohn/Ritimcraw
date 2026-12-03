# Ritimcraw — Titles (WP 5.1–5.4, TalkBack WP 13.5)

Plan: `FEATURE_EXPANSION_PLAN.md` F2, D4. Kotlin paths are relative to
`app/src/main/java/com/ritim/ritimcraw/`. Captions (subtitle cues on video clips)
are a separate feature and are not covered here.

## 1. Model (WP 5.1)

- **Title clip** = a `ClipKind.TEXT` clip with `sourceId == null`, on the
  project's TEXT track. There is at most one TEXT track (`MAX_TEXT_TRACKS = 1`).
- Lane: the Titles lane is drawn **above** the video lanes, because titles
  composite over every video layer (`TimelineTracks.rows`). The TEXT track does
  not exist until the first title is added.
- Length is **free**: `StillClips.isFreeLength` covers titles too, so both edges
  can trim and extend.
- `data/timeline/TitleStyle.kt`: font (`inter` bundled, `serif`/`mono` system),
  weight 100–900, italic, `sizeFraction` of canvas height (default 0.08), colour,
  letter spacing, line height, alignment, `maxWidthFraction`, `position`
  (normalised centre), and optional stroke, shadow and box.
- `data/timeline/TitleAnimation.kt`: enter and exit `AnimSpec` chosen from 11
  types: none, fade, blur, letter-by-letter, typewriter, slide ×4, scale up/down.
- `TitleStyleWire` / `TitleAnimationWire` omit defaults (untouched clips stay
  byte-identical) and keep unknown keys.
- `data/timeline/TitleAnimator.kt` computes visibility as `v = min(enter, exit)`,
  each side eased from `(k + 0.5) / dur`. Letter-by-letter applies the
  **per-letter delay** (`staggerFrames`) per grapheme. Typewriter reveals graphemes
  and can show a 2 Hz caret.

## 2. Layout and raster (WP 5.2)

- `data/timeline/TitleLayout.kt`: the tight block size and grapheme boxes, with
  graphemes as UAX #29 clusters. Both consumers use this one layout.
- `export/TitleLayoutEngine.kt`: platform text layout.
  - `textSize = sizeFraction × canvasH`; wrap width = `maxWidthFraction × canvasW`.
  - Inter Variable (`res/font/inter_variable.ttf`, OFL) uses the `wght` axis.
    Italic is a synthetic skew.
  - Missing glyphs fall back to system fonts.
- `export/TitleRasterizer.kt`: premultiplied sRGB RGBA8 sprites (glyphs + a
  separate box plate) and per-grapheme tiles.

## 3. Render (WP 5.3)

- `data/timeline/TitleFrames.kt` is the **one** place that decides per-frame title
  state. Export (`export/TitleGraphicsSource.kt`) and preview
  (`ui/timeline/TitleOverlay.kt`) both call it.
- Export: sprites → `NativeGraphicsOverStage` → `core/.../GraphicsOver.h`.
  - Titles are composited over the **delivery** signal, after the output
    transform, in display light.
  - Graphics white is BT.2408 (203 nits) for PQ and HLG.
  - Titles are not graded.
- A title that fails layout or raster is skipped (logged once); the frame still
  exports.
- Preview: draws the same canvas-sized sprite in Compose. Blur uses
  `RenderEffect`. While a new sprite rasterizes, the old one keeps drawing.

## 4. UI (WP 5.4, WP 13.5)

- **Add > Title**: `TitleSheetModel.addTitleEdit` adds a 3 s title at the playhead
  (after the last title if the playhead is occupied). It creates the TEXT track in
  the same undo step when needed.
- `ui/timeline/TitleSheet.kt` + `TitleSheetModel.kt`:
  - Edits are applied live as a merged history step; one visit = one undo step.
  - Font families: Inter, serif, mono.
  - **10-colour palette** (white, black, yellow, orange, red, pink, purple, blue,
    cyan, green). The box colour keeps its own alpha.
  - Animation duration 0.5 s default, 3 s max. "Delay" = per-letter delay,
    0–10 frames.
  - Slide distance is not editable in the sheet; it is carried through.
- Preview drag/pinch moves and resizes the title (`applyGesture`). Minimum size is
  1 % of canvas height, and the title stays on the canvas.
- TalkBack: the preview title node has **six custom actions**: move left, right,
  up and down (5 % of the canvas each) and larger/smaller (×1.1). Each action is
  one style edit.

## 5. Limits

- No rotation in GraphicsOver v1. One TEXT track.
- Titles are not drawn on stills (see `STILLS.md`).
- Pixel parity between the preview overlay and export (edge colour space, blur
  kernel) is checked on device only.

## 6. Verify on device

- [ ] Every animation type: preview frame vs exported frame (position, timing,
      letter delay, typewriter caret).
- [ ] HDR export (HLG, PQ): white title text sits at reference white, not peak.
- [ ] Emoji and non-Latin text fall back without tofu. Grapheme animation keeps
      clusters together.
- [ ] Trimming and extending a title's edges works past any "source" length.
- [ ] The six TalkBack actions on the preview title each create one undo step.

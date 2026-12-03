# Ritimcraw — Time remap (WP 4.1–4.6)

Plan: `FEATURE_EXPANSION_PLAN.md` F3, D5/D6/D16. Kotlin paths are relative to
`app/src/main/java/com/ritim/ritimcraw/`.

## 1. Model (WP 4.1)

`data/timeline/ClipTimeMap.kt`. The clip carries an opaque `timeMap` value, read
and written by `ClipTimeMapWire`.

- `ClipTimeMap(segments, reverse, frameInterp, audio, version)`.
- Segments are measured in **timeline** frames:
  - `Constant(d, speed > 0)`
  - `Ramp(d, from, to, LINEAR|SMOOTH, phaseStart, phaseEnd)`: the phase window
    keeps a split piece on the parent curve.
  - `Freeze(d)`
- `FrameInterp`:
  - NEAREST (default): works on both render paths.
  - BLEND: weighted mix of two neighbouring frames, **LAYERED only**; it selects
    the LAYERED path.
- `AudioRetime`: PRESERVE_PITCH (default), VARISPEED or MUTE.
- A retimed clip is the one case where `sourceRange.duration ≠
  timelineRange.duration` (D16). A clip with no map is unchanged everywhere.

## 2. Math

`data/timeline/TimeMapMath.kt`

- Closed-form consumed source s(t) per segment, with precomputed segment sums, so
  there is no drift over long clips. SMOOTH = smoothstep speed.
- Output frame k is sampled at its centre: forward `pos = s(k+0.5) - 0.5`,
  reverse `pos = (L - s(k+0.5)) - 0.5`. At speed 1 this gives exactly k (identity,
  bit for bit).
- Edge extension (used by transition handles): outside `[0, D]`, s continues at
  the edge speed. A freeze edge stays at 0.
- `ClipTimeSampler` (same file) converts positions to source frame indices
  through `SourceGridMap`.

## 3. Edit rules (WP 4.2)

`data/timeline/RetimeOps.kt`, called by `TimelineOps` only for clips that have a
map.

- **Speed change** keeps the consumed source L. The new duration is
  `D' = t'(L)`, rounded **down** to a whole frame. With ripple, the following
  clips move; without ripple, the duration is clamped to the gap.
- **Trim** cuts the segment list. A reversed clip swaps its source edges.
- **Split** cuts the segment list at t. The two pieces' frames together equal the
  unsplit clip's frames.
- **Freeze frame at the playhead** inserts a `Freeze` segment and ripples the rest.
- **Linked audio** gets the same map and the same edits. Detached audio is
  independent.

## 4. Audio (WP 4.3)

`data/timeline/RetimeAudio.kt`, `RetimeAudioCache.kt`

- Retimed audio is rendered **once, offline**, onto the clip's timeline axis:
  - `<project>/cache/retime/<key>.f32` (+ `.json` header), written by temp +
    rename.
  - The key hashes the source, the window, the map (with transition handles), the
    grid, the mode and the format. Any edit changes the key.
  - Entries unused for 30 days are deleted (`RetimeCacheCleanup`).
- Preview and export read the same file.
- PRESERVE_PITCH uses Sonic (`third_party/sonic`, Apache-2.0) in 10 ms slices.
  VARISPEED uses the mixer's polyphase kernel.
- Freeze = silence with 5 ms fades. Reverse reads the source window backwards.

## 5. Reverse and frame blend (WP 4.4, 4.5)

- `export/DescendingFrameAccess.kt`: reverse playback of compressed (encoded)
  sources.
  - Keyframe index in presentation order.
  - One forward pass per GOP into a ring. A large GOP is decoded in several
    windows: O(gop²/window) frames — fine for export, slow for preview.
- Frame blend: `FrameSamples.Blend` pairs → `LayerCompositor.drawBlendPair`. It
  costs two layer decodes per frame (counted twice by `LayeredTierPolicy`).

## 6. UI (WP 4.6)

- `ui/timeline/SpeedSheet.kt` + `SpeedSheetModel.kt`.
  - **Constant** tab: presets and a log slider 0.1×–8×.
  - **Ramp** tab: presets (speed up, slow down, bullet), a curve view with
    draggable boundaries, and per-segment speeds.
  - Shared options: reverse, frame blend, audio mode, ripple.
  - Apply sends the map once (one undo step; there is no live preview). A draft
    that is 1× forward with default options writes **no** map.
- Toolbar: Speed and Freeze frame. Clip-body badges (`2×`, ramp, reverse, freeze)
  are in `TimelineSurface.kt`.

## 7. Limits

- Speed range 0.1×–8× in the sheet. The model allows any speed > 0.
- Frame blend is LAYERED-only (export and layered preview).
- Retime applies to video clips only. Stills and titles have no speed.

## 8. Verify on device

- [ ] A 0.25× and a 4× clip: duration, sync and audio pitch (PRESERVE_PITCH vs
      VARISPEED).
- [ ] Reverse of a long-GOP HEVC clip: export finishes, frames are in order, memory
      stays within the ring budget.
- [ ] Ramp with SMOOTH curve: no visible stutter at segment boundaries.
- [ ] Frame blend: preview and export match.
- [ ] Retime audio cache: first play renders, second play reads the cache; it is
      deleted after the 30-day window.

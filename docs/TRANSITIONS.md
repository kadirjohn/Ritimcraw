# Ritimcraw — Transitions (WP 2.1–2.4)

Plan: `FEATURE_EXPANSION_PLAN.md` F1, D7. Kotlin paths are relative to
`app/src/main/java/com/ritim/ritimcraw/`. Transitions always render on the
LAYERED path (`LAYERED_RENDER.md`).

## 1. Model and wire (WP 2.1)

`data/timeline/TimelineTransition.kt`

- `TimelineTransition(id, trackId, leftClipId?, rightClipId?, type, durationFrames,
  alignment, easing, params, audioCrossfade = true, freezeHandles = false, extras)`.
  - Both sides set = a cut transition.
  - One side null = an edge fade from or to black.
  - It lives in `TimelineProject.transitions`.
- `TransitionType`: 19 types in four families.
  - MIX: crossfade, dip-black, dip-white, additive, flash.
  - MASK: wipe ×4, iris open/close, luma-wipe.
  - MOTION: push ×4.
  - HEAVY: blur, whip-left/right.
  - Declaration order = native `TransitionKind` code; never reorder.
- `TransitionAlignment`: CENTER `[c-⌊d/2⌋, c+⌈d/2⌉)`, END_AT_CUT, START_AT_CUT.
- `EasingMath`: the **one** easing definition. Frame k of n has progress
  `apply(e, (k + 0.5) / n)`. Preview and export both call it.
- `TransitionWire`: default values are omitted. A row this build cannot read
  fully is quarantined verbatim (never guessed at, never dropped). Unknown keys go
  to `extras`.

## 2. Integrity and handles

`data/timeline/TransitionIntegrity.kt`

- `TransitionGeometry.interval`: snaps clip edges with `roundToInt` (the render
  walk's rule). A cut whose clips no longer meet has no interval.
- `TransitionHandles`: the left clip plays past its out point and the right clip
  before its in point. Available handle = source frames beyond the used range;
  time-mapped clips divide it by their edge speed. Stills, frozen edges and
  unknown/offline facts count as UNLIMITED: integrity never shortens a
  transition because media is offline.
- `TransitionIntegrity.reconcile` runs inside `TimelineEdit.applyWithIntegrity`,
  so its changes land in the same undo step:
  - removes a cut whose clips no longer meet;
  - clamps the duration to the handles (unless `freezeHandles`);
  - prevents overlap with an earlier transition on the track;
  - removes transitions whose clip was deleted or moved.
  - Split moves the out-point transition to the right piece (`TimelineOps.split`).
- `freezeHandles = true`: missing handle frames hold the last available frame
  instead of shortening the transition.

## 3. Render (WP 2.2)

- Shaders: `app/src/main/cpp/gles/TransitionShaders.h`, drawn by
  `TimelineCompositor::drawTransition`.
- CPU twin: `data/timeline/TransitionRef.kt`.
- `TransitionParams`: softness 0.02, intensity 1.0, radius 0.025, blurLength
  0.35, `mixSpace` LINEAR or LOG, `lumaFromIncoming`, `invert`.

## 4. UI (WP 2.3, TalkBack WP 13.5)

- `ui/timeline/TransitionChips.kt`: bow-tie chips over each VIDEO lane, plus a
  faint marker on every bare cut. One Canvas draws them; each chip has a TalkBack
  node with open, ±1 frame and remove actions.
- `ui/timeline/TransitionSheet.kt`:
  - Opened by a tap on a cut or chip, or by a long press on an open clip edge
    ("Fade in from black" / "Fade out to black").
  - Contains a type grid, a duration control (±1 frame, slider up to the handle
    limit), the family parameters and the freeze switch.
  - Every control commits at once as one history step.
- `ui/timeline/TransitionUi.kt`: pure hit-testing and the duration clamp.
  Default duration = `round(0.5 s × fps)`, at least 1 frame.

## 5. Audio crossfade (WP 2.4)

`data/timeline/TransitionAudio.kt`

- Applied once on the `AudioMixPlan`, which both preview and export consume.
- A cut uses an equal-power crossfade over `[start, end)`:
  `g_out = cos(πp/2)`, `g_in = sin(πp/2)`, with **linear** p (the visual easing is
  not applied to audio).
- Each side's audio extends into its handle. A missing handle reads as silence.
- An edge transition fades its one clip's audio.
- Only audio whose edge sits on the clip edge follows. Split edits (J/L cuts) are
  left alone.
- `audioCrossfade = false` turns this off per transition.

## 6. Limits

- Video tracks only. Clips must be adjacent on the same track (`ADJACENT_EPS`
  1e-6).
- One transition per clip edge: placing a new one replaces the old one.
- HEAVY types (blur, whip) cost more on the GPU; there is no separate budget.

## 7. Verify on device

- [ ] Every one of the 19 types looks the same in preview and export
      (`transitionParity` in the GPU parity suite).
- [ ] Short handles: the duration clamps; with freeze on, the edge frame holds.
- [ ] Audio crossfade has no level dip or click at the cut; J/L cut audio is
      unchanged.
- [ ] Chip TalkBack actions (open, ±1 frame, remove) work.
- [ ] Undo after a trim that removed or clamped a transition restores it in one
      step.

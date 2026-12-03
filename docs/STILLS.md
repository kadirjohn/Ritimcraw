# Ritimcraw — Still export and Ultra HDR (WP 9.1–9.4)

Plan: `FEATURE_EXPANSION_PLAN.md` F9, D11. This is the export of developed
stills. Image clips on the timeline are covered in `STILL_CLIPS.md`. Kotlin
paths are relative to `app/src/main/java/com/ritim/ritimcraw/`.

## 1. One working frame, two renditions (WP 9.1)

`export/StillRenditionService.kt`

- A source gives **one** 16-bit working frame (DWG/DI codes) plus the arguments
  of its project stage. Both renditions come from that same frame:
  - SDR: `projectToDisplay` → display RGB888 (Rec.709 codes, sRGB-tagged primary).
  - HDR: `projectToHdr` → BT.2100 signal RGB (BT.2020, HLG or PQ), 16-bit.
- Sources:
  - `LibraryStillSource`: a library clip frame. It uses the clip chain without its
    output, then the clip's own output as the stage output. Crop and straighten
    are applied to the working frame. Orientation is passed as EXIF; the pixels
    are not rotated.
  - `TimelineStillSource`: an output frame of a timeline, through
    `TimelineMp4Exporter.renderStillWorking`. The layered walk stops at the
    project stage (`StillStageCapture`). Every project takes the layered executor
    here.
- **Timeline stills have no titles or captions.** There is no delivery frame at
  the capture point, so GraphicsOver never runs.

## 2. Ultra HDR (WP 9.2)

`export/UltraHdrWriter.kt`

- Uses the platform JPEG/R encoder:
  `YuvImage(P010 HDR).compressToJpegR(YuvImage(I420 SDR), quality)`. The gain map
  metadata (ISO 21496-1 + XMP) is written by the platform.
- **API 35+ only.** There is no software fallback, and the format is hidden below
  API 35 (`PhotoExportUnavailable.NEEDS_ANDROID_15`).
- SDR primary: full-range BT.601 I420 with 2×2-averaged chroma. HDR: limited-range
  BT.2020 P010.
- **Odd sizes drop the last row/column** (`UltraHdrLayout.evenSize`). The minimum
  is 2×2.
- EXIF block: orientation, date + offset, `Software = "Ritimcraw"`. The file is
  written to `out.partial`, so a failure leaves no file.

## 3. Photo export sheet (WP 9.4)

- `export/PhotoExportModel.kt` (pure) and `ui/editor/PhotoExportSheet.kt`.

| Format | Writer | Notes |
| --- | --- | --- |
| JPEG | `StillExporter` → `SdrJpegWriter` | 8-bit SDR, quality 50–100 (default 95) |
| Ultra HDR | `StillExporter` → `UltraHdrWriter` | API 35+; HLG or PQ |
| AVIF | added by WP 9.3 (`AvifWriter`, trial-gated) | listed only when its probe passes; see code |
| PNG | existing `PhotoExporter` | **8-bit**; older photo job, no working frame |
| DNG | existing `DngExporter` | RAW, no options |
| Clean frame (stack) | `StackDngExporter` | hands over to its own sheet (`STACKING.md`) |

- Grade mode: the clip grade, or a separate neutral develop.
- A still job (`ExportJob.still`, `StillExportSettings` / `StillExportWire`) is
  snapshotted at enqueue. `Target` stays PHOTO.
- ML noise reduction is offered for JPEG and Ultra HDR only (`ML_NR.md`).

## 4. Limits

- **No timeline entry point.** `StillExporter` only serves library clips.
  `TimelineStillSource` exists, but no sheet calls it; `sourceFor` is where it
  will plug in. The timeline still path is used today only by the ML preview.
- PNG stays 8-bit. HDR stills need Ultra HDR (or AVIF once WP 9.3 lands).
- Orientation is EXIF only; viewers that ignore EXIF will show the frame rotated.

## 5. Verify on device

- [ ] Ultra HDR on an API 35+ device: the HDR rendition shows on an HDR display,
      the SDR fallback shows in a plain viewer, and the gain map metadata is
      present.
- [ ] HLG vs PQ Ultra HDR: highlights roll off the same way as the HDR movie export
      of the same clip.
- [ ] Odd-sized crop: the last row/column is dropped with no colour shift.
- [ ] Portrait clip: the EXIF orientation is correct in the Gallery.
- [ ] JPEG at quality 50 / 95 / 100: file size and visible artefacts.

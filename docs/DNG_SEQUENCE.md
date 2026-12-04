# Ritimcraw — DNG / CinemaDNG sequences (WP 7.1–7.6)

Plan: `FEATURE_EXPANSION_PLAN.md` Faz 7, D9. Earlier decision notes:
`DNG_SOURCE_PLAN.md`. Kotlin paths are relative to
`app/src/main/java/com/ritim/ritimcraw/`.

## 1. Native side

- **Backend split (WP 7.1).** `core/include/rawedit/SourceBackend.h`:
  `rawedit::Source` serves frames through a `SourceBackend`. MCRAW is one backend;
  `DngSequenceBackend` (`core/src/DngSequenceBackend.cpp`) serves a numbered
  sequence of single-frame DNGs. Missing slots follow the gap policy:
  `slotToFile = -1` → HOLD or BLACK.
- **Reader (WP 7.2).** `core/include/rawedit/DngReader.h`:
  - Supported: CFA (32803, 2×2 RGB), 8–16 bit, compression 1 (uncompressed) and 7
    (lossless JPEG via `core/include/rawedit/Lj92.h`), strips or tiles. Tiles
    decode in parallel.
  - LinearRaw and every other compression fail as `Unsupported`, with a message
    that names them.
  - OpcodeLists are **not applied**; a warning is attached to the frame.
  - `DngTimeTags`: TimeCodes 51043 (raw SMPTE bytes), FrameRate 51044 (rational),
    ReelName 51081.
  - The colour tags feed `DCP.md`.
- **Prefetch (WP 7.4).** `core/include/rawedit/DngPrefetcher.h`:
  - Two IO threads read whole frame files ahead, in the playback direction.
  - Decoding stays on the engine thread (`readDngCfaFromMemory`).
  - Byte budget: `min(256 MB, maxMemory / 4)`.
  - A small step backwards flips the direction (reverse play). Anything else is a
    seek and clears the ring.
  - `DngIoStats` → `engine/DngPlayback.kt`: `DngPlaybackAdvisor` compares sustained
    IO (2 threads × bytes / time) with `avgFileBytes × fps`. If IO is too slow, the
    tier drops one step and a proxy is suggested.

## 2. Index (WP 7.3)

`data/DngSequenceIndex.kt`. File: `sources/<sourceId>/dngseq.idx`.

- Binary, big-endian, magic `RCDQ`, version 1, CRC32 at the end. It stores:
  - the SAF tree URI;
  - the paired WAV doc id;
  - frame count and fps as an exact fraction (`DngFps`: 23.976 = 24000/1001);
  - shape: size, CFA, compression, bits;
  - the first frame's timecode and the gap policy;
  - 28 bytes per frame: number, doc id offset, size, mtime;
  - a doc-id string pool.
- About 0.9 MB per 10 000 frames.
- A corrupt file throws, and the folder is re-indexed.
- `GapPolicy`: HOLD, BLACK, or SKIP (present frames played back to back).
- `fps`: from the FrameRate tag; otherwise the user picks from 23.976, **24
  (default)**, 25, 29.97 or 30.
- Indexer: `engine/DngSequenceIndexer.kt`.
  - One child-documents query lists the folder; the pure model groups the names.
  - The first, middle and last frames are probed and must share one shape.
- The source's URI **is** the index file. `engine/DngClipOpener.kt`: every
  fd-based open path (editor, sessions, MP4 and CinemaDNG export, proxies,
  thumbnails, metadata) opens the index fd. The JNI bridge recognises the magic
  and asks the frame-file provider (`engine/DngSequenceFdProvider.kt`) for frames.

## 3. Timecode, WAV, import (WP 7.5, 7.6)

- `engine/DngTimecode.kt`: SMPTE 12M BCD decode (drop-frame bit) and the WAV
  header reader (RIFF / RF64 / BW64).
- `data/DngSequenceMeta.kt` (`sources/<id>/dngseq.meta`) holds:
  - the paired WAV (an AUDIO source) and its sync
    `offset = t_audio − t_video`;
  - `wavFromBwf`;
  - ReelName;
  - the background scan result (`badFrames`).
  - It is kept out of `project.json`.
- `ui/library/DngSequenceImport.kt`, from the Library toolbar or the media panel's
  Folder tab:
  1. pick a folder;
  2. group and probe the sequences;
  3. show a list (an unsupported compression is shown but cannot be imported);
  4. ask fps (only when there is no tag) and the gap policy;
  5. write the index, and import the paired WAV with its offset;
  6. run a cancellable full-frame check. The clip is usable before the check
     finishes.

## 4. Limits

- CFA only. No LinearRaw, no Deflate / lossy JPEG / JPEG XL, no OpcodeLists, no
  BigTIFF.
- With no BWF or timecode, the WAV offset is 0 and the UI shows a "verify sync"
  hint.
- Playback speed depends on storage IO. Large uncompressed sequences on slow SAF
  providers drop a tier and suggest a proxy.

## 5. Verify on device

- [ ] Import a real CinemaDNG folder (LJ92 and uncompressed) of more than 1000
      frames: index time, list values, fps from the tag.
- [ ] Gaps: HOLD, BLACK and SKIP each give the expected frame count and frames.
- [ ] Playback: prefetch counters, the tier drop and the proxy suggestion on slow
      storage. Reverse scrub is smooth.
- [ ] BWF WAV pairing: audio is in sync with the frame timecode. A plain WAV
      shows the sync hint.
- [ ] Revoke the folder grant or move a file: the clip goes offline cleanly; a
      corrupt index re-indexes.

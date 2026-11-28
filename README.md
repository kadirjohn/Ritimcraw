<p align="center">
  <img src="docs/branding/icon/ritimcraw_icon_color.svg" alt="Ritimcraw app icon" width="112">
</p>

<h1 align="center">Ritimcraw</h1>

<p align="center">MotionCam RAW editing, color grading, and 10-bit HDR export on Android.</p>

<p align="center">
  <a href="https://github.com/kadirjohn/Ritimcraw/releases">Download for Android</a> ·
  <a href="https://github.com/kadirjohn/Ritimcraw/issues">Report an issue</a>
</p>

## Highlights

- **Native MotionCam RAW support.** Open `.mcraw` clips directly and adjust exposure, white balance, and highlight recovery from the original RAW footage. Compatible MP4 and MOV clips are supported too.
- **RAW noise reduction.** Reduce grain and color noise with separate luma and chroma controls. Motion-aware temporal noise reduction uses neighboring frames to clean up dark footage.
- **GPU-accelerated MP4 export.** Use the GPU to render individual clips on compatible devices and export settings.
- **10-bit HDR.** Export HEVC video in **HLG** or **HDR10 (PQ)** on compatible devices, or choose SDR for easier sharing.
- **Color grading and stabilization.** Build a grade with nodes, color wheels, curves, and `.cube` LUTs. Smooth handheld footage with image-based stabilization.
- **Timeline, proxies, and RAW delivery.** Trim and arrange clips, add captions, and use lightweight proxy files for editing. Export single DNG frames or CinemaDNG sequences to continue working in another editor.

## Get started

You’ll need an **ARM64 device running Android 14 or later**. Ritimcraw is available in English and Turkish.

1. Open [GitHub Releases](https://github.com/kadirjohn/Ritimcraw/releases), download the APK under **Assets**, and open it on your device. Android may ask you to allow installs from the app that opened the file.
2. In **Library**, tap **Import** and select a clip. Use **Import from folder** to browse multiple clips at once.
3. Open your clip, make your edits, and tap **Export**. Follow the job and open the finished file in **Exports**.

For an easy-to-share first export, choose **MP4**, **H.264**, and **SDR**.

## Feedback

When reporting a problem, include your phone model, Android version, clip format, and the steps that reproduce it. [Open a GitHub issue](https://github.com/kadirjohn/Ritimcraw/issues).

See [LICENSE](LICENSE) and [NOTICE](NOTICE) for licensing and third-party credits.

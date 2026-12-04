# Ritimcraw — Özellik Genişletme Planı (F1–F11)

**Taban dal:** `timeline-new-refresh` @ `6ac8a170` (timeline yenilemesi tamam, main'e henüz alınmadı)
**Yeni dal:** `feature-expansion` (bu taban üzerinden açılır; işçiler bu daldan ayrılır, yalnız bu dala merge edilir; main'e dokunulmaz)
**Girdiler:** sahibin özellik listesi, web araştırma raporu (`docs/FEATURE_EXPANSION_RESEARCH.md`, 3 Aralık 2026), kod incelemesi (bu belgedeki dosya/sınıf adları dalın gerçek kodundan alındı)
**Durum:** PLAN. Kod yok.
**Kapsam kuralı:** Bu belgede ve tüm çıktılarında yalnız **Ritimcraw** adı geçer.

---

## 0. Çalışma kuralları

| Konu | Kural |
| --- | --- |
| Dal akışı | Tüm iş `feature-expansion` dalına birleşir. Her WP tek atomik commit + `--no-ff` merge. Push yok. |
| Testler | Sahip kararı: **WP başına 1–3 kritik test**, kısa belge, hızlı implementasyon. Tam test turunu sahip sonda yapar. |
| Cihaz | Kod bitene kadar cihaz testi yok. Cihaza bağlı her karar **çalışma anında sondalanır** (probe → sonuç önbelleği → dürüst fallback). Böylece kod cihaz ölçümü beklemeden yazılır, cihaz turu §9'daki listeyle sonda yapılır. |
| Kapılar | Çakışmalı merge'de ve faz sonunda: `JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/Users/kc4ca/Library/Android/sdk ./gradlew --offline :app:assembleDebug :app:testDebugUnitTest --rerun` → 0 fail. C++ değişen WP'de ayrıca `JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash tools/build-desktop.sh` → hepsi SUCCESS. |
| Bit-özdeşlik | Yeni özellik **kullanmayan** proje ve export'lar bugünkü baytları üretir. Yeni yollar yalnız yeni alanlar doluyken devreye girer (D2). |
| Önizleme = export | Her yeni piksel işlemi tek tanımdan (aynı parametre, aynı örnekleme, aynı zaman fonksiyonu) iki yürütücüye gider. GL yolunun CPU referans ikizi vardır ve küçük karelerde testle kilitlenir (mevcut `CanvasCompositor` ↔ `CANVAS_TRANSFORM` deseni). |
| İleri uyum | Yeni proje alanları `JsonValue?` + tipli okuyucu desenindedir (`ClipTransformWire` gibi). Eski build bilmediği alanı `extras` içinde aynen geri yazar (D17 kuralı korunur). |
| Commit | Yazar `kadirjohn <kc4ca@protonmail.com>`, `<type>: <title>` ≤ 50 karakter. |

---

## 1. Hedefler ve kapsam dışı

| # | Özellik | Bu planda teslim edilen |
| --- | --- | --- |
| F1 | Klipler arası geçişler | 19 tip, merkez/başlangıç/bitiş hizası, kolaylaştırma eğrisi, ses çapraz geçişi, siyaha/siyahtan uç geçişleri |
| F2 | Animasyonlu başlık | TEXT şeridindeki başlık klipleri: stil (font, ağırlık, renk, kontur, gölge, kutu), 11 giriş/çıkış animasyonu, grafem doğru harf/daktilo, HDR'de 203 nit grafik beyazı |
| F3 | Zaman yeniden eşleme | Sabit hız, hız rampası (doğrusal/yumuşak), ters, kare dondurma; nearest ve frame blend; perdesi korunan ses (Sonic) veya varispeed |
| F4 | Çok katmanlı video | 4 video şeridine kadar, opaklık, 8 blend modu, PiP (mevcut `ClipTransform` ile), şeffaf tuval dışı |
| F5 | DCP kamera profili | DNG 1.7.1 uyumlu matris/WB çözümü (2 ve 3 aydınlatıcı), HueSatMap, isteğe bağlı LookTable/ToneCurve/EV, profil yöneticisi |
| F6 | DNG/CinemaDNG dizisi | SAF klasör indeksleme, sıkıştırmasız + LJ92 CFA, tile/strip, timecode, BWF ses eşleme, eksik kare politikası, proxy |
| F7 | ML gürültü azaltma | LiteRT native, GPU arka uç, indirilebilir model paketi, still + export kalite modu |
| F8 | Profesyonel codec | ProRes 422/422 HQ/4444 MOV (FFmpeg, LGPL derleme), APV MP4 (API 36+, donanım önce, OpenAPV yedek) |
| F9 | HDR fotoğraf | Ultra HDR JPEG (ISO + XMP), 10-bit AVIF (sonda doğrulamalı), PNG 16 mevcut |
| F10 | Kare birleştirme | 4/8/16 RAW kare hizala-birleştir, gürültü ağırlıklı füzyon, 16-bit CFA DNG |
| F11 | Uygulama içi güncelleme | GitHub Releases, `update.json` + SHA-256 + imza kontrolü, PackageInstaller oturumu |

**Kapsam dışı:** Vulkan arka ucu; optik akışla ara kare (F3 için yer ayrıldı, kod yok); RAW (Bayer) ML gürültü modeli eğitimi; LinearRaw/lossy/JPEG XL/Deflate DNG girişi (dürüst "desteklenmiyor"); DCP `RGBTables`/`ProfileGainTableMap(2)` uygulaması (uyarı verilir); 10-bit HEIC; JPEG XL export (opsiyonel son WP); anahtar kareli opaklık/konum (veri alanı ayrıldı, UI yok).

---

## 2. Karar günlüğü

| # | Karar | Gerekçe |
| --- | --- | --- |
| D1 | **GLES kalır**, Vulkan yok. | Araştırma A2: çok girişli pass GLES'te ucuz. Vulkan ancak cihaz ölçümü GLES'te çözülemeyen darboğaz gösterirse. |
| D2 | **İki render yolu:** `LEGACY` (bugünkü tek katmanlı CPU yolu, bit-özdeş) ve `LAYERED` (yeni GL birleştirici). Proje geçiş, ikinci video katmanı, opaklık/blend, frame blend ya da başlık içeriyorsa `LAYERED`. Karar `RenderPathSelector` ile saf fonksiyondur. | Eski projeler ve testler korunur. Risk yeni yola izole olur. |
| D3 | **Birleştirme alanı scene-linear**: katmanlar `Working16` (DWG / DaVinci Intermediate log kodları) olarak gelir, shader'da lineere çözülür, birleştirilir, yeniden kodlanır. Normal/Add/geçişler lineerde. **Sanatsal blend modları DI-log kod alanında** (0–1 sınırlı) `blendSpace = "di-log-v1"` olarak sürümlenir. | Araştırma D1: lineer kompozit + sürümlenmiş sınırlı görünüm alanı. DI zaten çalışma kodlaması, tersinir ve algısal. |
| D4 | **Grafik (başlık) katmanı çıkış dönüşümünden sonra**, display-linear'da birleştirilir. Grafik beyazı: SDR 1.0 (göreli), PQ 203 cd/m² (≈ sinyal 0,581), HLG 0,75 sinyal. Proje ayarı `graphicsWhiteNits` (varsayılan 203). | Araştırma D2 / BT.2408. |
| D5 | **Zaman haritası timeline ekseninde** tanımlanır, kare **merkezinden** örneklenir; varsayılan nearest, isteğe bağlı frame blend. Optik akış kapsam dışı. | Araştırma C2/C3. v=1 kimlik eşlemesi kesin. |
| D6 | **Yeniden zamanlanmış ses önbelleğe işlenir:** klip başına, timeline ekseninde PCM (`RetimeAudioCache`), repoya alınıp float'a uyarlanmış Sonic (`SonicFloat`, Apache-2.0) ile (perde korumalı) veya mevcut `PolyphaseResampler` ile (varispeed). Mikser bu önbelleği hızı 1 olan normal bir kaynak gibi okur. | Önizleme = export deterministik, rastgele erişim kolay, mikser değişmez. |
| D7 | **Geçiş = iki komşu klip arası nesne**, varsayılan merkez hizalı, tutamak (handle) medyası gerekir. Yetersiz tutamakta kullanıcıya en büyük süre önerilir; isteğe bağlı "kenar karesini dondur". | NLE standardı, timeline uzunluğu değişmez. |
| D8 | **DCP: SDK uyumlu doğrudan HSV araması**, hue ekseni 1 sütun dolgulu 3D doku (donanım trilineer sarma hatasız). Varsayılan: matris + HueSatMap + BaselineExposureOffset; LookTable ve ToneCurve kullanıcı açar. `RGBTables`/PGTM/PGTM2 görülürse uyarı. | Araştırma F1–F3. |
| D9 | **DNG girişi v1:** CFA, `Compression` 1 ve 7, strip ve tile, 8–16 bit. Diğerleri açıkça reddedilir. | Araştırma G1. |
| D10 | **ProRes = minimal LGPL FFmpeg** (yalnız `prores_ks`, `pcm_s16le/s24le`, `mov` muxer, özel AVIO fd yazıcı). **APV yalnız API 36+**: önce donanım `MediaCodec`, yoksa OpenAPV v1.1.3.0 + `MediaMuxer`. | Araştırma I1/I2. API 34/35'te APV için ayrı muxer maliyeti değmez. |
| D11 | **Ultra HDR önce platform** `YuvImage.compressToJpegR()` (API 34, native bağımlılık yok); kalite yetmezse libultrahdr v2.0.2. | Araştırma J1. |
| D12 | **ML NR: LiteRT 2.4.1 native C++ API**, GPU arka uç, model APK'ya gömülmez; GitHub Releases'tan indirilen doğrulanmış model paketi. İlk kullanım still ve export kalite modu. | Araştırma H1–H3; APK boyutu. |
| D13 | **Stacking çekirdekte CPU (NEON + `Parallel.h`)**, `Temporal.cpp` blok eşleştirme ilkelleri ortak modüle çıkarılır, çıktı 16-bit CFA DNG. | Masaüstünde test edilebilir, GPU sonradan. |
| D14 | **Güncelleyici yalnız elle ya da açık tercihle** kontrol eder, kurulum her zaman sistem onayıyla. | Araştırma L1. |
| D15 | **Araç zinciri yükseltmesi (Kotlin 2.3.21) ayrı ve geri alınabilir WP** (0.2). Plan hiçbir özelliği yeni Media3'e bağlamaz. Yalnız F9 AVIF `heifwriter 1.2.0` ister. Yükseltme başarısızsa AVIF ertelenir. | Araştırma M1. |
| D16 | **Proje şeması ekleyerek büyür**, sürüm numarası artmaz. Tek anlam değişikliği: yeniden zamanlanmış klipte `sourceRange` süresi ≠ `timelineRange` süresi. Eski build bu klibi `DURATION_MISMATCH` ile karantinaya alır (veri kaybı yok). | Mevcut D17 kuralı. |

---

## 3. Hedef mimari

### 3.1 Bugünkü durum (koddan)

- **Export** (`TimelineMp4Exporter`): `TimelineExportPlan.entries` sıralı, örtüşmeyen koşular (`Entry.Clip(sourceFrames)`, `Still`, `Black`). Her kare tek kaynaktan. Proje aşaması varsa klip `Working16` (`StageFrame.Working16`, 16-bit DWG/DI kodları) üretir, `ProjectStageSession.projectToDisplay/projectToHdr` çıkışı yapar. Yerleşim CPU'da (`CanvasCompositor`), altyazı CPU'da (`SubtitleBurnIn`).
- **Önizleme** (`TimelineScreen` + `TimelinePreviewPump`): bir seferde **tek** `EditorPreviewSession`, `renderCached` → `PreviewFrame` (ARGB, ekran kodlu), `ProjectCanvasPreview` Compose ile yerleştirir. "Örtüşme yok, önceki klip kazanır."
- **Render sözleşmesi** (`RenderGraph`): `SOURCE → POST_CLIP → TRANSFORM_COMPOSITE → POST_COMPOSITE → OUTPUT`. Bu plan `TRANSFORM_COMPOSITE` yuvasını gerçek çok girişli birleştiriciye dönüştürür.
- **Model** (`TimelineModel.kt`): `TimelineClip.init` şartı `sourceRange.duration == timelineRange.duration`. Video şeridi sayısı UI'da 1.

### 3.2 Yeni katmanlı render hattı

```
Her katman (klip) için:
  SOURCE (decode + develop)                       [mevcut session'lar]
  -> POST_CLIP (klip grade + klip film)            [mevcut]
  -> Working16 karesi (klibin kendi çözünürlüğü)   [ProjectStageSession'ın develop kolu]

TimelineCompositor (GLES 3.2, yeni, native):
  upload Working16 -> RGB16UI doku
  -> katman başına: DI-log çöz -> lineer, ClipTransform yerleşimi (bilinear, CANVAS_TRANSFORM matematiği),
     opaklık, blend (lineer: normal/add; DI-log: diğerleri)
  -> geçiş koşularında: A ve B ayrı ara FBO'lara, TRANSITION_<tip> pass'i -> birleşik katman
  -> RGBA16F birikim FBO'su (arka plan rengiyle başlar)
  -> DI-log yeniden kodla -> readback Working16 (tuval boyutu)

POST_COMPOSITE + OUTPUT (mevcut CPU native ProjectStage: proje grade, proje film, OpenDRT/HDR çıkışı)
  -> teslim sinyali (SDR 8-bit RGB veya 16-bit HLG/PQ)
  -> GraphicsOver (yeni, core C++): başlık sprite'ları display-linear'da üstte birleşir (yalnız sprite alanı)
  -> YUV dönüşüm -> encoder (H.264/HEVC/ProRes/APV)
```

Önizleme aynı zinciri **önizleme kademesi** çözünürlüğünde (oynatırken uzun kenar 960 px, duraklatınca 1600 px; `PreviewTiers` değerleri) çalıştırır ve sonuçta ARGB okur. Başlıklar önizlemede aynı `TitleFrameState` ile Compose katmanında çizilir (altyazıdaki "layout paritesi" sözleşmesi). Export'ta `GraphicsOver` aynı durumdan basar.

**Neden readback var:** develop ve proje aşaması bugün CPU tamponlarıyla konuşuyor. v1 bu sınırları korur (en az risk). Sıfır kopya (develop'un doğrudan birleştirici dokusuna render etmesi, ortak EGL bağlamı) **WP 13.3**'te ölçüme bağlı optimizasyon olarak ayrıldı.

### 3.3 Yeni modüller (özet)

| Katman | Yeni / değişen |
| --- | --- |
| `data/timeline` | `RenderPathSelector`, `TimelineRenderPlan` (+ `RenderRun`), `ClipTimeMap` (+ `TimeMapMath`), `TimelineTransition` (+ `TransitionCatalog`, `TransitionHandles`), `ClipCompositing`, `TitleStyle`, `TitleAnimation`, `TitleAnimator`, `RetimeAudioCache` arayüzü |
| `export` | `LayeredFrameExecutor`, `ProResMediaWriter`, `ApvMediaWriter`, `EncoderTrialProbe`, `StillExportFormats`, `UltraHdrWriter`, `AvifStillWriter` |
| `engine` | `PreviewSessionPool`, `LayeredPreviewExecutor`, `DeviceCapabilityProfile`, `DecoderConcurrencyProbe`, `MlDenoiseEngine` (JNI kabuğu), `DngSequenceFdProvider` |
| `data` | `CameraProfileStore`, `DngSequenceIndexer`, `DngSequenceIndex` |
| `update` (yeni paket) | `UpdateChecker`, `UpdateDownloader`, `UpdateVerifier`, `UpdateInstaller`, `UpdateInstallReceiver` |
| `app/src/main/cpp/gles` | `TimelineCompositor.{h,cpp}`, `CompositorShaders.h` (shader metinleri), `TransitionShaders.h` |
| `app/src/main/cpp` | `jni_compositor.cpp`, `jni_prores.cpp`, `jni_apv.cpp`, `jni_ml.cpp`, `jni_dngseq.cpp` |
| `core` | `Dcp.{h,cpp}`, `DngReader.{h,cpp}`, `Lj92.{h,cpp}`, `SourceBackend.h` (Source refactor), `BlockMatch.{h,cpp}` (Temporal'den çıkarılır), `Stack.{h,cpp}`, `GraphicsOver.{h,cpp}`, `Yuv422.{h,cpp}`, `CinemaDngTimecode.h` |
| `third_party` | `ffmpeg-min/` (derleme betiği + ön derlenmiş .a, LGPL), `openapv/` (BSD-3), `litert/` (prebuilt .so + başlıklar) |
| `tools` | `build-ffmpeg-android.sh`, `build-openapv-android.sh`, `dng-sdk-golden/` (masaüstü golden üretici, SDK repoya girmez), `make-release-manifest.sh` |

---

## 4. Fazlar ve iş paketleri

Boyut: **S** < 1 gün işçi, **M** 1–2, **L** 3–5, **XL** 5+. Risk: ▲ düşük … ▲▲▲ yüksek.

### Faz 0 — Temel: dal, araç zinciri, cihaz profili, encoder deneme çerçevesi

#### WP 0.1 — Dal, fixture üreticileri ve temel çizgi (S ▲)
- `feature-expansion` dalını `timeline-new-refresh`'ten aç. Kapıları koş, sayıları `docs/FEATURE_EXPANSION_BASELINE.md`'ye yaz (test sayısı, desktop SUCCESS sayısı).
- Test fixture üreticileri (yalnız test kodu, ürün kodu değil):
  - `core/tests/fixtures/DcpFixtureWriter.h`: sentetik DCP yazar ("IIRC" sihirli başlığı, little-endian; etiketler 50778/50779/50721/50722/50964/50965/50936–50942/50981/50982/51107/51108/51109). Parametreler: aydınlatıcılar, matrisler, HSV tablo boyutları, encoding.
  - `core/tests/fixtures/DngFixtureWriter.h`: mevcut `DngWriter` üzerinden sıkıştırmasız CFA DNG; LJ92 için küçük bir **test kodlayıcısı** (`Lj92TestEncoder`: predictor 1, tek Huffman tablosu, 2 ve 4 bileşenli Bayer düzeni) ve tile'lı yerleşim.
  - `app/src/test/.../fixtures/ProjectFixtures.kt`: geçiş, hız, katman, başlık içeren örnek `TimelineProject`'ler.
- **Kabul:** kapılar yeşil, fixture üreticileri birer basit round-trip testiyle.

#### WP 0.2 — Araç zinciri yükseltmesi, geri alınabilir (M ▲▲)
- `gradle/libs.versions.toml`: `kotlin = "2.3.21"`, `agp = "8.13.2"` (zaten 8.13.2), Compose plugin aynı sürüm, `heifwriter = "1.2.0"` eklenir. Media3 **1.5.1'de kalır** (bu plan yeni Media3'e bağlı değil).
- KSP/kapt kullanımı varsa KSP2'ye geçiş. `compileSdk` 36 kalır (API 37 için AGP 9.1.1 gerekir, bu planın dışında).
- **Go/no-go:** debug + release (R8) derleme, tüm JVM testleri, desktop build. Başarısızsa commit geri alınır, `heifwriter` 1.1.x ile AVIF WP'si (9.3) "ertelendi" işaretlenir. Planın geri kalanı etkilenmez.
- **Kabul:** kapılar yeşil + `assembleRelease` çıktısı açılıyor (cihazsız: APK imzası ve `aapt dump badging`).

#### WP 0.3 — `DeviceCapabilityProfile` ve sondalar (M ▲▲)
- Yeni `engine/DeviceCapabilityProfile.kt`:
  ```kotlin
  data class DeviceCapabilityProfile(
      val buildFingerprint: String,          // Build.FINGERPRINT
      val mediaPerformanceClass: Int,        // Build.VERSION.MEDIA_PERFORMANCE_CLASS
      val gl: GlInfo,                        // vendor, renderer, version, extensions, isAngle
      val gpuOps: GpuOpsVerdict,             // rgba16fFbo, computeOk, ssboBarrierOk, oes10bitOk, ahbImportOk
      val decoders: List<DecoderConcurrency>,// mime+profile+size+fps -> ölçülen eşzamanlı oturum sayısı
      val probeVersion: Int,
      val measuredAtMs: Long,
  )
  data class DecoderConcurrency(val mime: String, val profile: Int, val width: Int, val height: Int,
                                val fps: Int, val tenBit: Boolean, val maxConcurrent: Int, val codecName: String)
  ```
- `GlInfo.isAngle`: `GL_RENDERER` içinde "ANGLE" geçiyorsa true. Native tarafta mevcut `GlesPipeline` probe'una (`contextOk, glesMajor, glesMinor, computeOk, floatFboOk, maxTextureSize`) ek alanlar: `GL_VENDOR/RENDERER/VERSION` dizeleri, `EXT_color_buffer_half_float`, `EGL_ANDROID_get_native_client_buffer`, `EGL_ANDROID_recordable`.
- `DecoderConcurrencyProbe` (Android): `MediaCodecList(REGULAR_CODECS)` ile aday (HEVC Main10 UHD30/60, AVC 1080p30), sentetik akış yok. Bunun yerine **kullanıcının ilk gerçek kliplerinden** biri seçilince arka planda en fazla 4 decoder `configure`+`start` denenir, ilk geçerli kareye kadar sürer, `ERROR_INSUFFICIENT_RESOURCE` (1100) ilk görüldüğü sayıda durur. Sonuç `files/device/capability.json`'a `buildFingerprint + probeVersion` anahtarıyla yazılır. OS güncellemesinde yeniden ölçülür.
- **Ayarlar → Cihaz raporu** ekranına (`DeviceReportScreen`) bölüm eklenir.
- Profil şu kararları besler: `LayerBudget.previewConcurrentDecoders` (varsayılan 2, ölçüm yoksa), F1 ön-ısıtma, F4 önizleme kademesi düşürme.
- **Kabul:** JSON round-trip testi; probe sayacının 1100'de durduğunu sahte codec fabrikasıyla test.

#### WP 0.4 — `EncoderTrialProbe` çerçevesi (L ▲▲)
- Yeni `export/EncoderTrialProbe.kt` (araştırma I3). Mevcut `EncoderWarmup`, `EncoderFacts`, `DeviceEncoderFacts`, `CodecMeasure*` ile çakışmaz, onları besler.
  ```kotlin
  data class TrialIntent(val mime: String, val width: Int, val height: Int, val rate: FrameRate,
                         val profile: Int, val bitDepth: Int, val chroma: Chroma /* C420, C422 */,
                         val transfer: TrialTransfer /* SDR709, HLG, PQ */, val input: TrialInput /* SURFACE, P010, P210, YUV420 */)
  sealed interface TrialResult {
      data class Pass(val codecName: String, val outFormat: Map<String, String>, val decodedBitDepth: Int,
                      val cicp: Cicp, val rampMonotonic: Boolean, val ms: Long) : TrialResult
      data class Fail(val codecName: String, val stage: Stage /* CONFIGURE, START, FEED, DRAIN, MUX, DECODE_BACK, VERIFY */,
                      val diagnostic: String?, val transient: Boolean) : TrialResult
  }
  class EncoderTrialProbe(private val codecs: CodecFactory, private val gl: TrialFrameSource, private val store: EncoderTrialStore) {
      suspend fun trial(intent: TrialIntent): List<TrialResult>          // adaylar sırayla
      suspend fun bestFor(intent: TrialIntent): TrialResult.Pass?         // önbellekten veya deneyerek
  }
  ```
- Deneme kareleri: 16 kare, 10-bit gri rampa + 4 doygun BT.2020 yama + tek piksel krom çizgileri + karanlık rampa. GL yolu (`TrialFrameSource.surface`) veya P010/P210 tampon.
- Doğrulama: çıktıyı geçici dosyaya `MediaMuxer` ile yaz (APV/HEVC/AVC). `MediaExtractor` + decoder ile geri çöz. Bit derinliği (`KEY_COLOR_FORMAT` / `Image` düzlem genişliği), `KEY_COLOR_STANDARD/TRANSFER/RANGE`, rampa monotonluğu (±2 LSB), PTS sırası.
- `EncoderTrialStore`: `files/device/encoder-trials.json`, anahtar `codecName|fingerprint|intentHash|probeVersion`. `transient=true` sonuçlar saklanmaz.
- Export sheet entegrasyonu: seçilen preset için `bestFor` sonucu yoksa "Bu cihazda doğrulanıyor…" (≈1–3 s) gösterilir, sonra seçenek açılır ya da gerekçeyle kapanır.
- **Kabul:** sahte codec fabrikasıyla aşama/hata sınıflandırma testi; önbellek anahtarı testi.

### Faz 1 — Katmanlı render çekirdeği (F1, F3-blend, F4, F2 için temel)

#### WP 1.1 — `TimelineRenderPlan` v2 ve `RenderPathSelector` (L ▲▲▲)
**Yeni** `data/timeline/TimelineRenderPlan.kt`, saf Kotlin, Android'siz:
```kotlin
enum class RenderPath { LEGACY, LAYERED }

object RenderPathSelector {
    /** LAYERED iff: transitions boş değil || görünür video şeridi > 1 || bir klipte compositing != varsayılan
     *  || bir klipte timeMap.frameInterp == BLEND || TEXT şeridinde başlık klibi var. Aksi LEGACY. */
    fun select(project: TimelineProject): RenderPath
}

data class TimelineRenderPlan(
    val rate: FrameRate, val width: Int, val height: Int, val totalFrames: Int,
    val backgroundRgb: Int, val runs: List<RenderRun>, val skips: List<ClipSkip>,
    val titles: List<TitleSpan>,           // F2: başlık klipleri (grafik dalı)
)

/** Yapısı sabit, yalnız kaynak kare indisleri / ilerleme değişen ardışık çıkış kareleri. */
data class RenderRun(val outputStart: Int, val frameCount: Int, val layers: List<LayerTrack>) {
    val outputEnd get() = outputStart + frameCount
}

/** Bir koşudaki tek katman, alttan üste sıralı (şerit index'i artan). */
sealed interface LayerTrack {
    val trackId: String
    val compositing: ClipCompositing              // opaklık + blend
    data class Clip(override val trackId: String, val clipId: String, val sourceId: String,
                    val samples: FrameSamples, val transform: ClipTransform,
                    override val compositing: ClipCompositing) : LayerTrack
    data class Still(override val trackId: String, val clipId: String, val sourceId: String,
                     val transform: ClipTransform, override val compositing: ClipCompositing) : LayerTrack
    data class Transition(override val trackId: String, val transitionId: String, val type: TransitionType,
                          val params: TransitionParams, val easing: Easing,
                          val a: LayerTrack?, val b: LayerTrack?,    // null = siyah (uç geçiş)
                          val progressStart: Double, val progressStep: Double, // p_k = start + (k+0.5)*step
                          override val compositing: ClipCompositing) : LayerTrack
}

/** Koşunun k'ıncı çıkış karesi için kaynak örneği. */
sealed interface FrameSamples {
    data class Nearest(val frames: IntArray) : FrameSamples                       // k -> kaynak kare
    data class Blend(val a: IntArray, val b: IntArray, val w: FloatArray) : FrameSamples // (1-w)*a + w*b
}
```
- **Kurucu** `TimelineRenderPlan.build(project, sources: SourceFacts)`: `SourceFacts` = mevcut exporter'ın `fpsMeasured/frameCount/kind` dünyası. Adımlar:
  1. Her VIDEO şeridi için klipleri sırala. Gizli (`hidden`) şeritleri atla. Solo varsa yalnız solo şeritler.
  2. Her klip için `ClipTimeMap` (F3) yoksa kimlik eşlemesi: bugünkü `TimelineExportPlan` frame-nearest kuralı **aynen** (bit-özdeşlik testi). Varsa `TimeMapMath.samples(...)`.
  3. Geçişler (F1): `TransitionHandles.resolve` ile her geçişin `[tStart, tEnd)` aralığı ve iki tarafın uzatılmış örnekleri.
  4. Tüm şeritlerin kenar noktalarını (klip başı/sonu, geçiş başı/sonu) birleştir → kesişim aralıkları → her aralık bir `RenderRun`.
  5. Boş aralık: `layers = []` → arka plan.
- `TimelineExportPlan` **değişmez**: `RenderPath.LEGACY` için kullanılmaya devam eder. Tek fark: klipte `timeMap` varsa `Entry.Clip.sourceFrames` `TimeMapMath.nearestFrames` ile doldurulur (F3 nearest LEGACY yolda da çalışır).
- `TimelineClip.init` şartı gevşer: `require(timeMap != null || sourceRange.duration == timelineRange.duration)`. `timeMap` `transform` gibi opak `JsonValue?` alanıdır, tipli okuyucu `ClipTimeMapWire`.
- `TimelinePreviewPlan` aynı planı kullanır (`fromRenderPlan`). Playhead → `RenderRun` ikili aramayla bulunur.
- **Kabul (3 test):** (1) yeni özellik içermeyen 6 fixture'da `TimelineRenderPlan` ↔ `TimelineExportPlan` kare kare aynı kaynak indisleri. (2) Örtüşen iki şerit + geçiş fixture'ında koşu sınırları. (3) `RenderPathSelector` doğruluk tablosu.

#### WP 1.2 — Native `TimelineCompositor` + CPU referans ikizi (XL ▲▲▲)
**Yeni** `app/src/main/cpp/gles/TimelineCompositor.{h,cpp}`. Kendi EGL bağlamı (pbuffer, `GlesPipeline` yardımcılarıyla). Export motor iş parçacığında yaşar, önizlemede önizleme motor iş parçacığında.
```cpp
namespace rc {
enum class BlendMode : int { Normal=0, Add=1, Multiply=2, Screen=3, Overlay=4, SoftLight=5, Difference=6, Luminosity=7 };
struct Placement { float canvasToSource[9]; float clipL, clipT, clipR, clipB; int srcW, srcH; }; // TransformMath.place çıktısı
struct LayerDesc { int slot; Placement pl; float opacity; BlendMode mode; };
struct TransitionDesc { int type; float p; float params[8]; int aSlot; int bSlot; Placement aPl, bPl; float opacity; BlendMode mode; };

class TimelineCompositor {
public:
    static Result<std::unique_ptr<TimelineCompositor>> create(int canvasW, int canvasH, int maxSlots);
    // Working16: 3 kanal uint16 iç içe (StageFrame.Working16 düzeni). PBO + glTexSubImage2D, RGB16UI.
    Result<void> upload(int slot, const uint16_t* rgb, int w, int h);
    void begin(const float bgLinear[3]);            // birikim = arka plan (lineer), alfa 1
    void drawLayer(const LayerDesc&);
    void drawTransition(const TransitionDesc&);
    void drawBlendPair(int aSlot, int bSlot, float w, const Placement&, float opacity, BlendMode); // F3 frame blend
    Result<void> readWorking16(uint16_t* out);      // tuval boyutu, DI-log yeniden kodlanmış
    Result<void> readArgbPreview(uint32_t* out, int w, int h); // yalnız tanı
    ~TimelineCompositor();
};
}
```
- **Shader'lar** (`CompositorShaders.h`, tek kaynak; `GlesShaderValidator` deseniyle derlemeden önce statik doğrulama):
  - `LAYER_SAMPLE_FS`: `usampler2D` + `texelFetch` ile **elle bilinear** (donanım filtresinden bağımsız, CPU ikiziyle bit-yakın). Kaynak koordinat `canvasToSource * (x+0.5, y+0.5)`, clip dışında alfa 0, clip içinde piksel merkezleri, kenar kelepçesi. `CANVAS_TRANSFORM` / `CanvasCompositor` kuralının birebir aynısı.
  - `DI_DECODE` / `DI_ENCODE` fonksiyonları: DaVinci Intermediate OETF (`core/src/Transfer.cpp`'deki tanımın GLSL kopyası; sabitler `Transfer.h`'tan üretilir, kopya testle kilitli).
  - `BLEND_FS`: birikim `RGBA16F`. Premultiplied source-over: `c_o = c_s + (1-α_s)c_b`. Sanatsal modlar W3C formülleriyle, `B(C_b, C_s)` DI-log kodlarında (0–1'e kelepçeli), sonra lineere: `c_o = (1-α_s)c_b + α_s(1-α_b)C_s + α_sα_b·B`. Luminosity'de luma katsayıları DWG'nin Y satırı (Rec.601 değil); mod adı "Luminosity (DWG)".
  - Geçiş shader'ları WP 2.2'de. Bu WP'de yalnız `CROSSFADE` (altyapı testi için).
- **Kesinlik:** birikim FP16 yerine **RGBA32F** seçeneği (`GL_EXT_color_buffer_float` varsa). Export'ta 32F, önizlemede 16F.
- **CPU referans ikizi** `data/timeline/LayerCompositorRef.kt`: aynı matematik, `DoubleArray` ile, ≤ 64×64 karelerde. GL sonucunu desktop'ta doğrulamak mümkün değil (GL cihaz ister). Bu yüzden: (a) ikiz JVM'de formülleri kilitler, (b) `GpuParity` harness'ine `compositorParity` vakası eklenir (cihazda koşar, §9).
- JNI: `jni_compositor.cpp` → Kotlin `engine/NativeCompositor.kt` (`create/upload/begin/drawLayer/drawTransition/drawBlendPair/readWorking16/close`). Tüm çağrılar tek iş parçacığında (mevcut motor kuralı).
- **Kabul:** CPU ikizi için 3 test: normal + %50 opaklık, screen DI-log, clip dışı alfa 0 (alttaki katman görünür). Desktop'ta shader metni derleme doğrulaması (`GlesShaderValidator` deseni).

#### WP 1.3 — Katmanlı export yürütücüsü (L ▲▲▲)
**Yeni** `export/LayeredFrameExecutor.kt`. `TimelineMp4Exporter` içinde `RenderPathSelector.select == LAYERED` ise ana döngü bu yürütücüye devreder. LEGACY dalı dokunulmadan kalır.
```kotlin
class LayeredFrameExecutor(
    private val plan: TimelineRenderPlan,
    private val sessions: LayerSourceSessions,      // sourceId -> açık Mp4Session/ProjectStageSession develop kolu
    private val compositor: NativeCompositor,
    private val stage: ProjectStageSession,         // proje grade + film + çıkış
    private val graphics: GraphicsOverStage?,       // F2 (null = başlık yok)
    private val frameCache: LayerFrameCache,        // (sourceId, frame) -> Working16, LRU, bayt sınırlı
) {
    /** Çıkış karesi i için teslim sinyalini (SDR RGB888 veya HDR 16-bit) [out]'a yazar. */
    fun renderOutputFrame(i: Int, out: DeliveryFrame): FrameOutcome
}
```
- Kare başına: koşuyu bul → her `LayerTrack` için gereken kaynak kareleri `frameCache`'ten al ya da develop et (POST_CLIP dahil) → `compositor.upload` → çiz → `readWorking16` → `stage.projectToDisplay/projectToHdr` → `graphics?.apply` → mevcut YUV/P010 yolu.
- `LayerFrameCache`: sıralı export'ta geçişin iki tarafı ve blend çifti için bir önceki karenin yeniden kullanımı. Varsayılan sınır 512 MB değil, **`min(256 MB, maxMemory/4)`**.
- Hata semantiği bugünkü gibi: bir katman açılamazsa o katman şeffaf sayılır, aşama günlüğüne yazılır, export tamamlanır.
- Ses: mevcut ses kolu değişmez (F1 çapraz geçiş ve F3 önbelleği ses planına kendi WP'lerinde girer).
- **Kabul:** sahte session + sahte compositor ile 2 test: (1) geçiş koşusunda doğru kare çiftleri istenir ve önbellekten ikinci kez develop edilmez. (2) Açılamayan katman export'u düşürmez.

#### WP 1.4 — Katmanlı önizleme: oturum havuzu ve ön-ısıtma (XL ▲▲▲)
- **Yeni** `engine/PreviewSessionPool.kt`: `sourceId → EditorPreviewSession`, kapasite = `LayerBudget.previewSessions` (profil yoksa 3). LRU kapatma. Açma motor iş parçacığında sıraya girer (bugünkü `PreviewSessions.open` seam'i).
- **Ön-ısıtma:** playhead bir sonraki koşu sınırına `preRollMs` kala (varsayılan `max(600, gop*1000/fps + 250)`), gelecek koşunun eksik oturumları açılır ve ilk kare istenir (sonuç atılır, decoder ısınır). MCRAW'da GOP yok, `preRollMs = 300`.
- **Yeni** `engine/LayeredPreviewExecutor.kt`: önizleme kademesi çözünürlüğünde `ProjectStageSession` develop kolu ile her katmanı Working16'ya develop eder (önizleme kademesi küçültmesi develop içinde), `NativeCompositor` ile birleştirir, proje aşaması (önizleme kademesi) → ARGB → `PreviewFrame`. `ProjectCanvasPreview`'a **kimlik yerleşimiyle** verilir (yerleşim zaten uygulandı).
- `TimelinePreviewPump.render` hedefi için iki uygulama: LEGACY (bugünkü) ve LAYERED. `RenderPathSelector` proje her değiştiğinde yeniden değerlendirilir.
- **Kademe politikası** `LayeredTierPolicy`: aktif katman sayısı × kaynak türü bütçeyi aşarsa oynatma sırasında uzun kenar 960 → 640, sonra oynatma hızı düşer (kare sırası korunur, araştırma B2). Duraklatınca tam kademe.
- **Kabul:** havuz LRU/kapasite testi; ön-ısıtma zamanlama testi (sahte saat).

#### WP 1.5 — `GraphicsOver` çekirdeği (M ▲▲)
**Yeni** `core/include/rawedit/GraphicsOver.h` + `src/GraphicsOver.cpp` (desktop'ta test edilebilir):
```cpp
enum class DeliveryTransfer { Sdr709Gamma24, SrgbGamma, Pq, Hlg };
struct GraphicsWhite { float pqSignal = 0.5806f; float hlgSignal = 0.75f; };  // 203 nit
struct SpriteView { const uint8_t* rgbaPremul; int w, h, stride; };          // sRGB kodlu, premultiplied
struct SpritePlacement { float x, y; float scale; float alpha; };            // tuval px; döndürme v1'de yok
// 16-bit teslim karesine (RGB16, kodlu) sprite'ı display-linear'da üstten birleştirir. Yalnız sprite dikdörtgeni dolaşılır.
void graphicsOver16(uint16_t* rgb, int w, int h, DeliveryTransfer t, const float rgbToOutPrimaries[9],
                    const GraphicsWhite& gw, const SpriteView& s, const SpritePlacement& p);
void graphicsOver8(uint8_t* rgb, int w, int h, const SpriteView& s, const SpritePlacement& p); // SDR yolu
```
- Matematik: sprite sRGB → lineer → çıkış primaries'ine 3×3 → grafik beyazına ölçek (PQ: `L = PQ_EOTF(0.5806)`, HLG: HLG ters OETF(0.75) sahne ışığı) → zemin pikselini çöz (ters transfer) → `c = s + (1-α)·b` → yeniden kodla. Bilinear örnekleme (ölçek ≠ 1).
- **Kabul:** (1) beyaz opak sprite PQ karede 10-bit narrow ≈ 573 kodu üretir. (2) α=0 zemini değiştirmez (bit-özdeş).

### Faz 2 — F1 Geçişler *(Faz 1'e bağlı)*

#### WP 2.1 — Geçiş modeli, tutamak çözümü, bütünlük kuralları (L ▲▲▲)
**Yeni** `data/timeline/TimelineTransition.kt`:
```kotlin
enum class TransitionType(val wire: String, val family: Family) {
    CROSSFADE("crossfade", Family.MIX), DIP_BLACK("dip-black", Family.MIX), DIP_WHITE("dip-white", Family.MIX),
    ADDITIVE_DISSOLVE("additive", Family.MIX), FLASH("flash", Family.MIX),
    WIPE_LEFT("wipe-left", Family.MASK), WIPE_RIGHT("wipe-right", Family.MASK),
    WIPE_UP("wipe-up", Family.MASK), WIPE_DOWN("wipe-down", Family.MASK),
    PUSH_LEFT("push-left", Family.MOTION), PUSH_RIGHT("push-right", Family.MOTION),
    PUSH_UP("push-up", Family.MOTION), PUSH_DOWN("push-down", Family.MOTION),
    IRIS_OPEN("iris-open", Family.MASK), IRIS_CLOSE("iris-close", Family.MASK), LUMA_WIPE("luma-wipe", Family.MASK),
    BLUR_DISSOLVE("blur", Family.HEAVY), WHIP_PAN_LEFT("whip-left", Family.HEAVY), WHIP_PAN_RIGHT("whip-right", Family.HEAVY);
    enum class Family { MIX, MASK, MOTION, HEAVY }
}
enum class TransitionAlignment { CENTER, END_AT_CUT, START_AT_CUT }
enum class Easing { LINEAR, EASE_IN, EASE_OUT, EASE_IN_OUT, SMOOTH }
enum class MixSpace { LINEAR, LOG }
data class TransitionParams(
    val softness: Float = 0.02f,        // MASK: kenar yumuşaklığı (tuval kesri)
    val intensity: Float = 1.0f,        // FLASH / DIP_WHITE: beyaz yoğunluğu (scene-linear 1.0 = diffuse beyaz)
    val radiusFraction: Float = 0.025f, // BLUR: en büyük yarıçap (tuval yüksekliği kesri)
    val blurLengthFraction: Float = 0.35f, // WHIP: en büyük hareket bulanıklığı uzunluğu
    val mixSpace: MixSpace = MixSpace.LINEAR,
    val lumaFromIncoming: Boolean = true, val invert: Boolean = false,
)
data class TimelineTransition(
    val id: String, val trackId: String,
    val leftClipId: String?, val rightClipId: String?,   // biri null = uç geçiş (siyahtan / siyaha)
    val type: TransitionType, val durationFrames: Int,
    val alignment: TransitionAlignment = TransitionAlignment.CENTER,
    val easing: Easing = Easing.LINEAR,
    val params: TransitionParams = TransitionParams(),
    val audioCrossfade: Boolean = true,
    val freezeHandles: Boolean = false,
    val extras: Map<String, JsonValue> = emptyMap(),
)
```
- `TimelineProject` += `transitions: List<TimelineTransition> = emptyList()`. `TimelineWire` bölüm anahtarı `"transitions"`. Eski build bu anahtarı bölüm `extras`'ında taşır.
- **Easing** (`EasingMath.apply(e, x)`): LINEAR `x`; EASE_IN `x³`; EASE_OUT `1-(1-x)³`; EASE_IN_OUT `x<0.5 ? 4x³ : 1-(-2x+2)³/2`; SMOOTH `3x²-2x³`. Kare k (0..n-1) ilerlemesi `p_k = ease((k+0.5)/n)`.
- **Aralık:** kesim `c = left.timelineRange.end == right.timelineRange.start` (aynı şerit, bitişik). CENTER `[c-⌊d/2⌋, c+⌈d/2⌉)`, END_AT_CUT `[c-d, c)`, START_AT_CUT `[c, c+d)`. Uç geçiş: yalnız sol (`rightClipId=null`) → `[leftEnd-d, leftEnd)`, B = siyah. Yalnız sağ → `[rightStart, rightStart+d)`, A = siyah.
- **`TransitionHandles`** (saf):
  ```kotlin
  data class HandleNeed(val leftAfterOut: Int, val rightBeforeIn: Int)
  object TransitionHandles {
      fun need(t: TimelineTransition): HandleNeed
      /** Kaynakta kalan kare: sol için (kaynak kare sayısı → proje ızgarası) - sourceRange.end; sağ için sourceRange.start.
       *  Zaman haritası varsa uç hızıyla dışa doğru uzatılır. Still klipte sınırsız. */
      fun available(project: TimelineProject, facts: SourceFacts, t: TimelineTransition): HandleNeed
      fun maxDuration(project: TimelineProject, facts: SourceFacts, t: TimelineTransition): Int
  }
  ```
  Yetersiz tutamakta `freezeHandles=false` ise UI süreyi `maxDuration`'a kelepçeler. `true` ise eksik kareler kenar karesine kelepçelenir.
- **`TransitionIntegrity.reconcile(project, facts): Pair<TimelineProject, List<Notice>>`** her `TimelineEdit.apply` sonunda çağrılır: (a) klipleri artık bitişik olmayan geçişleri siler, (b) süreyi tutamaklara kelepçeler, (c) silinen klibe bağlı geçişleri siler, (d) split'te kesimin sağındaki geçişi sağ parçaya taşır. Silme ve kelepçeleme undo'ya aynı adım içinde girer (`EditJournal` tek adım).
- `TimelineEdit` += `AddTransition(t)`, `UpdateTransition(t)`, `RemoveTransition(id)`, `ApplyTransitionToAllCuts(trackId, template)`.
- **Kabul:** (1) CENTER/END/START aralık ve tutamak testi (still + normal + yeniden zamanlanmış). (2) Taşı/sil/split sonrası reconcile testi.

#### WP 2.2 — Geçiş shader kataloğu + CPU ikizi (XL ▲▲▲)
`TransitionShaders.h`. Ortak girişler: `A(uv)`, `B(uv)` katman örnekleri (lineer, premultiplied, yerleşim uygulanmış), `uv ∈ [0,1]²` (y aşağı), `aspect = W/H`, `p` (eased). `mixLin(a,b,t)`. `MixSpace.LOG` ise karıştırma DI-log kodlarında yapılır, sonra lineere dönülür.

| Tip | Formül |
| --- | --- |
| CROSSFADE | `out = mix(A, B, p)` |
| DIP_BLACK | `a = clamp(1-2p,0,1); b = clamp(2p-1,0,1); out = a·A + b·B` |
| DIP_WHITE | DIP_BLACK + `W·(1-a-b)`, `W = intensity` (scene-linear) |
| ADDITIVE_DISSOLVE | `out = min(1,2(1-p))·A + min(1,2p)·B` |
| FLASH | `base = p<0.5 ? A : B; f = intensity·exp(-((p-0.5)/0.12)²); out = base + f·W` |
| WIPE_* | `d` = yön birim vektörü (RIGHT=(1,0), LEFT=(-1,0), DOWN=(0,1), UP=(0,-1)); `c = dot(uv-0.5, d)+0.5`; `e = p(1+2s)-s`; `mB = 1-smoothstep(e-s, e+s, c)`; `out = mix(A,B,mB)` |
| PUSH_* | `oA = d·p`, `oB = d·(p-1)` (tuval kesri). `uA = uv + oA`. `uA ∈ [0,1]²` ise `A(uA)`, değilse `B(uv + oB)` |
| IRIS_OPEN | `r = |(uv-0.5)·(aspect,1)| / |(aspect,1)·0.5|`; `mB = 1-smoothstep(p-s, p+s, r)` |
| IRIS_CLOSE | `mA = 1-smoothstep((1-p)-s, (1-p)+s, r)`; `out = mix(B, A, mA)` |
| LUMA_WIPE | `l = DI_ENCODE(luma(lumaFromIncoming ? B : A))` (DWG Y katsayıları); `invert` ise `1-l`; `mB = 1-smoothstep(e-s, e+s, l)` |
| BLUR_DISSOLVE | `rA = R·SMOOTH(p)`, `rB = R·(1-p)`; `A' = blurPyr(A, rA)`, `B' = blurPyr(B, rB)`; `out = mix(A', B', p)` |
| WHIP_PAN_* | `q = EASE_IN_OUT(p)`; ofset PUSH gibi `q` ile; `L = Lmax·sin(πp)`; 24 sabit örnek `t_j = (j+0.5)/24 - 0.5`; her örnekte PUSH seçimi `uv + d·t_j·L`; ortalama |

- **`blurPyr`**: A ve B için ayrı **dual-Kawase piramidi** (5 seviye, 13-tap aşağı örnekleme, sabit). Yarıçap `r` (piksel) → seviye `L = log2(max(r,1)/r0)`, iki seviye arası lineer karışım. Sabit örnek sayısı sayesinde önizleme ve export deterministik. Önizlemede de aynı seviye sayısı kullanılır, çözünürlük oranı `r` ölçeklenir.
- `drawTransition` yolu: `TransitionDesc.type` → shader programı (lazy derleme, önbellek). A ve B önce kendi yerleşimleriyle `RGBA16F` ara FBO'lara (`tmpA`, `tmpB`) örneklenir, sonra geçiş pass'i, sonuç `BLEND_FS` ile birikime (geçişin kendi opaklık/blend'i, alttaki şeritler görünür).
- **CPU ikizi** `TransitionRef.kt`: MIX ve MASK aileleri tam, MOTION tam. HEAVY ailesinde yalnız piramit seviye seçimi ve ağırlıklar (piksel değil).
- **Kabul:** (1) her tipte p=0 → A, p=1 → B (ikizde, 32×18 kare). (2) WIPE_RIGHT p=0.5'te sol yarı B. (3) Shader metinleri validator'dan geçer.

#### WP 2.3 — Geçiş UI'ı (L ▲▲)
- `TimelineSurface`: kesim üstünde geçiş çipi (papyon şekli, süre kadar geniş). Seçili çipte iki kenar tutamağı: sürükleyince süre değişir (`TransitionHandles.maxDuration` ile kelepçe, kare kare haptik).
- İki klip arasındaki kesime dokununca (yeni hit-test hedefi `CutTarget(leftId, rightId)`) **Geçiş sheet'i** (`TransitionSheet.kt`, ortak `RitimSheet`): tip ızgarası (19 ikon, aile başlıkları), süre (kare + saniye, varsayılan `round(0.5·fps)`), hiza, easing, aileye göre parametreler (softness, intensity, radius, luma kaynağı/ters), "Ses çapraz geçişi" anahtarı, "Kenar karesini dondur", "Bu şeritteki tüm kesimlere uygula", "Kaldır".
- Şerit başı/sonu kenarında uzun basış → "Siyahtan aç / Siyaha kapat".
- TalkBack: çip `contentDescription = "Geçiş: Çapraz geçiş, 12 kare"`, özel eylemler "Süreyi artır/azalt", "Kaldır".
- **Kabul:** hit-test `CutTarget` testi; sheet modelinin kelepçe davranışı testi.

#### WP 2.4 — Ses çapraz geçişi (M ▲▲)
- `AudioPlacement` += `envelope: GainEnvelope? = null` (`data class GainEnvelope(val fadeInSamples: Long, val fadeOutSamples: Long, val curve: Curve /* EQUAL_POWER, LINEAR */)`).
- **Yeni** `data/timeline/TransitionAudio.kt`: `fun apply(plan: AudioMixPlan, project, transitions): AudioMixPlan`. `audioCrossfade=true` olan her geçişte sol ve sağ klibin bağlı (linked/attached) ses yerleşimleri tutamak kadar uzatılır. Sol klipte `fadeOut = sin→cos` eşit güç `g_out = cos(πp/2)`, sağda `g_in = sin(πp/2)`. Ses tutamağı yetersizse eksik kısım sessizlik olur, fade yine uygulanır.
- `AudioPlan.fadeGain` zarfı mevcut klip fade'leriyle **çarpar** (kullanıcı fade'i korunur).
- Önizleme (`PreviewMix`) ve export (`TimelineAudioMix`) aynı `AudioMixPlan`'ı tükettiği için tek noktada çözülür.
- **Kabul:** p=0.5'te iki kazanç `√2/2`, toplam güç 1; tutamaksız tarafta sessizlik testi.

### Faz 3 — F4 Çok katmanlı video *(Faz 1'e bağlı, Faz 2 ile paralel)*

#### WP 3.1 — `ClipCompositing` modeli ve düzenleme (M ▲▲)
```kotlin
enum class BlendMode(val wire: String, val space: Space) {
    NORMAL("normal", Space.LINEAR), ADD("add", Space.LINEAR),
    MULTIPLY("multiply", Space.DI_LOG), SCREEN("screen", Space.DI_LOG), OVERLAY("overlay", Space.DI_LOG),
    SOFT_LIGHT("soft-light", Space.DI_LOG), DIFFERENCE("difference", Space.DI_LOG), LUMINOSITY("luminosity", Space.DI_LOG);
    enum class Space { LINEAR, DI_LOG }
}
data class ClipCompositing(val opacity: Float = 1f, val blend: BlendMode = BlendMode.NORMAL,
                           val blendSpace: String = "di-log-v1", val extras: Map<String, JsonValue> = emptyMap()) {
    val isDefault get() = opacity == 1f && blend == BlendMode.NORMAL
}
```
- `TimelineClip` += `compositing: JsonValue?` (opak, `ClipCompositingWire`). Varsayılan yazılmaz.
- `TimelineEdit.SetClipCompositing(clipId, compositing)`. Bağlı çiftte yalnız video klibine uygulanır.
- W3C formülleri (`Cb` alt, `Cs` üst, DI-log 0–1): multiply `Cb·Cs`; screen `Cb+Cs-Cb·Cs`; overlay `HardLight(Cs,Cb)`; soft-light W3C `D(x)` tanımı; difference `|Cb-Cs|`; luminosity `SetLum(Cb, Lum(Cs))` + `ClipColor`, `Lum` DWG Y katsayılarıyla.
- **Kabul:** wire round-trip + varsayılanın yazılmadığı testi.

#### WP 3.2 — Çoklu video şeridi UI'ı (L ▲▲)
- `TimelineTracks`: video şeridi üst sınırı 1 → `MAX_VIDEO_TRACKS = 4`. Şerit başlığında "Video 2" vb. Yeni şerit ekleme (`AddTrack`) ses şeritleri gibi.
- Klibi şeritler arası sürükleme (`MoveClip(newTrackId)` zaten var). Bırakma hedefi yeni şerit satırları.
- Medya panelinde "Seçili şeride ekle / Üst şeride ekle".
- **Birleştirme sheet'i** (Edit modunda klip seçenekleri → "Opaklık ve karışım"): opaklık kaydırıcısı (0–100), blend çipleri, canlı önizleme. TalkBack: kaydırıcı yüzde okur.
- **Frame modu PiP kısayolları:** "Sol üst / Sağ üst / Sol alt / Sağ alt PiP" → `ClipTransform` custom: scale 0.33, %4 kenar payı, anchor köşe. "Tam ekran"a dönüş.
- Katman bütçe uyarısı: aktif katman > `LayerBudget.previewConcurrentDecoders` ise önizleme üstünde küçük çip: "Önizleme düşük çözünürlükte (3 katman)". Export etkilenmez.
- **Kabul:** şerit sınırı ve sürükle-bırak hedef testi.

#### WP 3.3 — `DecoderAllocator`: export'ta eşzamanlı decoder bütçesi (M ▲▲)
- **Yeni** `export/DecoderAllocator.kt`: export başında plandaki aynı anda aktif sıkıştırılmış kaynak sayısının tepe değeri hesaplanır. İlk `N = profile.maxConcurrent(mime, size)` kaynağa donanım decoder, fazlasına `MediaCodecInfo.isSoftwareOnly` decoder (`c2.android.*`) atanır. Seçim `EncodedSource` açılışına `preferredCodecName` olarak geçer (yeni append-only parametre).
- Açılışta `ERROR_INSUFFICIENT_RESOURCE` (1100) görülürse o kaynak yazılım decoder'ına düşer ve aşama günlüğüne yazılır. MCRAW kaynakları sayılmaz (CPU decode).
- **Kabul:** tepe aktif katman hesabı testi; 1100 sonrası yazılıma düşme testi (sahte fabrika).

### Faz 4 — F3 Zaman yeniden eşleme *(nearest kısmı Faz 1'den bağımsız; blend Faz 1'e bağlı)*

#### WP 4.1 — `ClipTimeMap` ve `TimeMapMath` (L ▲▲▲)
```kotlin
sealed interface SpeedSegment {
    val durationFrames: Double                         // timeline ekseninde, proje ızgarası
    data class Constant(override val durationFrames: Double, val speed: Double) : SpeedSegment   // speed > 0
    data class Ramp(override val durationFrames: Double, val from: Double, val to: Double, val curve: RampCurve) : SpeedSegment
    data class Freeze(override val durationFrames: Double) : SpeedSegment
}
enum class RampCurve { LINEAR, SMOOTH }
enum class FrameInterp { NEAREST, BLEND }
enum class AudioRetime { PRESERVE_PITCH, VARISPEED, MUTE }
data class ClipTimeMap(val segments: List<SpeedSegment>, val reverse: Boolean = false,
                       val frameInterp: FrameInterp = FrameInterp.NEAREST,
                       val audio: AudioRetime = AudioRetime.PRESERVE_PITCH, val version: Int = 1)
```
- **Matematik** (`TimeMapMath`, saf): klip-yerel timeline zamanı `t` (proje karesi), tüketilen kaynak `s(t)` (proje ızgarası birimi, `sourceRange.start`'tan itibaren):
  - Constant: `Δs(τ) = v·τ`
  - Ramp LINEAR: `Δs(τ) = a·τ + (b-a)·τ²/(2d)`
  - Ramp SMOOTH: `x = τ/d`, `Δs(τ) = a·τ + (b-a)·d·(x³ - x⁴/2)`
  - Freeze: `Δs = 0`
  - Segment başı kümülatif `S_k` önceden hesaplanır. `L = s(D)` toplam tüketim, `sourceRange = [start, start+L)`.
- **Örnekleme (D5):** çıkış karesi `k` için `tc = k + 0.5`. İleri: `pos = s(tc) - 0.5`. Ters: `pos = (L - s(tc)) - 0.5`. Nearest `floor(pos + 0.5 + 1e-9)`, `[0, ⌈L⌉-1]`'e kelepçeli. Blend `a = floor(pos)`, `w = pos - a`, `b = min(a+1, last)`. **Kimlik kontrolü:** `v=1` → `pos = k` (kesin).
- `pos` proje ızgarası birimindedir. Kaynak kare indisine çeviri mevcut `TimelineExportPlan` dönüşümüyle (`fpsMeasured`) **aynı fonksiyondan** yapılır (yeni `SourceGridMap.sourceFrameAt(projectPos)` olarak çıkarılır, iki plan da kullanır).
- **Ters eşleme** `timeAt(sourcePos)`: monoton parçalarda ikiye bölme (60 adım), freeze'de ilk `t`.
- **Kenar uzatma** (geçiş tutamakları için): `t < 0` veya `t > D` iken ilk/son segment hızıyla doğrusal dışa uzatma (freeze ise 0).
- **Kabul:** (1) v=1/2/0.5, rampa, freeze, ters için `nearestFrames` altın tablo. (2) 24000/1001 ve 30 fps, 1 saatlik klipte sürüklenme yok (son kare indisi analitik değere eşit).

#### WP 4.2 — Yeniden zamanlanmış klip düzenleme kuralları (L ▲▲▲)
- `TimelineEdit` += `SetClipTimeMap(clipId, timeMap?, ripple: Boolean)`, `FreezeFrameAt(clipId, localFrame, holdFrames)`.
- **Hız değişimi:** tüketilen kaynak `L` korunur, yeni süre `D' = D(L)` (sabit hızda `L/v`). `ripple=true` (ana video şeridinde varsayılan) sonraki klipleri `D'-D` kadar kaydırır. `false` ise ve sonraki klibe çarpıyorsa `D'` boşluğa kelepçelenir (tüketim kısalır).
- **Trim:** çıkış kenarı Δ → son segmentlerden Δ kesilir, `L` ve `sourceRange.end` yeniden hesaplanır. Giriş kenarı Δ → ilk segmentlerden kesilir, `sourceRange.start += s(Δ)` (tersde `end -= `).
- **Split** yerel `t`'de: segment listesi `t`'de bölünür. Sol harita = önek, sağ = sonek. Sağ `sourceRange.start = start + s(t)` (ileri) / tersde sağ parça kaynağın alt kısmı.
- **Bağlı ses:** `SetClipTimeMap` aynı haritayı bağlı ses klibine de uygular (`linkId`/`linkedAudioId` çifti), ayrılmış seste uygulamaz.
- **Freeze:** `FreezeFrameAt` = split + `Freeze(holdFrames)` ekle + ripple. Varsayılan 2 s.
- Geçiş tutamakları `TransitionIntegrity` ile yeniden doğrulanır.
- **Kabul:** hız değişimi + ripple; yeniden zamanlanmış klipte split sonrası iki parçanın kare listesi bölünmemiş klibinkine eşit.

#### WP 4.3 — Ses yeniden zamanlama önbelleği (L ▲▲▲)
- **Sonic** (Apache-2.0) upstream Java kaynağı `third_party/sonic/` altına alınır, `com.ritim.ritimcraw.audio.sonic.SonicFloat` olarak **float** örneklerle çalışacak biçimde uyarlanır (Media3 1.5.1'in `SonicAudioProcessor`'ı 16-bit'le sınırlı; yeni Media3'e bağlılık yaratmamak için). Uyarlama: tampon türü `FloatArray`, `setSpeed`, `setPitch(1f)`, `setRate(1f)`, `writeFloat`, `readFloat`, `flush`.
- **Yeni** `data/timeline/RetimeAudio.kt`:
  ```kotlin
  data class RetimeKey(val sourceId: String, val srcStartSample: Long, val srcEndSample: Long,
                       val timeMapHash: String, val algo: String /* "sonic-f1", "varispeed-1", "mute" */,
                       val sampleRate: Int = 48_000, val channels: Int = 2)
  interface RetimeAudioCache {
      fun lookup(key: RetimeKey): PcmBlockSource?        // hazırsa timeline ekseninde PCM
      fun ensure(key: RetimeKey, job: RetimeJob): Job     // arka planda üret
  }
  class RetimeAudioRenderer(private val source: PcmBlockSource /* 48k float */, private val map: ClipTimeMap) {
      fun render(out: FloatSink, progress: (Float) -> Unit)
  }
  ```
- **Algoritma:** Hedef örnek sayısı mutlak zamanlardan hesaplanır: `N_k = round(T_k · 48000)`, `T_k` segment sınırının klip-yerel saniyesi. PRESERVE_PITCH: sabit segmentte Sonic `setSpeed(v)`. Rampada 10 ms (480 çıkış örneği) dilimler, dilim merkezindeki hızla, akış kesilmeden. Freeze: sessizlik + sınırlarda 5 ms fade. Ters: kaynak PCM dilimi önce ters çevrilir. VARISPEED: mevcut `PolyphaseResampler` oranı `1/v` (rampada dilimli). MUTE: önbellek yok, sessizlik. Sonda toplam örnek `N_total`'a tamamla/kırp, son 5 ms'de yumuşat. `|v| ∉ [0.25, 4]` ise PRESERVE_PITCH otomatik MUTE'a düşer ve UI söyler.
- **Depo:** `projects/<pid>/cache/retime/<sha1(key)>.f32` (iç içe float32) + `.json` başlık. Proje kapanınca kalır, 30 gün kullanılmazsa temizlik (`ExportStorageCleanup` deseni).
- **Mikser entegrasyonu:** `AudioPlan.placementOf` yeniden zamanlanmış klipte kaynağı önbellek `PcmBlockSource`'u yapar, eşleme kimlik (klip-yerel örnek = önbellek örneği). Önbellek yoksa önizlemede o klip sessiz + "ses hazırlanıyor" rozeti. Export ses kolu önce `ensure(...).join()` bekler.
- **Kabul:** (1) v=2 sabitte çıkış örnek sayısı kesin `N_total`. (2) Rampa sınırında süreksizlik yok (ardışık örnek farkı eşik altı, sentetik sinüs). (3) Önbellek anahtarı harita değişince değişir.

#### WP 4.4 — Ters oynatma, sıkıştırılmış kaynaklar (L ▲▲▲)
- **Yeni** `export/DescendingFrameAccess.kt`. Bir sıkıştırılmış kaynakta plan azalan kare istiyorsa: `SyncIndex` (MediaExtractor ile bir kez çıkarılan sync PTS listesi) → hedefi kapsayan GOP → `ReverseStrategy.choose(gopFrames, frameBytes, budget)`:
  - `gopFrames·frameBytes ≤ budget` (varsayılan 192 MB): GOP bir kez ileri çözülür, kareler halkada tutulur, ters sırayla verilir.
  - Aksi: GOP `W = budget/frameBytes` pencerelerle birden çok geçişte çözülür (ilk geçiş son W kare, sonraki geçiş öncekiler…). Maliyet `O(gop²/W)`, export için kabul.
  - Android 14+ `BUFFER_FLAG_DECODE_ONLY` ile istenmeyen kareler yüzeye çıkmadan çözülür.
- MCRAW ve DNG dizisi kare kare rastgele erişimli, ek iş yok.
- **Önizleme:** uzun GOP + UHD + ters klipte önizleme aynı stratejiyle ama düşük bütçeyle (64 MB) çalışır. Akıcı değilse klip çipinde "Ters önizleme için proxy önerilir" ve mevcut proxy üretimine kısayol.
- **Kabul:** sahte decoder ile tek geçiş ve çok geçiş stratejilerinde kare sırası doğru.

#### WP 4.5 — Frame blend (LAYERED) (M ▲▲)
- `FrameSamples.Blend` koşularında `LayeredFrameExecutor` iki kaynak kareyi develop eder (önbellekten), `compositor.drawBlendPair(a, b, w)` lineer karıştırır. Bir sonraki çıkış karesi aynı çiftin birini yeniden kullanır (`LayerFrameCache`).
- Sahne kesimi koruması: klip sınırında komşu klibe karışma yok (çift aynı klibin kaynağından).
- **Kabul:** w=0 → a, w=1 → b (ikizde).

#### WP 4.6 — Hız UI'ı (L ▲▲)
- Klip seçeneklerinde **Hız sheet'i** (`SpeedSheet.kt`):
  - "Sabit" sekmesi: hazır değerler 0.25 / 0.5 / 1 / 1.5 / 2 / 4, log ölçekli kaydırıcı 0.1×–8×, "Ters", "Kare karıştırma", ses modu (Perde korunur / Bant hızı / Sessiz), "Sonrakileri kaydır".
  - "Rampa" sekmesi: segment listesi + basit eğri görünümü (x = timeline, y = hız, log). Hazırlar: "Hızlan" (1→3), "Yavaşla" (3→1), "Mermi" (1→0.2 tut→1). Segment sınırları sürüklenebilir, kare kare haptik.
- Toolbar: "Kareyi dondur" (playhead'de, 2 s).
- Klip gövdesinde rozetler: `2×`, rampa simgesi, ters ok, dondurma simgesi.
- **Kabul:** sheet modeli → `ClipTimeMap` dönüşümü testi.

### Faz 5 — F2 Animasyonlu başlıklar *(Faz 1.5'e bağlı)*

#### WP 5.1 — Başlık modeli ve animatör (M ▲▲)
```kotlin
data class StrokeSpec(val widthEm: Float = 0.06f, val colorSrgb: Long = 0xFF000000)
data class ShadowSpec(val dxEm: Float = 0.03f, val dyEm: Float = 0.05f, val blurEm: Float = 0.12f, val colorSrgb: Long = 0x99000000)
data class BoxSpec(val colorSrgb: Long = 0x99000000, val paddingEm: Float = 0.35f, val cornerEm: Float = 0.2f)
data class TitleStyle(
    val fontFamily: String = "inter", val weight: Int = 700, val italic: Boolean = false,
    val sizeFraction: Float = 0.08f,                // tuval yüksekliği kesri
    val colorSrgb: Long = 0xFFFFFFFF, val letterSpacingEm: Float = 0f, val lineHeight: Float = 1.15f,
    val align: TitleAlign = TitleAlign.CENTER, val maxWidthFraction: Float = 0.8f,
    val position: NormPoint = NormPoint(0.5, 0.5), // metin bloğunun merkezi, tuval kesri
    val stroke: StrokeSpec? = null, val shadow: ShadowSpec? = null, val box: BoxSpec? = null, val version: Int = 1,
)
enum class TitleAnimType { NONE, FADE, BLUR, LETTER_BY_LETTER, TYPEWRITER, SLIDE_UP, SLIDE_DOWN, SLIDE_LEFT, SLIDE_RIGHT, SCALE_UP, SCALE_DOWN }
data class AnimSpec(val type: TitleAnimType, val durationFrames: Int, val easing: Easing = Easing.EASE_OUT,
                    val staggerFrames: Float = 2f, val distanceFraction: Float = 0.06f, val cursor: Boolean = false)
data class TitleAnimation(val enter: AnimSpec? = null, val exit: AnimSpec? = null)
```
- `TimelineClip` += `titleStyle: JsonValue?`, `titleAnimation: JsonValue?` (TEXT klipleri). `text` alanı mevcut.
- **`TitleAnimator.evaluate(anim, k, n, graphemeCount, fontPx): TitleFrameState`** (saf):
  - Giriş `e = ease(clamp((k+0.5)/enterDur, 0, 1))`, çıkış `x = ease(clamp((n-(k+0.5))/exitDur, 0, 1))`, görünürlük `v = min(e, x)`.
  - FADE `α = v` · BLUR `α = v`, `blur = (1-v)·0.4·fontPx` · SLIDE_UP `ty = +(1-v)·dist` (aşağıdan gelir), DOWN `-`, LEFT `tx = +(1-v)·dist`, RIGHT `-` · SCALE_UP `s = 0.6+0.4v` · SCALE_DOWN `s = 1.4-0.4v`.
  - LETTER_BY_LETTER: `glyphDur = max(1, enterDur-(G-1)·stagger)`; grafem g için `e_g = ease(clamp(((k+0.5)-g·stagger)/glyphDur, 0, 1))`, `α_g = e_g`, `dy_g = (1-e_g)·0.3·fontPx`. Çıkış ters sırada aynı formül.
  - TYPEWRITER: `reveal = floor(e·G)` grafem tam görünür. İmleç açıksa 2 Hz yanıp söner. Çıkış silme (sondan başa).
  ```kotlin
  data class TitleFrameState(val alpha: Float, val tx: Float, val ty: Float, val scale: Float, val blurPx: Float,
                             val graphemeAlpha: FloatArray?, val graphemeDy: FloatArray?, val revealCount: Int?, val cursorOn: Boolean)
  ```
- **Kabul:** her tip için giriş başı/sonu durum testi; LETTER_BY_LETTER grafem zamanlaması testi.

#### WP 5.2 — Yerleşim, grafem kutuları, rasterleştirme (L ▲▲)
- **`TitleLayoutEngine`** (Android): `StaticLayout.Builder(text, paint, widthPx)`, `textSize = sizeFraction·canvasH`, `letterSpacing`, `setLineSpacing(0, lineHeight)`, hiza. Typeface: `inter` → paketlenmiş **Inter Variable** (OFL, `res/font/inter_variable.ttf`), `Typeface.Builder.setFontVariationSettings("'wght' $weight")`. `serif`/`mono` → sistem.
- Grafemler: `android.icu.text.BreakIterator.getCharacterInstance(locale)` → `[start,end)` dizisi. Kutular: `layout.getSelectionPath(start, end, path)` → `RectF` (RTL ve karma yön doğru). Sonuç `TitleLayout(widthPx, heightPx, graphemeStarts: IntArray, graphemeBounds: FloatArray /* 4 × G */)`.
- **`TitleRasterizer`**: dolgu = `max(stroke, shadow.blur+|d|, maxBlur)`. Sırayla kutu, gölge (`setShadowLayer`), kontur (`STROKE`), dolgu çizilir → `ARGB_8888` premultiplied sprite. Önbellek anahtarı `(clipId, text, styleHash, canvasH)`.
- **Kare başına kompozisyon** core'a: `GraphicsOver.h` += `composeGlyphs(sprite, glyphRects, alpha[], dy[], reveal, out)` ve `boxBlur3(rgba, w, h, radius)` (3× kutu ≈ Gauss). Sprite boyutunda çalışır.
- **Kabul:** grafem sayısı fixture'ları (`İıŞşĞğ`, `👍🏽`, `🇹🇷`, `👨‍👩‍👧‍👦`, karma LTR/RTL) testi (Robolectric yok, ICU JVM'de `com.ibm.icu` yerine JDK `BreakIterator` ile eşdeğer saf mantık testi, cihaz farkı §9).

#### WP 5.3 — Başlık render: export + önizleme (M ▲▲)
- Export: `TimelineRenderPlan.titles` → her çıkış karesinde aktif başlıklar için `TitleAnimator` → `composeGlyphs` → `boxBlur3` (gerekirse) → `GraphicsOver.graphicsOver16/8` (D4 grafik beyazı). Başlık varsa proje LAYERED yoldadır.
- Önizleme: **`TitleOverlay`** composable (tuval kutusunun `overlay` yuvasında, `CaptionPreviewOverlay` gibi). Aynı `TitleLayout` + `TitleFrameState`. Grafem başına `clipRect + translate + alpha`, blur için `RenderEffect.createBlurEffect`. Sözleşme: yerleşim ve durum aynı. Piksel eşliği §9'da.
- **Kabul:** aynı kare için export ve önizlemenin aynı `TitleFrameState`'i kullandığı testi.

#### WP 5.4 — Başlık UI'ı (L ▲▲)
- Ekle menüsü (Video / Ses / Resim) += **Başlık**: TEXT şeridine playhead'de 3 s klip.
- **Başlık sheet'i** (`TitleSheet.kt`): metin alanı · Stil (font, ağırlık, boyut, renk seçici, kontur, gölge, kutu, hiza, en fazla genişlik) · Animasyon (giriş/çıkış tip çipleri, süre, easing, gecikme, imleç). Değişiklikler canlı önizlenir ve tek undo adımıdır (sheet kapanınca).
- Önizlemede başlığı sürükle/pinch (Frame modu deseni) → `position` ve `sizeFraction`.
- **Kabul:** sheet modeli → wire dönüşümü testi.

### Faz 6 — F5 DCP kamera profili *(Faz 0'a bağlı, timeline fazlarından bağımsız)*

#### WP 6.1 — `Dcp` çekirdeği: ayrıştırma ve renk çözümü (XL ▲▲▲)
**Yeni** `core/include/rawedit/Dcp.h` + `src/Dcp.cpp` (desktop'ta test edilir):
```cpp
struct HsvTable {                 // DNG ProfileHueSatMap / ProfileLookTable
    int hueDiv = 0, satDiv = 0, valDiv = 1;
    int encoding = 0;             // 0 lineer, 1 sRGB (V ekseni)
    std::vector<float> data;      // giriş başına {hueShiftDeg, satScale, valScale}; spec sırası (dış: value, orta: hue, iç: saturation)
    bool empty() const { return hueDiv == 0; }
};
struct DcpIlluminant { int code = 0; float customXy[2] = {0, 0}; bool custom = false; }; // IlluminantData1/2/3
struct DcpProfile {
    std::string name, copyright, calibrationSignature, uniqueCameraModel;
    int embedPolicy = 0, defaultBlackRender = 0;
    int illuminantCount = 0;                       // 1, 2 veya 3
    DcpIlluminant illuminant[3];
    float colorMatrix[3][9]; bool hasForward = false; float forwardMatrix[3][9];
    HsvTable hueSat[3]; HsvTable look;
    std::vector<float> toneCurve;                  // (x,y) çiftleri
    float baselineExposureOffset = 0.0f;
    uint32_t unsupported = 0;                      // bit 0 RGBTables(52543), 1 PGTM(52525), 2 PGTM2(52544), 3 HDR overrange
};
Result<DcpProfile> parseDcp(const uint8_t* bytes, size_t size);        // "IIRC" sihirli başlık (II + 0x4352)
Result<DcpProfile> profileFromDngIfd(const TiffIfd& ifd0);             // F6: DNG'nin gömülü renk etiketleri

struct WhiteSpec { enum class Kind { AsShotNeutral, Xy, TempTint } kind; float neutral[3]; float xy[2]; float tempK, tint; };
struct DcpOptions { bool useLook = false, useTone = false, useExposureOffset = true; };
struct DcpSolution {
    float xy[2], cct, tint; float weights[3];
    float cameraToXyzD50[9];       // WB dahil (ForwardMatrix yolu) — Develop artık ayrıca asShotNeutral'a bölmez
    HsvTable hueSat;               // ağırlıklarla karıştırılmış tek tablo
    const HsvTable* look;          // seçeneğe göre
    std::vector<float> toneLut;    // 4096 giriş, ProfileToneCurve spline'ı
    float exposureGain;            // 2^(BaselineExposureOffset)
    uint32_t unsupported;
};
Result<DcpSolution> solveDcp(const DcpProfile&, const RawMeta& meta, const WhiteSpec&, const DcpOptions&);
void applyHueSatMapProPhoto(const HsvTable&, float* rgbLinearProPhoto, size_t pixelCount);   // RefBaselineHueSatMap
void applyRgbTone(const std::vector<float>& toneLut, float* rgb, size_t pixelCount);           // RefBaselineRGBTone
```
- **Ağırlık:** 2 aydınlatıcı: `m = 1/T`. `T1 < T2` sıralanır. `w1 = clamp((m - m2)/(m1 - m2), 0, 1)`, `w2 = 1 - w1`. 3 aydınlatıcı: araştırma F1-3 formülü (`p = (tint/200, min(1500/T, 1))`, `u_i = 1/(|p-p_i|²+1e-8)`, normalize, `SmoothStep`, `clamp((u-0.02)/0.98)`, tekrar normalize).
- **Beyaz noktası:** `AsShotNeutral` → SDK `NeutralToXY` yinelemesi (D50'den başla, en çok 30 tur, `|Δx|+|Δy| < 1e-7`, salınımda son iki tahminin ortalaması). `TempTint` → Robertson yöntemiyle `xy`. `CCT/tint` SDK `dng_temperature` sabitleriyle (Robertson izoterm tablosu, tint ölçeği SDK'deki değer, golden testle doğrulanır).
- **Kamera → XYZ D50:** ForwardMatrix varsa `n_ref = (AB·CC)⁻¹·n`, `C = FM · diag(n_ref)⁻¹ · (AB·CC)⁻¹`. Yoksa `M(xy)⁻¹` + Bradford(xy → D50). `CC` yalnız `CameraCalibrationSignature == ProfileCalibrationSignature` ise, aksi birim.
- **HSV (SDK tanımı):** `h ∈ [0,6)`, `s = (max-min)/max`, `v = max`. Arama: `hS = h·hueDiv/6` (hue sarmalı), `sS = s·(satDiv-1)`, `vS = (enc==1 ? sRGBenc(min(v,1)) : v)·(valDiv-1)`. Trilineer. Uygulama: `h += hueShift·6/360`, `s = min(s·satScale, 1)`, `v *= valScale`.
- Sıra (D8, scene-referred): kamera → XYZ D50 → **ProPhoto lineer** → HueSatMap → `×exposureGain` → [LookTable] → [ToneCurve] → ProPhoto → XYZ D50 → Bradford D50→D65 → çalışma gamutu (DWG, mevcut `ColorModel` matrisleri).
- **Kabul (3 test):** (1) sentetik DCP parse round-trip (fixture yazıcısıyla). (2) 2 ve 3 aydınlatıcı ağırlık + `NeutralToXY` golden JSON'a ≤ 1e-5. (3) HueSatMap hue sarma dikişinde süreklilik (h=5.999 ve 0.001 komşu sonuç).

#### WP 6.2 — Golden üretici aracı (M ▲▲)
- `tools/dng-sdk-golden/`: CMake projesi. AOSP `platform/external/dng_sdk`'yi araştırmadaki 1.7.1 commit'ine sabitleyip **repo dışına** (`~/.ritimcraw-dev/dng-sdk/`) indirir, derler. Küçük program fixture DCP + neutral listeleri için `xy, cct, tint, weights, cameraToXyzD50, örnek RGB → HueSatMap sonucu` yazar → `core/tests/fixtures/dcp-golden/*.json` (yalnız sayılar repoya girer).
- **Kabul:** araç yerelde koşar, JSON'lar commit'lenir. 6.1 testleri bu JSON'ları okur.

#### WP 6.3 — Develop entegrasyonu: CPU (L ▲▲▲)
- `Develop.h`: `Grade` += `const DcpRenderParams* dcp = nullptr` (null = bugünkü yol, bit-özdeş).
- `Develop.cpp`: `dcp != null` iken aşama 5 (WB bölme) ve 6 (matris) yerine `cameraToXyzD50` → ProPhoto → `applyHueSatMapProPhoto` → kazanç → [look] → [tone] → çalışma gamutu. **Aşama 16–17 (kullanıcı WB) atlanır**: kullanıcı sıcaklık/tint değeri `WhiteSpec::TempTint` olarak çözücüye gider (DNG uyumlu WB). Highlight reconstruction (aşama 3) kamera RGB'sinde değişmeden kalır.
- `DcpRenderCache` (çekirdek): anahtar `(profileId, beyaz (1 K / 0.1 tint yuvarlama), options)`, çözüm bir kez hesaplanır.
- **Kabul:** `dcp=null` ile tüm mevcut develop testleri bit-özdeş. Kimlik DCP'si (birim matris, boş tablo) mevcut sonuca 1 LSB içinde.

#### WP 6.4 — Develop entegrasyonu: GPU (L ▲▲▲)
- `GlesShaderSources` develop zincirine `DCP_BLOCK` (uniform blok `camToProPhoto mat3`, `proPhotoToWorking mat3`, `evGain`, bayraklar, `hsDims`, `hsEncoding`) ve `sampler3D uHueSat` + `sampler3D uLook` + `sampler2D uToneLut`.
- **Doku düzeni:** `RGBA16F` 3D, genişlik `hueDiv+1` (hue 0 sütunu sona kopyalanır), yükseklik `satDiv`, derinlik `valDiv`. `GL_LINEAR`, `CLAMP_TO_EDGE`. Koordinat `u = (hS+0.5)/(hueDiv+1)`, `v = (sS+0.5)/satDiv`, `w = (vS+0.5)/valDiv`. Böylece donanım trilineeri sarma dikişinde de doğru. `valDiv=1` → derinlik 1.
- `GpuParity` += `dcpParity` vakası (cihazda, §9).
- `GlesShaderValidator` güncellenir.
- **Kabul:** shader metni validator'dan geçer. CPU ↔ GPU doku koordinat formülü ortak sabitlerden üretilir (tek kaynak testi).

#### WP 6.5 — Profil deposu, seçim ve UI (M ▲▲)
- **`data/CameraProfileStore.kt`**: `files/profiles/dcp/<sha256>.dcp` + `index.json` (`id, name, uniqueCameraModel, illuminants, hasLook, hasTone, unsupported, importedAt`). İçe aktarma SAF ile (`*.dcp`), native `parseDcp` ile doğrulanır.
- Grade ağacı (GradeV2, kayıpsız `JsonValue`) += `inputProfile: { id, look, tone, exposureOffset }`. Klip grade snapshot'ı kütüphane grade'inden kopyalandığı için timeline klipleri profili otomatik devralır ve klip bazında değiştirebilir.
- **UI:** Kütüphane düzenleyicisi Light sekmesinin üstünde "Kamera profili" satırı → sheet: "Gömülü (kamera)" + içe aktarılmış profiller. Eşleşme ipucu: `UniqueCameraModel` ↔ `ContainerIdentity` modeli ("Bu klibin kamerası için" rozeti). Seçenekler: Look tablosu, Ton eğrisi, Pozlama ofseti. `unsupported` bitleri için uyarı: "Bu profildeki RGBTables etkisi uygulanmıyor."
- **DNG export'ta gömme** (`DngWriter` += profil etiketleri): `embedPolicy` izin veriyorsa (0 = izin, 1 = aynı kopya, 2 = yalnız bu dosya, 3 = kopyalanamaz → gömülmez) seçili DCP'nin matris/tablo etiketleri DNG ve CinemaDNG'ye yazılır. Masaüstü düzenleyici aynı rengi görür.
- **Kabul:** depo içe aktarma/silme testi; grade wire round-trip.

### Faz 7 — F6 DNG / CinemaDNG dizisi *(WP 6.1'e bağlı: gömülü renk etiketleri aynı çözücüden geçer)*

#### WP 7.1 — `Source` arka uç ayrımı (L ▲▲▲)
- `core/src/Source.cpp`: `SourceImpl` → soyut `SourceBackend` (`frameCount, frameInfo, readFrame, rawMeta, containerIdentity, noiseProfile, audioInfo, readAudio, sensorOrientationDeg, reopenIndependentFd`). `McrawBackend` bugünkü motioncam kodunu sarar. **`Source` genel API'si değişmez.**
- `static Result<std::unique_ptr<Source>> Source::openDngSequence(std::unique_ptr<FrameFileProvider>, const DngSequenceSpec&)`.
  ```cpp
  struct FrameFileProvider { virtual ~FrameFileProvider() = default;
      virtual size_t count() const = 0;
      virtual int openFrame(size_t i) = 0;          // sahibi çağıran; -1 = eksik dosya
      virtual int64_t frameNumber(size_t i) const = 0; };
  struct DngSequenceSpec { double fps; GapPolicy gaps /* Hold, Black */; std::vector<int32_t> slotToFile; /* -1 = eksik */ };
  ```
- **Kabul:** tüm mevcut desktop testleri değişmeden geçer (bit-özdeşlik). DNG arka ucu için 1 test (fixture dizi, 3 kare + 1 eksik slot, Hold).

#### WP 7.2 — `DngReader` + `Lj92` (XL ▲▲▲)
- **Yeni** `core/include/rawedit/DngReader.h`, `Lj92.h`:
  ```cpp
  struct DngFrameLayout { int width, height; int bitsPerSample; int compression; bool tiled; int tileW, tileH;
      std::vector<uint64_t> offsets, byteCounts; CfaPattern cfa; Rect activeArea; Rect defaultCrop;
      std::vector<uint16_t> linearization; float black[4]; float white; int photometric; };
  Result<DngFrameLayout> probeDng(int fd, DngColorTags* colorOut, DngTimeTags* timeOut);
  Result<void> readDngCfa(int fd, const DngFrameLayout&, std::vector<uint16_t>& out, std::vector<uint8_t>& scratch);
  Result<void> readDngCfaFromMemory(const uint8_t* file, size_t size, const DngFrameLayout&, std::vector<uint16_t>& out);
  ```
- TIFF: II/MM, IFD zinciri, `SubIFDs` (330); RAW IFD = `NewSubfileType == 0`. `PhotometricInterpretation` 32803 (CFA) zorunlu, 34892 LinearRaw → `Unsupported("LinearRaw v1'de yok")`. `Compression` 1 ve 7; 34892/52546/8 → açık hata.
- Sıkıştırmasız: 8/10/12/14/16 bit, DNG kuralı (büyük-endian bit sırası, satır sonu dolgu yok), NEON açıcı.
- **LJ92** (`Lj92.cpp`): SOI, DHT, SOF3, SOS, (DRI/RST), EOI. Predictor 1–7, point transform `Pt`, 1–4 bileşen. JPEG ızgarası (`jpegW · comps` örnek/satır) tile/strip ızgarasına satır-ana sırayla eşlenir (CinemaDNG'nin yarı genişlik × 2 bileşen düzeni dahil). Tile dolgusu kırpılır. Tile başına paralel (`Parallel.h`).
- `LinearizationTable`, `BlackLevel` (+`BlackLevelRepeatDim`, `BlackLevelDeltaH/V`) → CFA yuvası başına siyah, `WhiteLevel`, `ActiveArea`, `DefaultCropOrigin/Size`. `OpcodeList1/2/3` görülürse v1'de uygulanmaz, `FrameInfo` uyarısı.
- **Kabul:** (1) sıkıştırmasız 12/14/16 bit fixture'ları `DngWriter` çıktısıyla bit-özdeş okunur. (2) LJ92 test kodlayıcısı ile predictor 1 ve 6, 2 ve 4 bileşen, tile'lı fixture bit-özdeş.

#### WP 7.3 — İndeksleme, kalıcı indeks, kaynak türü (L ▲▲)
- `SourceKind` += `DNG_SEQUENCE` (`SourceKinds.kt`, wire `"DNG_SEQUENCE"`). Eski build bilmediği türü bugünkü kurala göre karantinaya alır.
- **`DngSequenceIndexer`** (Android): `ACTION_OPEN_DOCUMENT_TREE` → `takePersistableUriPermission` → `DocumentsContract.buildChildDocumentsUriUsingTree` + tek sorgu, projeksiyon `DOCUMENT_ID, DISPLAY_NAME, MIME_TYPE, SIZE, LAST_MODIFIED`. Sonuç mevcut saf `DngSequence.kt` modeline (ad kuralı, boşluk/çift, WAV bağlama) verilir. Birden çok dizi bulunursa kullanıcı seçer.
- İlk, orta ve son kare `probeDng` ile okunur (boyut/CFA/sıkıştırma tutarlılığı). Tam tutarlılık taraması arka planda, iptal edilebilir.
- **`DngSequenceIndex`** ikili dosya `sources/<sourceId>/dngseq.idx`: başlık (sürüm, treeUri, kare sayısı, fps num/den, w, h, cfa, compression, timecode başlangıcı, gap policy) + giriş tablosu (`frameNumber int64, docIdOffset int32, size int64, mtime int64`) + docId dize havuzu. 10.000 karede ≈ 1 MB.
- **`DngSequenceFdProvider`** (Kotlin, JNI geri çağrısı `openFrame(i)`): `ContentResolver.openFileDescriptor(uri, "r").detachFd()`.
- fps: `FrameRate` (51044) etiketi varsa o, yoksa kullanıcıya sorulur (varsayılan 24, 23.976/25/29.97/30 seçenekleri).
- **Kabul:** indeks dosyası round-trip; çok dizili klasörde gruplama testi.

#### WP 7.4 — Ön okuma ve oynatma (M ▲▲)
- Native `DngPrefetcher`: 2 IO iş parçacığı, oynatma yönünde sıradaki dosyaları **tamamen belleğe** okur (halka, bütçe `min(256 MB, maxMemory/4)`), decode motor iş parçacığında `readDngCfaFromMemory` ile. Seek'te halka temizlenir. Ters oynatmada yön tersine döner.
- Ölçüm alanları `PlaybackTrace`'e: open ms, read MB/s, decode ms, düşen kare.
- Bütçe aşımında (okuma hızı < gereken) oynatma kademesi düşer, kullanıcıya "Bu klasörden akıcı oynatma için proxy oluşturun" önerisi (mevcut proxy sistemi DNG dizisini `Source` üzerinden okuyabildiği için ek iş yok).
- **Kabul:** sahte okuyucuyla halka bütçe/seek testi.

#### WP 7.5 — Timecode ve WAV eşleme (M ▲▲)
- **`CinemaDngTimecode`** (saf Kotlin): `TimeCodes` (51043) 8 baytlık SMPTE BCD → `hh:mm:ss:ff` + drop-frame bayrağı. `ReelName` (51081).
- **`BwfReader`**: WAV `bext` chunk → `TimeReference` (64-bit örnek). Ofset `t_audio = TimeReference/Fs`, `t_video = timecode saniyesi`, `offset = t_audio - t_video` (24 saat taşması ele alınır).
- WAV bulunursa mevcut ses içe aktarımıyla AUDIO kaynağı olur ve klibe **ATTACHED** ses olarak ofsetle bağlanır. BWF yoksa ofset 0 + "Senkronu doğrula" ipucu (aynı gövde adı ve süre eşleşmesi öneri olarak).
- **Kabul:** BCD timecode ve BWF ofset testi.

#### WP 7.6 — İçe aktarma UI'ı (M ▲)
- Medya paneli ve kütüphane içe aktarma: "DNG dizisi (klasör)". İndeksleme ilerlemesi, bulunan diziler listesi (ad, kare sayısı, boşluk sayısı, çözünürlük, sıkıştırma, fps). Desteklenmeyen sıkıştırma açıkça yazılır.
- Kütüphane satırı türü "DNG dizisi". Düzenleyici, export, CinemaDNG export ve proxy `Source` API'si üzerinden çalışır.
- Eksik kare politikası (Tut / Siyah) kaynak ayarlarında.
- **Kabul:** satır modeli testi.

### Faz 8 — F8 Profesyonel codec'ler *(WP 0.4'e bağlı)*

#### WP 8.1 — Minimal FFmpeg derlemesi (M ▲▲)
- `tools/build-ffmpeg-android.sh`: FFmpeg **8.0 serisi** (etiket commit'i betikte sabit), NDK `30.0.16248370` (projedeki), `--target-os=android --arch=aarch64 --enable-cross-compile --disable-everything --disable-programs --disable-doc --disable-network --disable-autodetect --enable-avcodec --enable-avformat --enable-avutil --enable-encoder=prores_ks,pcm_s16le,pcm_s24le --enable-muxer=mov --enable-neon --enable-pic --enable-static --disable-shared`. **`--enable-gpl` yok** (LGPL).
- Çıktı: `third_party/ffmpeg-min/{include/, lib/arm64-v8a/*.a, BUILD_INFO.txt, LICENSE.LGPL}`. `app/src/main/cpp/CMakeLists.txt` statik bağlar.
- **Kabul:** betik iki kez çalıştırılınca aynı `BUILD_INFO` (sürüm + configure satırı). APK derlenir, boyut farkı rapora.

#### WP 8.2 — `Yuv422` dönüştürücü + ProRes yazıcı (L ▲▲▲)
- **Core** `Yuv422.h`: `rgb16ToYuv422p10(const uint16_t* rgb, int w, int h, Matrix m /* Bt709, Bt2020Ncl */, Range r /* Limited */, uint16_t* y, uint16_t* cb, uint16_t* cr)`. Kroma yatay 2:1, `[1,2,1]/4` süzgeç (sol-eş konumlu). `rgb8ToYuv422p10` (SDR). `rgb16ToYuv444p10` (4444). NEON. Desktop testi.
- **Native** `app/src/main/cpp/prores/ProResEncoder.{h,cpp}`:
  ```cpp
  struct ProResConfig { int w, h; int rateNum, rateDen; int profile; /* 1 LT, 2 Std, 3 HQ, 4 4444, 5 4444XQ */
      int primaries, trc, matrix; /* CICP */ bool hdrStatic; uint16_t mdcv[10]; uint32_t maxCll, maxFall;
      int audioRate, audioChannels, audioBits /* 16 | 24 */; int threads; };
  class ProResEncoder { public:
      static Result<std::unique_ptr<ProResEncoder>> open(int fd, const ProResConfig&);  // özel AVIOContext: write/seek -> fd
      Result<void> writeVideo(const uint16_t* y, const uint16_t* cb, const uint16_t* cr, int64_t ptsFrames);
      Result<void> writeAudio(const int32_t* interleaved, int frames, int64_t ptsSamples);
      Result<void> finish(); };
  ```
  `prores_ks` seçenekleri: `profile`, `vendor=apl0`, `bits_per_mb` varsayılan. `AVCodecContext.color_*` CICP, `colr` `nclc` MOV'da. HDR'de `AV_PKT_DATA_MASTERING_DISPLAY_METADATA` ve `AV_PKT_DATA_CONTENT_LIGHT_LEVEL` yan verileri. Ses `pcm_s24le` (varsayılan) 48 kHz. `av_interleaved_write_frame`. Çıkış `out.partial` (app depolaması, seekable), bitince yeniden adlandırma (mevcut `ExportStaging`).
- **Kotlin** `export/ProResMediaWriter.kt : Mp4MediaWriter`: aynı exporter döngüsüne takılır. SDR 8-bit RGB veya 16-bit teslim karesi alır, `Yuv422` ile çevirir, JNI'ye verir. Kodlama 1 kare gecikmeli çift tamponla (dönüştürme ve kodlama örtüşür).
- `ExportCodec` += `PRORES(mime = "video/x-prores-internal")` (yalnız iç tanım). Kapsayıcı MOV, uzantı `.mov`, MediaStore MIME `video/quicktime`.
- Boyut tahmini: Apple beyaz kağıdındaki hedef bit hızı tablosu (`ProResRates.kt`, 1080p/UHD × 24/25/30/50/60 × profil). Boş alan < tahmin × 1.1 → uyarı.
- **Kabul:** `Yuv422` gri rampa ve BT.2020 matris testi (desktop). Kotlin adaptörünün sahte JNI ile kare/ses sırası testi.

#### WP 8.3 — APV (API 36+) (L ▲▲▲)
- Kapı: `Build.VERSION.SDK_INT >= 36`. Altında seçenek gösterilmez.
- **Donanım:** `MediaCodecMp4Writer` MIME parametresi alacak şekilde genelleşir (append-only). `MIMETYPE_VIDEO_APV`, APV 422-10 profili, giriş `COLOR_FormatYUVP210` (16-bit sözcük, üst 10 bit) `Yuv422` çıktısından paketlenir. Surface girişi v1'de yok (timeline 10-bit yolu zaten tampon).
- **Yazılım yedeği:** `third_party/openapv/` (v1.1.3.0, BSD-3, `tools/build-openapv-android.sh`). Native `ApvSoftEncoder` (`oapve_create/encode/...`) erişim birimleri üretir. `MediaMuxer` (MPEG_4, API 36) `MediaFormat("video/apv")` + `csd-0` (APV decoder configuration record, OpenAPV meta yardımcılarıyla) ile yazılır.
- Seçim: `EncoderTrialProbe.bestFor(APV intent)` → donanım geçerse donanım, değilse yazılım denemesi (decode-back `c2.android.apv.decoder` ile). İkisi de geçmezse seçenek gerekçeyle kapalı.
- **Kabul:** P210 paketleme testi (bit konumu). Seçim mantığı testi (sahte prob sonuçları).

#### WP 8.4 — Export sheet entegrasyonu (M ▲)
- Codec listesi: H.264 · HEVC · **ProRes (.mov)** [LT / 422 / 422 HQ / 4444] · **APV (.mp4)** [rozet: "Donanım" / "Yazılım (yavaş)" / "Bu cihazda yok"].
- ProRes/APV'de bit hızı kontrolleri gizlenir (kalite profil ile). Tahmini boyut ve dakika başı GB gösterilir.
- HDR seçimleri (HLG/PQ) her iki codec'te. Renk etiketleri `HdrDelivery` ile aynı kaynaktan.
- **Kabul:** sheet modeli kural testi (ProRes seçilince bitrate gizli, HDR seçenekleri doğru).

### Faz 9 — F9 HDR fotoğraf *(9.3 yalnız WP 0.2 geçerse)*

#### WP 9.1 — Still rendition servisi (M ▲▲)
- **Yeni** `export/StillRenditionService.kt`: kaynak (kütüphane klibi + kare, ya da timeline + çıkış karesi) → çalışma karesi (mevcut develop + grade; timeline'da `LayeredFrameExecutor`/legacy) → iki çıktı: **SDR** (`projectToDisplay`, 8-bit sRGB) ve **HDR** (`projectToHdr`, 16-bit HLG ya da PQ, BT.2020). Kütüphane yolu tek klip HDR export'unun kullandığı aynı fonksiyonları çağırır.
- **Kabul:** sahte stage ile iki çağrının aynı çalışma karesini aldığı testi.

#### WP 9.2 — Ultra HDR JPEG (M ▲▲)
- **`UltraHdrWriter`**: SDR RGB8 → `YUV_420_888` sıkı düzen (mevcut `Yuv.cpp` I420, tam aralık JPEG matrisi), HDR 16-bit → `YCBCR_P010` (mevcut `Yuv10`). `YuvImage(sdr, YUV_420_888, w, h, strides, ColorSpace.get(SRGB))`, `YuvImage(hdr, YCBCR_P010, w, h, strides, ColorSpace.get(BT2020_HLG | BT2020_PQ))` → `hdr.compressToJpegR(sdr, quality, stream)`. API 35+ platform ISO + XMP yazar.
- EXIF: yön, tarih, `Software = "Ritimcraw"`.
- Yedek (yalnız gerekirse, ayrı WP 9.5): libultrahdr v2.0.2 `uhdr_*`.
- **Kabul:** boyut/stride hesaplama testi (P010 satır adımı, çift boyut kuralı).

#### WP 9.3 — 10-bit AVIF (M ▲▲▲)
- `androidx.heifwriter:heifwriter:1.2.0` `AvifWriter.Builder(fd, w, h, INPUT_MODE_BUFFER).setHighBitDepthEnabled(true).setQuality(q)`. Girdi P010.
- Önce `EncoderTrialProbe` (AV1 intent, decode-back: bit derinliği + CICP + rampa). Geçmezse seçenek gizli.
- **Kabul:** seçim kuralı testi.

#### WP 9.4 — Fotoğraf export sheet'i (M ▲)
- Biçimler: JPEG (SDR) · **Ultra HDR JPEG** (HLG/PQ seçimi, kalite) · **AVIF 10-bit HDR** (varsa) · PNG 16 (mevcut) · DNG (mevcut) · **Birleşik DNG** (F10).
- **Kabul:** biçim → seçenek görünürlüğü testi.

### Faz 10 — F10 Kare birleştirme *(Faz 0'a bağlı)*

#### WP 10.1 — `BlockMatch` çıkarımı (M ▲▲)
- `Temporal.cpp` içindeki proxy piramidi, SAD blok araması, ileri/geri tutarlılık ve alt-piksel parabol uydurma `core/include/rawedit/BlockMatch.h` + `src/BlockMatch.cpp`'ye taşınır. `Temporal` bunları çağırır.
- **Kabul:** tüm Temporal desktop testleri bit-özdeş.

#### WP 10.2 — `Stack` çekirdeği (XL ▲▲▲)
```cpp
struct StackParams { int frameCount = 8; size_t refIndex = 0; int tilePx = 16; int searchRadius = 4;
                     float robustness = 1.0f; bool rejectExposureMismatch = true; };
struct StackStats { int used = 0, rejected = 0; std::vector<size_t> rejectedFrames; float meanEffectiveFrames = 1; float alignMs = 0, mergeMs = 0; };
struct StackResult { std::vector<uint16_t> cfa; int w, h; RawMeta meta; NoiseProfile noise; StackStats stats; };
Result<StackResult> stackCfa(Source& src, const StackParams&, const std::function<void(float)>& progress, const CancelToken&);
```
1. **Pencere:** `[ref - N/2, ref + N/2)` kaynak sınırına kaydırılır. `FrameInfo` pozlama süresi × ISO oranı ±1/3 EV dışındaysa kare reddedilir (`rejectExposureMismatch`).
2. **Düzlemler:** CFA → R, G1, G2, B yarım çözünürlük düzlemleri, `(x - black)/(white - black)` normalizasyonu.
3. **Hizalama:** proxy `(G1+G2)/2`. 4 seviyeli Gauss piramidi. Seviye başına `tilePx` döşeme, önceki seviyenin büyütülmüş vektörü etrafında `±searchRadius`. Kaba seviyelerde SAD, en ince seviyede SSD + eksen başına parabol alt-piksel (`BlockMatch`). Döşeme vektörleri döşeme merkezleri arasında bilineer ara değerlenerek **pürüzsüz vektör alanı** olur (dikiş yok). Düzlem birimi = 2 sensör pikseli, CFA fazı doğal korunur.
4. **Füzyon (düzlem başına, piksel başına):** referans `r`, çarpıtılmış örnek `x_i` (aynı düzlemde bilineer). Gürültü `σ² = S_c·r + O_c` (`Source::noiseProfile`, normalize). `d = x_i - r`, `w_i = exp(-max(0, d² - σ²) / (2·robustness·σ²))`. İleri/geri tutarsız döşemede `w_i = 0`. `out = (r + Σ w_i x_i) / (1 + Σ w_i)`.
5. **Yazım:** düzlemler CFA'ya döner, `[0,1] → [0,65535]`, `BlackLevel = 0`, `WhiteLevel = 65535`. Kırpılmış bölgeler referanstan.
6. **Gürültü profili:** `N_eff = ortalama(1 + Σ w)`, `S' = S/N_eff`, `O' = O/N_eff`.
- Bellek: referans düzlemleri + toplam/ağırlık birikimleri + o anki kare. Kareler sırayla akar (12 MP'de ≈ 150 MB tepe).
- Çoklu iş parçacığı `Parallel.h`, NEON.
- **Kabul:** (1) aynı karenin 8 kopyası → çıktı = giriş. (2) Bilinen tam sayı kaydırmalı sentetik dizide hizalama vektörleri doğru ve gürültü varyansı ≈ 1/N. (3) Hareketli nesne fixture'ında hayalet yok (fark eşiği).

#### WP 10.3 — Birleşik DNG yazımı ve UI (M ▲▲)
- `DngWriter` += 16-bit CFA + `NoiseProfile` etiketi + `ImageDescription = "Ritimcraw stack: 8 kare (7 kullanıldı)"`. Renk matrisleri, `AsShotNeutral`, yön, `DefaultCrop`, kamera kimliği korunur. F5 aktifse ve izin varsa DCP gömülür.
- UI: kütüphane düzenleyicisi kare araçları → **"Temiz kare (birleştir)"** sheet'i: kare sayısı 4/8/16, hayalet koruması kaydırıcısı (`robustness`), çıktı DNG (+ isteğe bağlı Ultra HDR JPEG, F9), ilerleme ve iptal, rapor (kullanılan/reddedilen kare). Sonuç Exports'a.
- **Kabul:** DNG etiket seti testi (desktop, mevcut DngWriter testi deseninde).

### Faz 11 — F7 ML gürültü azaltma *(Faz 12'nin indirici altyapısına bağlı)*

#### WP 11.1 — LiteRT native entegrasyonu (L ▲▲▲)
- `third_party/litert/` (2.4.1 prebuilt: çalışma zamanı `.so`, GPU hızlandırıcı `.so`, C++ başlıkları, sürüm dosyası). CMake içe aktarılmış kütüphane.
- **Native** `app/src/main/cpp/ml/MlDenoiser.{h,cpp}`:
  ```cpp
  enum class MlBackend { Gpu, Cpu };
  struct MlModelInfo { int tileW = 256, tileH = 256; bool fp16 = true; std::string domain = "srgb-0-1"; };
  class MlDenoiser { public:
      static Result<std::unique_ptr<MlDenoiser>> create(const uint8_t* model, size_t size, MlBackend, const MlModelInfo&);
      // Lineer RGB float (çalışma gamutu, sahne). Kutucuk 256, örtüşme 32, yükseltilmiş kosinüs harmanı.
      Result<void> denoise(const float* rgbLinear, int w, int h, float strength, float* out, const ProgressFn&);
      MlBackend activeBackend() const; int delegatedOps() const; };
  ```
- **Alan dönüşümü** (model sRGB 0–1 eğitimli olduğu için, araştırma H3): `x' = sRGBenc(clamp(lin, 0, 1))`, `r = model(x') - x'`, `out = sRGBdec(x' + strength·r)`. `lin > 0.9` bölgesinde `[0.9, 1.0]` aralığında orijinale yumuşak geçiş, `> 1` (HDR vurguları) dokunulmaz.
- Arka uç zinciri GPU → CPU. Seçilen arka uç ve delege edilen op sayısı export raporuna yazılır.
- **Kabul:** kutucuk harman ağırlıklarının toplamı 1 (desktop, model yok, kimlik "model" ile). Kimlik modelde `strength=1` çıktısı girişe eşit.

#### WP 11.2 — Model paketi ve katalog (M ▲▲)
- Biçim `.rmlp` (zip): `model.tflite`, `manifest.json` (`id, name, version, license, sourceUrl, sha256, input [1,256,256,3], dtype, domain, recommendedStrength`).
- `MlModelCatalog.kt`: uygulamaya gömülü **sabit SHA-256 listesi** (ör. `nafnet-sidd-w32-v1`). İndirme F11'in `UpdateDownloader`'ı ile GitHub Release varlığından. Hash uyuşmazsa silinir.
- Depo `files/ml/<id>/`. Ayarlar → "Yapay zekâ modelleri": indir/sil, boyut, lisans.
- **Kabul:** hash doğrulama ve manifest ayrıştırma testi.

#### WP 11.3 — Kullanım noktaları (M ▲▲)
- (a) Still export (F9) ve birleşik kare (F10) sheet'lerinde "ML gürültü azaltma" + güç.
- (b) Export'ta **"Kalite modu: ML gürültü azaltma (yavaş)"**: `MlDenoiseStage : RenderStage` POST_CLIP yuvasında `StageFrame.Working16` → lineer float → `MlDenoiser` → geri. Varsayılan kapalı, video için "deneysel" etiketli.
- (c) Önizleme: Light modunda "ML önizleme" → seçilen 512×512 bölge tam çözünürlükte bir kez işlenir ve yan yana gösterilir (canlı değil).
- **Kabul:** stage'in kimlik olmadığında yalnız seçili kliplerde çalıştığı testi.

### Faz 12 — F11 Uygulama içi güncelleme *(bağımsız, erken yapılabilir)*

#### WP 12.1 — Güncelleme çekirdeği (M ▲▲)
- Yeni paket `com.ritim.ritimcraw.update`:
  ```kotlin
  data class UpdateManifest(val versionCode: Long, val versionName: String, val minSdk: Int,
                            val apkName: String, val apkSha256: String, val apkSize: Long,
                            val signingCertSha256: List<String>, val notes: String)
  class UpdateChecker(private val http: HttpClient, private val prefs: UpdatePrefs) {
      suspend fun check(channel: Channel /* STABLE, PRERELEASE */): CheckResult   // UpToDate | Available(manifest, assetUrl) | RateLimited(resetAt) | Error
  }
  class UpdateDownloader { suspend fun download(url: String, expectedSha256: String, size: Long, to: File, progress: (Long) -> Unit): File }
  class UpdateVerifier(private val pm: PackageManager) { fun verify(apk: File, m: UpdateManifest): VerifyResult }
  class UpdateInstaller(private val ctx: Context) { fun install(apk: File): Unit }   // PackageInstaller oturumu
  ```
- Sorgu: `GET https://api.github.com/repos/kadirjohn/Ritimcraw/releases/latest` (repo sabiti `BuildConfig`'te), `ETag` + `If-None-Match`, `X-RateLimit-Remaining/Reset` ve `Retry-After`'a saygı. Release içinde `update.json` varlığı okunur (APK adı, hash, versionCode).
- İndirme `cacheDir/updates/*.part`, akış sırasında SHA-256. Doğrulama: hash, `getPackageArchiveInfo(GET_SIGNING_CERTIFICATES)` → paket adı aynı, `longVersionCode` büyük, imzalayan sertifika SHA-256'sı kurulu uygulamanın imzalayanları arasında ve manifestteki listede.
- Kurulum: `canRequestPackageInstalls()` değilse `ACTION_MANAGE_UNKNOWN_APP_SOURCES`. `SessionParams(MODE_FULL_INSTALL)` → `openWrite` + `fsync` → `commit(IntentSender)`. `UpdateInstallReceiver` (manifestte, `exported=false`): `STATUS_PENDING_USER_ACTION` → `EXTRA_INTENT` başlatılır. `setRequireUserAction(USER_ACTION_REQUIRED)` (D14).
- Debug paketi (`.debug`) için devre dışı (`BuildConfig.UPDATER_ENABLED`).
- **Kabul:** manifest/sürüm karşılaştırma testi; doğrulayıcı ret senaryoları (yanlış paket, düşük sürüm, imza farkı) sahte `PackageManager` ile.

#### WP 12.2 — UI ve yayın aracı (S ▲)
- Ayarlar → "Güncellemeler": "Şimdi kontrol et", son kontrol zamanı, kanal (kararlı / ön sürüm), "Açılışta haftada bir kontrol et" (varsayılan kapalı). Bulunursa sürüm notlu sheet → indir → doğrula → sistem onayı.
- `tools/make-release-manifest.sh <apk>`: `apksigner verify --print-certs` ile sertifika SHA-256, `shasum -a 256`, `aapt2 dump badging` ile versionCode → `update.json`.
- **Kabul:** manifest betiğinin örnek çıktısı şemaya uyar (JVM testi JSON'u ayrıştırır).

### Faz 13 — Sağlamlaştırma ve optimizasyon

| WP | İş | Boyut |
| --- | --- | --- |
| 13.1 | `GpuParity` harness'ine `compositorParity`, `transitionParity`, `dcpParity` vakaları (cihazda koşar, sonuç cihaz raporuna). | M ▲▲ |
| 13.2 | Ölçüm: `RenderTrace` span'leri (katman develop, upload, birleştirme, readback, proje aşaması, grafik, YUV, encode), export raporuna aşama süreleri ve düşen kare sayısı. | M ▲ |
| 13.3 | **Koşullu sıfır kopya:** ölçüm upload+readback'in kare bütçesinin > %30'u olduğunu gösterirse develop doğrudan birleştiricinin paylaşılan EGL bağlamındaki dokuya render eder (`eglCreateContext(share)`). Aksi halde yapılmaz. | L ▲▲▲ |
| 13.4 | Belgeler: `docs/LAYERED_RENDER.md`, `TRANSITIONS.md`, `TIME_REMAP.md`, `TITLES.md`, `DCP.md`, `DNG_SEQUENCE.md`, `PRO_CODECS.md`, `STILLS.md`, `STACKING.md`, `ML_NR.md`, `UPDATES.md` (her biri kısa: sözleşme, sınırlar, cihazda doğrulanacaklar). | S ▲ |
| 13.5 | Erişilebilirlik: yeni sheet'ler, çipler ve kaydırıcılar için TalkBack etiketleri ve özel eylemler (WP 7.2 deseni). | M ▲ |

---

## 5. Sıralama ve paralellik

```
Faz 0 (0.1 → 0.2 ‖ 0.3 ‖ 0.4)
   │
   ├─ Şerit A — Timeline:  1.1 → 1.2 → 1.3 → 1.4 → 1.5
   │                        ├→ 2.1 → 2.2 → 2.3 → 2.4            (F1)
   │                        ├→ 3.1 → 3.2 → 3.3                  (F4)
   │                        ├→ 4.5                              (F3 blend)
   │                        └→ 5.1 → 5.2 → 5.3 → 5.4            (F2)
   │   F3 nearest: 4.1 → 4.2 → 4.3 → 4.4 → 4.6  (1.1'den sonra başlar, 1.2'yi beklemez)
   │
   ├─ Şerit B — RAW:  6.1 → 6.2 → 6.3 → 6.4 → 6.5  →  7.1 → 7.2 → 7.3 → 7.4 → 7.5 → 7.6
   │                   10.1 → 10.2 → 10.3            (6.x ile paralel; 10.3 gömme için 6.5'i bekler)
   │
   ├─ Şerit C — Export: 8.1 → 8.2 → 8.3 → 8.4 ;  9.1 → 9.2 → (9.3 if 0.2) → 9.4
   │
   └─ Şerit D — Altyapı: 12.1 → 12.2 → 11.1 → 11.2 → 11.3
Faz 13 en sonda.
```

- **Aynı anda en çok 3 işçi** (önceki süpervizör deseni). Önerilen ilk üçlü: W1.1 (A), W6.1 (B), W12.1 (D). Sonra A ve B uzun yürür, C ve D aralara girer.
- **Dosya çakışma uyarıları:** `TimelineModel.kt`/`TimelineWire.kt`'ye 2.1, 3.1, 4.1, 5.1 alan ekler. Bunlar **sırayla** merge edilir, her biri bir öncekinin üstüne rebase. `TimelineMp4Exporter.kt` 1.3, 4.4, 8.2, 8.3'te değişir: 1.3 önce. `Develop.cpp` 6.3'te, `Temporal.cpp` 10.1'de: çakışmaz. `GlesShaderSources.kt` 6.4'te: başka WP dokunmaz.
- **Tahmini iş:** 58 WP. Kabaca A şeridi en uzun yol (≈ 35–45 işçi günü), toplam paralel takvim 3 işçiyle ≈ 6–8 hafta.

## 6. Test stratejisi (sahip kararı: az ve kritik)

- WP başına 1–3 test (her WP'nin "Kabul" satırı). Öncelik: **bit-özdeşlik** (eski yolların değişmediği), **saf matematik** (zaman haritası, easing, ağırlıklar, HSV), **sözleşme** (önizleme = export aynı durum nesnesini kullanır).
- GL ve codec davranışı JVM'de test edilmez: CPU ikizi + shader statik doğrulama + §9 cihaz listesi.
- Desktop C++ testleri: `Dcp`, `DngReader`, `Lj92`, `Stack`, `BlockMatch`, `GraphicsOver`, `Yuv422`.

## 7. Riskler ve azaltma

| Risk | Etki | Azaltma |
| --- | --- | --- |
| İki 4K HDR decoder geçişte zamanında kare veremez | Önizlemede takılma | Ön-ısıtma (1.4), kademe düşürme, export'ta sıralı decode + önbellek; proxy önerisi |
| Readback/upload bant genişliği (v1 mimarisi) | Önizleme fps düşük | Önizleme kademesi 960 px; 13.3 sıfır kopya ölçüme bağlı |
| Yeniden zamanlanmış klipte trim/split hataları | Veri tutarsızlığı | 4.2 kuralları saf + testli; eski build karantinası veri kaybı yok |
| DCP'nin SDK'den sapması | Yanlış renk | 6.2 golden araç, ≤ 1e-5 tolerans |
| LJ92 varyantları (bileşen düzeni) | Bazı diziler açılmaz | Fixture kodlayıcı + açık hata mesajı; gerçek örneklerle §9 |
| SAF throughput (binlerce dosya) | Akıcı oynatma yok | Bellek ön okuma, proxy, ölçüm |
| ProRes yazılım encode hızı (4K) | Export yavaş | Çoklu iş parçacığı, çift tampon; süre tahmini UI'da |
| APV cihaz/firmware hataları (drain) | Bozuk dosya | `EncoderTrialProbe` decode-back zorunlu; yarım dosya commit edilmez |
| ML modelinin lineer/HDR veride kalitesi | Yapaylık | sRGB alanı + vurgu bypass + güç kaydırıcısı + deneysel etiket |
| Kotlin yükseltmesi kırılması | Derleme | 0.2 geri alınabilir; yalnız AVIF etkilenir |
| Uzun süren şema genişlemesi çakışmaları | Merge maliyeti | Model alanı ekleyen WP'ler sıralı merge |

## 8. Performans hedefleri (cihazda ölçülecek, kod bunları ölçebilir olmalı)

| İş | Hedef |
| --- | --- |
| Basit geçiş pass'i, UHD RGBA16F | ≤ 8 ms p95 (A3 hesabı 5–8 ms) |
| Katmanlı önizleme, 2 katman, 960 px, oynatma | ≥ 24 fps sürdürülen |
| DCP HSV pass, UHD | ≤ 3 ms |
| DNG dizisi 4K24 sıkıştırmasız (iç depolama) | 0 düşen kare / 60 s |
| LJ92 4K kare decode (4 iş parçacığı) | ≤ 30 ms p95 |
| ProRes 422 HQ UHD30 export | ≥ 10 fps (offline kabul) |
| Stack 8 × 12 MP | ≤ 3 s |
| ML NR 12 MP still (GPU) | ≤ 5 s |
| Retime ses önbelleği | 1 dk ses ≤ 2 s |

## 9. Son cihaz kabul listesi (kod bitince)

Önerilen cihazlar: Xiaomi 15 Ultra, Xiaomi 17 Ultra, Galaxy S26 Ultra, bir Dimensity 9500 cihazı, bir Pixel 10/11.

1. **Cihaz profili:** `DeviceCapabilityProfile` her cihazda: ANGLE durumu, RGBA16F FBO, decoder eşzamanlılık sayıları.
2. **Parite:** `compositorParity`, `transitionParity`, `dcpParity` (GPU ↔ CPU ikizi) ≤ 2 LSB (16-bit).
3. **F1:** 19 geçişin her biri MCRAW→MCRAW ve HEVC10→HEVC10'da önizleme ve export görsel karşılaştırma; geçiş sırasında düşen kare; ses çapraz geçişinde tık yok.
4. **F4:** 2 ve 4 katman PiP; blend modları gri kartta; önizleme uyarı çipi; export süresi.
5. **F3:** 0.25×/2×/4× ve rampa; ses perdesi (konuşma + müzik dinleme); ters (MCRAW + uzun GOP HEVC, bellek tepe); freeze; uzun klipte A/V senkronu (flaş + klik).
6. **F2:** 11 animasyon; Türkçe, emoji ZWJ, RTL; HDR PQ/HLG'de başlık beyazı ölçümü (sinyal ≈ 0,58 / 0,75); önizleme ↔ export görünüm eşliği.
7. **F5:** ColorChecker çekimiyle gömülü ↔ DCP; HueSatMap dikişi; 3 aydınlatıcılı profil; DNG'ye gömülü profilin masaüstü düzenleyicide açılması.
8. **F6:** sıkıştırmasız ve LJ92 diziler (MotionCam DNG export dahil), 10.000 dosyada indeksleme süresi, 4K24/30 oynatma, WAV senkronu, eksik kare.
9. **F8:** ProRes 422 HQ / 4444 MOV ve APV MP4 dosyalarının masaüstü düzenleyicilerde ve ffprobe'da renk etiketi, bit derinliği, ses senkronu; S26 Ultra'da donanım APV.
10. **F9:** Ultra HDR JPEG HDR ekranda ve SDR görüntüleyicide; AVIF 10-bit decode-back; galeri paylaşımında metadata korunumu.
11. **F10:** 8/16 kare stack, el tutmalı + hareketli konu, masaüstü RAW düzenleyicide açılış.
12. **F7:** ML NR still süresi ve görsel kalite, GPU fallback davranışı.
13. **F11:** API 34–37 cihazlarda güncelleme, ret senaryoları (imza farkı, bozuk dosya), kurulum sonrası veri korunumu.

## 10. Küçük kararlar (varsayılanlar seçildi, istersen değiştir)

| # | Konu | Varsayılan |
| --- | --- | --- |
| Q1 | Geçiş varsayılan süresi | 0,5 s, CENTER, LINEAR |
| Q2 | Çapraz geçişin karıştırma alanı | LINEAR (LOG seçilebilir) |
| Q3 | Hız değişiminde ripple | Ana video şeridinde açık, üst şeritlerde kapalı |
| Q4 | Freeze süresi | 2 s |
| Q5 | Başlık fontu | Inter Variable (paketlenir) + sistem serif/mono |
| Q6 | HDR grafik beyazı | 203 nit (proje ayarı) |
| Q7 | DCP Look/ToneCurve | Kapalı (kullanıcı açar) |
| Q8 | DNG eksik kare | Önceki kareyi tut |
| Q9 | ProRes ses | PCM 24-bit 48 kHz |
| Q10 | ML model | NAFNet SIDD width32 (MIT), indirilebilir paket |
| Q11 | Güncelleme kontrolü | Yalnız elle (otomatik haftalık kontrol kapalı) |
| Q12 | En çok video şeridi | 4 |

## 11. Onaydan sonra ilk adım

1. `feature-expansion` dalını aç, WP 0.1'i başlat.
2. Paralel üç işçi: **W0.3** (cihaz profili), **W0.4** (encoder deneme çerçevesi), **W12.1** (güncelleme çekirdeği, bağımsız).
3. 0.1 bitince **W1.1** (render planı) ve **W6.1** (DCP çekirdeği) başlar; iki uzun şerit böylece erkenden yürür.

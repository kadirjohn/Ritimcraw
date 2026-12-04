# Rasyonel fps uçtan uca (WP 3.0) + ayarları sonradan değiştirme (WP 2.5)

**Plan:** [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) D7, Faz 3 WP 3.0, Faz 2 WP 2.5 · **Bağlar:** [TIMELINE_SCHEMA_V2.md](TIMELINE_SCHEMA_V2.md) §2.1, [CREATE_PROJECT.md](CREATE_PROJECT.md) §7.1, [CLIP_TRANSFORM.md](CLIP_TRANSFORM.md)

## 1. Model

Kare ızgarası korunur (D7): her zaman değeri proje ızgarasında kare numarasıdır. Değişen yalnız **ızgaranın süresi**: kare `i` = `i × den / num` saniye (`output.rate`, ör. 29.97 = 30000/1001). `output.fps` (nominal, 30) yalnız **kare sayacıdır**.

Tek dönüşüm noktası `FrameRate`: `frameToUs(Long)` (Long, katlı çarpım: `i·den·1e6/num`, aşağı yuvarlama), `frameToUs(Double)`, `usToFrame`, `frameToSeconds`, `secondsToFrame`. `den == 1` iken her biri eski Int-fps kodunun **aynı aritmetiğini** yapar → tamsayı fps projeler bayt-eşit.

## 2. PTS / senkron kuralı

| Yer | Kural |
|---|---|
| Export video PTS (`TimelineMp4Exporter.pts`) | `rate.frameToUs(i)` — kare **indeksinden** hesaplanır, birikmiş süre değil → kayma yok |
| Export süre (`planRun.durationSec`) / kodlayıcı fps | `rate.frameToSeconds(n)` / `rate.value` |
| Ses (`AudioPlan.sampleAt/exactSampleAt/placementOf/sourceSampleAtMixOffset`, `AudioExportWindow`, `AudioTrackOps.exportStartMs`) | `g × 1000 × den / num` ms → `round(ms × R / 1000)` örnek; ses ve görüntü aynı rasyonel saati okur (29.97'de 1 saat sonra fark ≤ 1 örnek, testli) |
| Kaynak eşleme (`TimelineExportPlan`) | `round(pos × kaynakFps / rate.value)` |
| Önizleme oynatma | `TimelinePreviewPlan.ptsUs()` = export PTS'i; saat → kare seçimi bu dizide (`TimelinePlayback.frameAt`) |
| Altyazı | `SubtitleGrid.frameOf/cuesAt(…, FrameRate)`; burn-in lambda'sı `FrameRate` alır |
| Dalga formu, cue şeritleri, altyazı ekleme saniyesi | aynı `FrameRate` yardımcıları |
| OTIO | `rate.value` (29.97002997…) |

**Zaman kodu:** cetvel, etiketler ve okuma `fps` (nominal) ile **non-drop-frame** sayar (29.97'de `00:01:00:00` = 1800 kare = 60.06 s gerçek). Drop-frame bilinçli olarak yok.

## 3. Retime kuralı

`TimelineOps.retime(project, FrameRate)` / `TimelineEdit.RetimeTo(rate)`: ölçek = gerçek hız oranı `newNum·oldDen / (newDen·oldNum)`; kenarlar bağımsız `floor(x·ölçek + 0.5)` (TL-P1 kuralları aynen): konum ve süre **saniye olarak** bir yeni kare içinde korunur, kaynak aralığı süreye eşitlenir, still kaynağı 0'da kalır. Aynı tam hız = no-op; 30 ↔ 29.97 yeniden örnekler. Geri alma snapshot (`RestoreProject`). Oynatma başı da saniyesiyle taşınır (`rescalePlayhead(frame, old, new)`).

## 4. Ekleme uzunluğu

Kaynak klip süresi **saniye** üzerinden: `round(kareSayısı / kaynakFps × rate)` (`TimelineGeometry.addDuration`). Kaynak fps = ölçülen, yoksa `(n−1)·1e6 / durationUs`, yoksa eski kare sayısı. Ses: `floor(durationUs → rate)`. Resim: `stillDurationUs × rate` (WP 3.2). Yollar: medya paneli, oluşturma sheet'i, paylaşım.

## 5. Ayarlar (2.5) ve arka plan

Ayar sheet'i ve tek-undo kuralları: [CREATE_PROJECT.md](CREATE_PROJECT.md) §7.1. Arka plan rengi (`output.background`) artık: `CanvasCompositor` boş pikselleri, export boşluk kareleri (siyahta eski Y=16 karesi bayt-eşit; renkte aynı RGB→I420 dönüştürücüden bir kez), altyazılı boşluk kareleri ve önizleme kanvası. HLG/PQ teslimi henüz yok: WP 5.3 renk aşamasını bağladı, timeline export hâlâ SDR Rec.709 yazar ([CREATE_PROJECT.md](CREATE_PROJECT.md)).

## 6. Testler

`RationalFpsTest` (3): 29.97 PTS/ses aynı saat + tamsayı bayt-eşitlik; fps değişimi tek `RetimeTo`, saniye korunur, undo tam; 30 fps kaynak 60 fps projede 2× kare.

## 7. Cihazda bakılacaklar (doğrulanmadı)

* 29.97 ve 23.976 projede uzun (≥10 dk) export: oynatıcıda A/V senkronu sonda kaymıyor mu; `ffprobe` ile kare PTS'leri `i·1001/30000`.
* Önizleme oynatmada 29.97 kare temposu ve sesle senkron.
* Ayar sheet'i: yedi satır, çip sayfaları, Özel hex, geri ok; fps değişiminden sonra klip konumları ve tek geri alma.
* Arka plan rengi: FIT klipte şeritler, boşluk kareleri, altyazılı boşluk; önizleme = export.
* 30 fps kaynak → 60 fps proje: klip doğru uzunlukta, son kare görünür.

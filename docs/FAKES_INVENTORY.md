# FAKES_INVENTORY — JVM sahte (fake) nesneleri ve gerçek donanım kuralları

Dal `test-strict-fakes`, taban main @ `fd3cc5bf`. Brif: `08 fake test doubles :
strict hardware-like fakes` (2026-11-27 cihaz turlarının üç kırılması + bu gece
G01/MCRAW kalıbı).

Amaç: her sahte, taklit ettiği gerçek sınıfın KULLANIM-SIRA kurallarını da
modellesin — birim testi yeşilken telefonda kırılan kod, bundan sonra JVM'de
kırmızı görünsün.

## Sınıflandırma anahtarı

- **SERT** — gerçek kuralı zaten modelliyor (koşulsuz success yok, sıra/canlılık
  kontrolü var).
- **YUMUŞAK** — en az bir gerçek kuralı atlıyor; altında hangi üretim hatasını
  gizlediği yazılı.
- **NÖTR** — gerçek bir donanım kuralı yok (saf fonksiyon/kayıt defteri);
  sıkılaştırılacak bir şey taşımıyor.

Envanterdeki dosya:satır değerleri bu dalın koduna göredir.

---

## A. Decoder sahteleri (EncodedFrameDecoder — MediaCodecFrameDecoder'ın yerine)

Gerçek kurallar (`MediaCodecFrameDecoder`, EncodedAdapters.kt:217):
`configure` bir kez (`check(codec == null)`), configure-öncesi `queueSample` →
`IllegalStateException("configure the decoder first")`, çıktılar sunum
sırasında, `release` sonrası kullanım kapalı.

### A1. `EncodedSourceTest.FakeDecoder` — EncodedSourceTest.kt:1015
- **YUMUŞAK.** Neyi atlıyor:
  - `configure`'ı çağırmadan `queueSample`/`dequeueFrame`/`queueEos` çağrısı
    kabul ediliyor (gerçek `IllegalStateException` atar). `configureError`
    null dönene kadar her şey serbest.
  - İki kez `configure` serbest (gerçekte "configure can be called once").
  - `release` sonrası çağrılar kabul (gerçek codec ölüdür).
  - `flush` sonrası bile decoder sunum sırasını korumuyor sayılır (stale
    knob'u var ama gerçek kurallardan değil).
  - Her zaman 8-bit düzlem veriyor: P010 (16-bit örnek) modu YOK — 10-bit
    kaynağı 8-bit sanan kod bu sahteyle yakalanamaz (brifin 2. maddesi).
- **Ne gizliyor:** configure-öncesi kullanım, 10-bit/16-bit tüketicisi, EOS
  sonrası decode, release-sonrası kullanım.

### A2. `EncodedPreviewSessionTest.FakeDecoder` — EncodedPreviewSessionTest.kt:518
- **YUMUŞAK** (A1'in birebir küçüğü): configure koşulsuz null, sıra yok,
  release sonrası çağrı serbest, hep 8-bit.

### A3. `EncodedMp4SessionTest.Decoder` — EncodedMp4SessionTest.kt:48
- **YUMUŞAK**: `nv12` knob'u interleaved kroma düzeneğini seçebiliyor (iyi)
  ama configure/EOS/release kuralları yok; 10-bit modu yok.

### A4. `ImageStabAnalysisServiceTest.FakeFrameDecoder` — ImageStabAnalysisServiceTest.kt:508
- **YUMUŞAK**: kare başına reddedilebilir (iyi), ama configure-öncesi kullanım,
  release-sonrası kullanım, 10-bit yok.

### A5. `EncodedMp4SessionTest.TallDecoder` — EncodedMp4SessionTest.kt:297
- **NÖTR/YUMUŞAK**: tek işi 64x4096 NV12 heap-gerilim karesi üretmek; sıra
  kuralları taşımıyor (taşıması gerekmiyor — bu test heap kapısını ölçüyor).

## B. Reader sahteleri (EncodedTrackReader — MediaExtractorTrackReader'ın yerine)

Gerçek kurallar: `open` bir kez, aç-kapa sonrası okuma yok, `open` sonrası
okuyucu akış SONUNDA durur (ilk `readSample` bir `seekTo` ister), `seekTo`
hedef öncesi/en yakın sync örnek'e konumlanır.

### B1. `EncodedSourceTest.FakeReader` — EncodedSourceTest.kt:927
- **KISMEN SERT**: `seekTo` "open the clip first" kontrolü VAR (check);
  open-sonrası-imleç-sonda kuralı VAR (`cursor = samples.size`). Eksik:
  release sonrası okuma serbest; iki kez open serbest.
- **Not**: `released` bayrağı kaydediyor ama zorlamıyor.

### B2. `EncodedPreviewSessionTest.FakeReader` — EncodedPreviewSessionTest.kt:478
- **KISMEN SERT**: seekTo'da check var; release-sonrası-okuma ve ikinci open
  serbest.

### B3. `ImageStabAnalysisServiceTest.FakeTrackReader` — ImageStabAnalysisServiceTest.kt:468
- **KISMEN SERT**: seekTo'da check var; release sonrası okuma serbest.

### B4. `EncodedMp4SessionTest.Reader` — EncodedMp4SessionTest.kt:32
- **YUMUŞAK**: hiçbir canlılık/sıra kontrolü yok (imleç mantığı doğru).

## C. Encoder/Muxer sahteleri (Mp4MediaWriter — MediaCodecMp4Writer'ın yerine)

Gerçek kurallar (`MediaCodecMp4Writer`): start öncesi `configureVideo` /
yüzey istekleri; CPU modunda `writeVideoFrame` (queueInputBuffer), Surface
modunda `writeVideoFrameRgb` + `signalEndOfInputStream`; buffer-girişli
encoder'a `signalEndOfInputStream` → gerçek codec IllegalStateException
atar; `finish` sonrası `release` şart.

### C1. `Mp4ExporterTest.FakeWriter` — Mp4ExporterTest.kt:751
- **YUMUŞAK**: start'sız write kabul (gerçek yazar `notStarted()` atar);
  release-sonrası kullanım serbest; mod karışımı (CPU/surface) kontrolü yok.
  Neyi gizliyor: `MediaCodecMp4Writer` ile aynı hataları — yazara start'tan
  önce/relax kare vermek.

### C2. `Mp4ExporterTest.SurfaceWriter` / `SessionSurfaceWriter` — 2004/2066
- **KISMEN SERT**: Surface modunun sözleşme şeklini (request-before-start,
  rgb-alma, packed reddi) TAŞIYOR — iyi örnek. Eksik: release-sonrası kullanım,
  start-sonrası ikinci start.

### C3. `TimelineMp4ExporterTest.FakeWriter` — TimelineMp4ExporterTest.kt:102
- **YUMUŞAK**: C1 ile aynı (start'sız write, release-sonrası kullanım).

### C4. `ExportQueueTest.FakeWriter` / `ExportForegroundTest.FakeWriter` / `HlgChainGpuDoorTest.Writer` / `HlgExportE2eTest.RecordingWriter` / `PhotoExporterTest.FakeWriter` (Png) — her biri
- **NÖTR**: yalnız kayıt/staging-dosyası yazıyor; yazara donanım sıra kuralı
  zaten kurulmuyor. Sıkılaştırma hedefi değil.

## D. Proxy sahteleri (ProxyEncoder — ProxyMediaCodecEncoder/ProxyTransformerEncoder/ProxyMcrawEncoder'ın yerine)

### D1. `ProxyProductionTest.FakeEncoder` — ProxyProductionTest.kt:126
- **NÖTR**: ilerleme/iptal/pacer sözleşmesini dürüst taşır; codec kurulumu
  yok (zaten ProxyEncoder arayüzünde codec yok — adapter düzeyinde cihaz).
  *Not: ProxyEncoder arayüzü MediaCodec'e dokunmaz; sahtenin codec kuralları
  taşımaması bir yapısal sınır (envanterde dürüst not).*

### D2. `ProxyGpuSpecTest`'in anonim `object : ProxyEncoder`'ları — 315/389/432/481
- **NÖTR**: saf karar tablolarının motor katkaları; codec kuralı yok.

## E. GpuDevelop sahteleri (GPU dikiş noktası — NativeGpuDevelop'ın yerine)

### E1. `Mp4ExporterTest.FakeGpuDevelop` — Mp4ExporterTest.kt:2639
- **SERT YAKIN**: oturum aç/kapa, reddi knob'ları, `mcrawProxy`/`strideN`
  parametre kayıtları var (brifin bu-gece taze sahtesi — iyi örnek). Eksik:
  release-sonrası çağrı kontrolü yok.

### E2. `HlgChainGpuDoorTest.FakeGpu` — HlgChainGpuDoorTest.kt:56
- **SERT YAKIN** (aynı şekil): zincir kapısı kararlı; oturum-sırası tam değil
  ama test zincir kapısını ölçüyor.

### E3. `EncodedMp4SessionTest.FakeGpu` — EncodedMp4SessionTest.kt:194
- **SERT YAKIN**: attach/draw reddi knob'larıyla GPU->encoder kapısı.

### E4. `GpuPreviewSessionTest.FakeDevelop` — GpuPreviewSessionTest.kt:154
- **NÖTR**: kayıt + kararlı cevaplar; donanım sıra kuralı yok.

## F. ImageStab sahteleri

### F1. `ImageStabAnalysisServiceTest.FakeBackend` — ImageStabAnalysisServiceTest.kt:113
- **SERT** (brifin bu-gece örneği): jobNew/jobFree slot sözleşmesi,
  pushBegin çift-başlangıç/sahipsiz-slot reddi, checkpoint sürmesi —
  nativeImageStabPushAnalyzeBegin kuralları birebir.

### F2. `ImageStabAnalysisServiceTest.FakeSignals` — 90
- **NÖTR**: sadece okunan sinyal kaynakları.

## G. fd/okuyucu/dosya-sistemi sahteleri

### G1. `FakeResolver` — data/FakeResolver.kt:16
- **SERT**: iptal edilmiş izin SecurityException, silinmiş dosya
  FileNotFoundException — gerçek davranışı atıyor (iyi örnek).

### G2. `SourceHealthTest.FakeProbeTree` — SourceHealthTest.kt:124
- **SERT** (brifin bu-gece örneği): REVOKED→SecurityException,
  UNREACHABLE→FileNotFoundException, grantsız uri→SecurityException.

### G3. `CinemaDngExporterTest.FakeIo` — CinemaDngExporterTest.kt:40
- **KISMEN SERT**: fd açık/kapa kaydı var; kapalı fd'ye okuma reddi YOK
  (gerçek fd kapalıysa EBADF). Çocuk-fd açma reddi (failOpenAt) var.

### G4. `ExportQueueTest.RecordingIo` / `ExportForegroundTest.RecordingIo` — 143/280
- **NÖTR**: sadece fd dağıtım kaydı; closeFd hiçbir şey yapmıyor (fd'ler
  sahte olduğundan zararsız).

## H. Session sahteleri (Mp4Session — NativeMp4Session'ın yerine)

### H1. `Mp4ExporterTest.FakeSession` — Mp4ExporterTest.kt:689
- **NÖTR**: render başarısı/pts kayıtları; donanım sıra kuralı yok.
  (Mp4Session arayüzü codec'e dokunmaz — yapısal sınır.)

### H2. `TimelineMp4ExporterTest.FakeSession` / `HlgExportE2eTest.FakeSession` / `PhotoExporterTest.FakeSession` / `ClipThumbnailsMcrawTest.FakeMp4Session` / `ExportQueueTest.FakeMp4Session` / `SessionScrubSourceTest.FakeSession` / `EncodedPreviewSessionTest.FakeAudioSession` / `EditorAudioTest.FakeAudioSession`
- **NÖTR** (aynı gerekçe).

## I. Geliştirici (develop) sahteleri

### I1. `EncodedSourceTest.FakeDeveloper` / `FakeStripedDeveloper`, `EncodedPreviewSessionTest.FakeDeveloper`, `EncodedMp4SessionTest.Developer`/`StripedDeveloper`, ImageStab'ın anonim developer'ı
- **NÖTR**: develop saf fonksiyon gibi; EncodedColorSpec kaydı (FakeDeveloper
  `colors`) brifin övgüsüyle doğru. `FakeDeveloper.developStriped` yok —
  geliştirme yönünden bağımsız.

## J. Codec/saat diğer sahteler

### J1. `ExportEtaTest` fake clock (19) — `ExportEta { clockNow }`
- **SERT YAKIN**: gerçek saat okuması şekli birebir; tek gerçeği var (monoton
  olmadığı testin kendi kontrolünde).

### J2. `ScrubFrameCacheTest.FakeCodec` / `SessionScrubSourceTest.FakeCodec` — 17/187
- **NÖTR**: bitmap code/decode dikiş noktası; kalite kaybı/gerçek boyut
  kuralları yok (Boyut taşımıyor).

### J3. `CinemaDngExporterTest.FakeIo`'nun WAV/OutputStream kolu, `EditorAudioTest.FakeSink` (319), `EndlessSource`/`RecordingSource` (353/369)
- **NÖTR**: kayıt amaçlı.

### J4. `ClipThumbnailsMcrawTest.FakeJpegWriter`/`FakeIconExtractor` (97/115)
- **NÖTR**: yazma/red knob'lu; bitmap kuralları taşımıyor.

---

## Özet tablo

| Sahte | Dosya | Sınıf | Sıkılaştırılacak |
|---|---|---|---|
| FakeDecoder (A1) | EncodedSourceTest.kt:1015 | YUMUŞAK | configure-öncesi hata, çift configure, release-sonrası hata, P010 modu, EOS sırası |
| FakeDecoder (A2) | EncodedPreviewSessionTest.kt:518 | YUMUŞAK | aynı |
| Decoder (A3) | EncodedMp4SessionTest.kt:48 | YUMUŞAK | aynı |
| FakeFrameDecoder (A4) | ImageStabAnalysisServiceTest.kt:508 | YUMUŞAK | aynı |
| FakeReader (B1) | EncodedSourceTest.kt:927 | KISMEN SERT | release-sonrası okuma hatası |
| FakeReader (B2) | EncodedPreviewSessionTest.kt:478 | KISMEN SERT | release-sonrası okuma hatası |
| FakeTrackReader (B3) | ImageStabAnalysisServiceTest.kt:468 | KISMEN SERT | release-sonrası okuma hatası |
| Reader (B4) | EncodedMp4SessionTest.kt:32 | YUMUŞAK | canlılık kuralları |
| FakeWriter (C1) | Mp4ExporterTest.kt:751 | YUMUŞAK | start-öncesi/relax-sonrası kullanım, EOS hatası |
| FakeWriter (C3) | TimelineMp4ExporterTest.kt:102 | YUMUŞAK | aynı |
| FakeBackend (F1) | ImageStabAnalysisServiceTest.kt:113 | SERT | — (bu gece sıkılaştırılmıştı) |
| FakeResolver (G1) | FakeResolver.kt:16 | SERT | — |
| FakeProbeTree (G2) | SourceHealthTest.kt:124 | SERT | — |
| FakeGpuDevelop (E1) | Mp4ExporterTest.kt:2639 | SERT YAKIN | — |
| FakeGpu (E2/E3) | HlgChainGpuDoorTest.kt:56, EncodedMp4SessionTest.kt:194 | SERT YAKIN | — |
| FakeEncoder (D1) | ProxyProductionTest.kt:126 | NÖTR (yapısal) | — |
| StrictWakeLock (K1) | StrictFakes.kt:146 | SERT | — (bu gece SERT doğdu) |

## Bu gece eklenen taze sahtelerin yerleşimi (brifin kendisi istedi)

- **SourceHealth sahteleri (G2)**: SERT (security/file-not-found atıyor).
- **ImageStab FakeBackend (F1)**: SERT (slot sözleşmeli).
- **Mp4Exporter FakeGpuDevelop (E1)**: `mcrawProxy`/`strideN` parametreleri
  taşıyor — SERT YAKIN.
- **HlgChainGpuDoor FakeGpu (E2)**: aynı — SERT YAKIN.
- **FakeDeveloper (I1)**: `EncodedColorSpec` kaydı — NÖTR (doğru amaç).
- **Captions (CaptionImportTest)**: sahte session YOK — ölçer lambda
  (NÖTR), brifteki "sahte session" ifadesi bu testte karşılıksız; envanter
  dürüst notu: captions'ın JVM tarafında codec benzeri bir sahte yok.

---

## K. PowerManager sahteleri (09 wake lock, 2026-11-28 gece)

Gerçek kurallar (`PowerManager.WakeLock`, AOSP): `acquire(timeoutMs)` pozitif
timeout ile uygulama-önerilen biçim; `acquire()` (timeout'suz) pil ekibinin
bayrakladığı süresiz tutma; `release()` tutulmayan kilidin üstünde logcat
UYARI'sı ("already released"), asla exception; referans-sayımlı çift
acquire bir release sonrası KİLİDİ TUTULU bırakır; süreç ölümü kilidi fd
ile çekirdekten düşer.

### K1. `StrictWakeLock` + `StrictWakeLockHandle` — engine/StrictFakes.kt:146/213
- **SERT**. Modellenen kurallar:
  - release-alınmadan → HATA DEĞİL (platformun uyarı yolu; olay
    `heldAtRelease=false` ile KAYDEDİLİR — idempotence pinlenir,
    yutulmaz);
  - pozitif-olmayan timeout'lu acquire → IllegalStateException
    ("positive timeout" — süresiz tutma bug'ının JVM'deki karşılığı);
  - çift acquire → IllegalStateException ("acquired twice" — uygulamanın
    kendi sözleşmesi: servis başına bir acquire, referans-sayı asla);
  - SIZINTI: release edilmemiş acquire sayısı `leakedAcquires()` ile
    sayılır, `assertNoLeaks()` çağrı-izle birlikte hata atar — gerçekte
    `dumpsys power`'da SAATLER sonra görülen bug JVM'de test biterken
    kırmızı.
- **Kullanan**: `WakePolicyTest` (16 vaka — tablolar + GERÇEK üretim
  `ServiceWakeLock`'ı sert sahte üstünde + kuyruk entegrasyonunun
  sızıntı-ücretsiz çıkışları) ve `ProxyTimeoutSignalTest` (3 vaka).
  Üretim tarafı: `export/AndroidWakeLock.kt` (ServiceWakeLock kural
  motoru + AndroidWakeLock PowerManager kenarı).

## Sıkılaştırma önceliği (brifin 2. maddesi)

1. **A sınıfı decoder'lar** (proxy + export + encoded-decode sahteleri):
   configure-öncesi kullanım → IllegalStateException; çift configure → hata;
   release-sonrası kullanım → hata; ayarlanabilir P010 (16-bit) modu; EOS
   sonrası queueSample reddi.
2. **C1/C3 yazarları**: start-öncesi kare yok; release-sonrası kare yok;
   buffer-girişli encoder'a signalEndOfInputStream → hata (yazar sahtesinde
   `finish` sonrası write reddi ile modellenir).
3. **B okuyucuları**: release-sonrası okuma → hata (kapalı fd'ye okuma).

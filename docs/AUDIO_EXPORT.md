# Ritimcraw — Sesli MP4 export (WP 4.2, D15)

Timeline export artık **sesli**: projedeki ses klipleri çevrimdışı karıştırılır
(`StreamingAudioMixer`, 48 kHz stereo float32, −1 dBFS master limiter), AAC-LC'ye
kodlanır ve videoyla birlikte iki izli MP4'e yazılır. Mixer çekirdeği için bkz.
`docs/AUDIO_MIXER_CORE.md`. **Cihazda doğrulanmadı** (bölüm 9): gerçek MediaCodec /
MediaMuxer davranışı, A/V senkronu, AAC priming, decoder havuzu.

## 1. Dosyalar

| Dosya (`export/`) | Rol | Test |
| --- | --- | --- |
| `AudioExportWindow.kt` | karışılacak `[start,end)` penceresi, In/Out, video-sonu kırpması, ≤2 ms kenar fade | `AudioExportWindowTest` |
| `DecodedPcmSource.kt` | `ForwardPcmDecoder` (ileri çözücü arayüzü) → rastgele erişimli `PcmBlockSource`: pencere, seek/pre-roll/skip-ahead, delik doldurma | `DecodedPcmSourceTest` |
| `PcmSourcePool.kt` | sınırlı (varsayılan 3) LRU decoder havuzu, tembel tutamaklar, hata hafızası | `PcmSourcePoolTest` |
| `AudioExportFeeder.kt` | mix → 16-bit PCM bloğu → kodlayıcı girişi; PTS = `PcmTime.ptsUs(sampleIndex)`; kırpma/limiter sayaçları | `AudioExportFeederTest` |
| `AudioInterleavingWriter.kt` | video yazıcıyı saran dekoratör: ses, video ile kilit adımda beslenir | `AudioInterleavingWriterTest` |
| `AudioExportPlanner.kt` | proje → `AudioExportSession` (plan, pencere, havuz, mixer) veya `VideoOnly` | `AudioExportPlannerTest` |
| `MediaCodecExportAudioSources.kt` | **ince Android bağı**: MediaExtractor+MediaCodec ile `ExportAudioSources` / `ForwardPcmDecoder` | derlenir; cihazda doğrulanacak |
| `TimelineMp4Exporter.kt` | ses ayağını kurar, `writer.start(…, 48000, 2)`, finally'de kaynakları kapatır | `TimelineMp4ExporterTest` (+6 test) |

Mevcut `MediaCodecMp4Writer` zaten AAC kodlayıcı + ikinci iz + `writeAudioBlock(ptsUs, ShortArray)`
taşıyordu (tekil-klip export); yeni iş onu **değiştirmeden** kullanır. AAC bitrate'i export
ayarlarının `audioKbps` değeridir (ayar yoksa yazıcının legacy planı 128; "COMPATIBLE"
önayarı 192) — ayrı bir ses UI'ı eklenmedi.

## 2. Akış

```
exportOnce:
  plan = TimelineExportPlan.build(...)                       // video tarifi (değişmedi)
  prep = AudioExportPlanner.prepare(project, audioProject,   // ses ayağı
                                    totalFrames, fps, ExportAudioSources)
     mixPlan  = AudioPlan.mixPlan(project, audio, probe→rate, 48000)   // AUDIO şeridi klipleri;
                                                                       // video klibin kendi sesi = bağlı (bound) AUDIO klibi
     window   = AudioExportWindow.of(...)
     preflight= her ayrı kaynak için decoder'ı bir kez aç + bırak
     mixer    = StreamingAudioMixer(plan, pool.handle, tracks, master, LimiterConfig(−1 dBFS))
  writer.start(path, w, h, 0, 48000, 2)   | Active → iki iz;  VideoOnly → (…, 0, 0) tek iz
  video döngüsü: writer.writeVideoFrame(pts_i)  →  [AudioInterleavingWriter]
                   feeder.feedUntil(pts_i + 250 ms)  →  AAC giriş blokları  →  inner.writeVideoFrame
  writer.finish()  →  feeder.feedRemaining()  →  inner.finish()  (EOS her iki kodlayıcıya)
  finally: rawWriter.release(); audioSession.close()  (havuz + sağlayıcı)
```

**Paralel mi ardışık mı? → kilit adımlı (serpiştirilmiş), tek iş parçacığı.** Gerekçe:
(1) `MediaCodecMp4Writer` muxer'ı **iki izin biçimi de gelmeden** başlatamaz ve o ana kadar tüm
kodlanmış paketleri bellekte `pending` listesinde tutar — "önce tüm video, sonra ses" tüm filmi
RAM'e yığardı; (2) ses karışımı videodan **bağımsızdır** (kendi mixer'ı, kendi decoder'ları),
yalnızca *zamanlama* paylaşılır; (3) mixer tek iş parçacıklıdır, ayrı thread senkron maliyeti
getirir ama kazandırmaz: ses maliyeti video render'ına göre küçüktür (1024 kare blok başına bir
resampler + 3 decoder). Ses `videoPts + 250 ms` önde tutulur (başlangıçta ses formatı da
gelsin, muxer birkaç kare içinde başlasın). Bellek: mixer blok tamponları + en çok 3 decoder
penceresi (64K kare ≈ 0,5 MB/decoder) — film uzunluğundan bağımsız.

## 3. Aralık kuralları (`AudioExportWindow`)

* `start = sampleAt(inFrame)`, `end = min(mixPlan.totalMixSamples, sampleAt(outFrame))`
  (`AudioPlan.sampleAt`: projenin tek kare↔örnek kuralı). Varsayılan: `[0, totalFrames)`.
  **Ses video bitişini aşmaz**: ses kuyruğu son karenin bitişine kırpılır. Video klipsiz
  boşluk: orada yerleşik klip yoksa sessizlik (pencere kısalmaz).
* **Kenar fade'i:** pencere gerçek içeriği **kesiyorsa** (`start > 0` veya uç, planın doğal
  sonundan önce) doğrusal fade: `2 ms` (48 kHz'de 96 örnek; hız ne olursa olsun ≤ 2 ms, pencerenin
  yarısını aşmaz), örnek-hassas, mutlak indekse bağlı (blok boyutu etkilemez). Doğal uçlarda
  (0 / planın sonu) fade **yok**. Bugün timeline export'unda In/Out seçeneği yok; kural
  `AudioExportPlanner.prepare(inFrame, outFrame)` argümanlarıyla hazır ve testli, UI/video tarafı
  aralığı verdiğinde ses de aynı aralığı alır (PTS kökeni = `startSample`).

## 4. PTS ve priming kararları (D15)

* **Ses PTS'i** = `PcmTime.ptsUs(blockStartIndex − window.startSample, 48000)`; blok 1024 örnek
  (1 AAC-LC çerçevesi), **indeksten türetilir, süre toplamı yok** (1024 örnek = 21333,33 µs; blok
  3 = 64000 µs, 63999 değil). **Video PTS'i** mevcut ızgaradan (`i·10⁶/fps`). İkisi de t=0'da
  aynı proje anından başlar; In/Out olsa ikisi de aralık başında 0'dır.
* **Kodlayıcı girişi** 16-bit PCM'dir (mevcut yazıcı sözleşmesi): float → `round(x·32768)`, ±rail
  hard clamp; clamp edilen her örnek `clippedSamples` sayar (limiter arkasında 0 olmalı).
  Dither kapalı (AAC'nin kendi kuantizasyonu −96 dB tabanının çok üstünde).
* **AAC priming / encoder gecikmesi:** Android AAC kodlayıcısı girişteki PTS'i çıkış
  paketlerine **geçirir**; ilk giriş bloğu PTS 0 olduğundan ilk çıkış paketi ~0'dadır ve
  `BUFFER_FLAG_CODEC_CONFIG` paketi (csd) yazıcıda **zaten atlanıyor** (`drain`) — track formatı
  `INFO_OUTPUT_FORMAT_CHANGED`'den alınır. Kodlayıcının ~1024 örneklik iç gecikmesi (≈21 ms) için
  bu WP **edit-list/`elst` yazmaz** (MediaMuxer API'si vermiyor); yani oynatıcıya göre ses
  ≲ 21–46 ms geç/erken kalabilir. Bu, cihazda ölçülecek bir **bilinen boşluk** (bölüm 9);
  gerekirse çözüm girişe 1 çerçeve sessiz ön-sarım + PTS kaydırma olur (burada uygulanmadı —
  ölçmeden gecikmeyi tahmin edip yanlış yöne kaydırmak daha kötü).
* **Mux sırası ve monotonluk:** `pending` listesi kendi iz içinde geliş sırasını korur;
  feeder PTS'leri kesin artan (testli). Ses ve video aynı `MediaMuxer`'a serpiştirilmiş gelir.
* **EOS:** `finish()` önce ses kuyruğunu boşaltır, sonra yazıcı iki kodlayıcıya da EOS yollar
  (mevcut `signalEos` + `drainUntilEos`).

## 5. Seviye güvenliği

Master zinciri: klip kazancı/pan/fade → şerit kazancı → toplama → master kazanç → **`LookaheadLimiter`
(−1 dBFS tavan, 5 ms look-ahead, 60 ms release; 4.1 varsayılanı)** → son sert clamp. Rapora
(`ExportReport.steps` + stage log): `audio: N blocks, limiter max reduction X dB, clipped C,
mix failures F, failed sources S` (kullanıcıya gösterim ayrı WP). `ExportReport.audioSampleRateHz/
audioChannels` = 48000/2 (ses varsa).

## 6. Kaynak okuma (Android, ince) ve havuz politikası

* `MediaCodecExportAudioSources.probe`: `MediaExtractor` ile ses izi başlığı (hız, kanal, süre) →
  `AudioTrackInfo`; `frameCount = ceil(durationUs · rate / 10⁶)` (biraz uzun güvenli: çözücü önce
  biter → sessizlik; kısa olsaydı kuyruk kırpılırdı). **Ses izi olmayan / demux edilemeyen kaynak**
  (ör. `.mcraw`) → `null` → plan `RATE_UNKNOWN` atlar = sessizlik + uyarı (hata değil).
* `MediaCodecForwardPcmDecoder` (sync polling): `seekTo` = `extractor.seekTo(PREVIOUS_SYNC)` +
  `codec.flush()`; her çıktı tamponu **kendi PTS'inden** türetilen mutlak kaynak örnek indisiyle
  (`PcmTime.sampleIndexAtOrAfterUs`, tam ters) bir `PcmChunk` olur. Çıkış hızı/kanal sayısı
  probe'dan farklıysa açılış **başarısız** olur (kaynak sessiz + uyarı; sessizce yanlış hız yok).
* `DecodedPcmSource` kuralları: pencere 64K kare (istek + 8192 geçmişe göre büyür); istek pencerenin
  gerisindeyse veya **> 1 s ileride** ise `seekTo(start − 4096)` (pre-roll: AAC overlap-add için),
  daha yakın ileri boşluk **decode edilerek geçilir** (seek'ten ucuz); decoder'ın düşürdüğü parça
  gerçek indisinde sıfırla doldurulur; akış bildirilenden erken biterse sonrası sessizlik, tekrar
  seek/decode yok; `[0, frameCount)` dışı sessizlik.
* `PcmSourcePool`: **aynı anda en çok 3 açık decoder** (LRU); karışım zaman sırasında ilerlediği
  için bir kaynak genelde tek bitişik aralıkta kullanılır. Mixer tembel tutamak tutar (ilk
  `read`'de açılır); tahliye edilen kaynak sonraki `read`'de yeniden açılır ve gereken yere seek eder.
  **Preflight:** plan kurulurken her ayrı kaynak bir kez açılıp bırakılır — "hepsi başarısız" durumu
  muxer düzeni seçilmeden bilinir.

## 7. Hata / iptal modeli

| Durum | Davranış |
| --- | --- |
| Kaynakta ses izi yok / probe başarısız | plan `RATE_UNKNOWN`: o klip sessiz, uyarı; export sürer |
| Decoder açılamaz (preflight veya sonra) | kaynak sessiz, **tek** uyarı, yeniden denenmez |
| Decoder okurken ölür | blok sessiz, decoder kapanır, uyarı, yeniden denenmez |
| Mixer bir blokta istisna atar | o blok sessiz, 1 uyarı, PTS ızgarası devam eder |
| Hiçbir kaynak açılamaz | **video-only** (`start(…,0,0)`), uyarılar, `AudioExportPrep.VideoOnly(skipped=true)`; export **başarılı** |
| Projede hiç ses klibi yok | video-only, `skipped=false` (kayıp yok) |
| Ses ayağı hazırlanırken istisna | video-only + `skipped=true` (export çökmez) |
| İptal (`onProgress` `ExportCancelled` atar) / yazıcı hatası | `finally`: `rawWriter.release()` (kodlayıcılar+muxer) sonra `audioSession.close()` (havuz+sağlayıcı); partial silinir |

`TimelineExportPlan.audioSkipped` (plan düzeyi) **"projede AUDIO şeridi klibi var"** işaretidir;
mevcut test sözleşmesi korunur. **Gerçek atlama** kararı ses ayağındadır
(`AudioExportPrep.VideoOnly.skipped`; log "timeline audio: skipped (…)", rapora `audio skipped: …`).
Ses ayağı hiç bağlı değilse (JVM testleri) eski satır aynen loglanır.

## 8. 4.3 / 4.4 için notlar

* **4.3 (şerit mute/solo/gain):** `TimelineMp4Exporter(audioTracks = { … })` yeni `TrackAudioState`
  listesini taşır; `AudioExportPlanner.prepare(tracks = …)` mixer'a geçirir. **WP 4.4'ten beri** varsayılan
  (`null`) = projenin WP 1.2 şerit bayrakları (`muted`/`solo`, 0 dB) — `TimelineAudioMix.trackStates`,
  önizlemeyle aynı fonksiyon.
  Planda olmayan ses (video klibin otomatik sesi) için bağlı AUDIO klibini plan üretmelidir.
* **4.4 (önizleme) — yapıldı:** plan/şerit/master/limiter tarifi `TimelineAudioMix`'e çıkarıldı; export
  planlayıcısı ve önizleme aynı fonksiyonları çağırır. Önizleme `MediaCodecExportAudioSources` +
  `PcmSourcePool`'u (≤ 3 decoder) aynen kullanır. Bkz. `docs/PREVIEW_AUDIO.md`.
* **4.5 (waveform):** aynı `DecodedPcmSource` üzerinden min/max kutuları.

## 9. Cihazda doğrulanacaklar / kalan boşluklar

* **A/V senkronu** (ses ≲ ~21–46 ms kayması, bölüm 4), oynatıcı farkları; gerçek MP4'te iki iz ve
  süreler (medya inceleyici / oynatıcı).
* **AAC priming:** ilk paketin PTS'i, `elst` olmaması; kodlayıcının giriş PTS'ini nasıl geçirdiği.
* **Decoder havuzu:** 3 eşzamanlı decoder gerçek cihazlarda açılabilir mi (kaynak çakışması),
  seek doğruluğu (`PREVIOUS_SYNC` + 4096 pre-roll), VBR/MP3'te seek sapması, HE-AAC (çekirdek hız ≠
  çıkış hızı → şimdilik açılış başarısız/sessiz), çok kanallı kaynaklarda kanal sırası.
* **Performans:** ses karışımının video render'ına eklediği süre; 250 ms önde besleme + `pending`
  yığılması (muxer'ın başlama anı); uzun filmde bellek düzlüğü.
* **MCRAW kaynaklarının sesi** (`.mcraw` konteynerinde gömülü ses native yoldan okunur):
  `MediaExtractor` bunları açamaz → şu an sessiz + uyarı. Native ses yolunun `PcmBlockSource`
  olarak bağlanması ayrı iş.
* Loudness hedefi / örnekleme-kanal seçimi timeline export'unda **uygulanmaz** (notlar rapora yazılır).
* In/Out aralığı timeline export'unda henüz yok (video planı tüm zaman çizgisini yazar).

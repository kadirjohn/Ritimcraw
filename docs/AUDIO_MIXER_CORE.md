# Ritimcraw — Ses mixer çekirdeği (WP 4.1, D15)

Bloklu (streaming) PCM mixer çekirdeği. Saf Kotlin, JNI yok, tamamen host-testli.
**MediaCodec / AudioTrack bağlaması bu çekirdekte YOK** (cihaz gerektirir): WP 4.2
(sesli MP4 export), WP 4.4 (gerçek zamanlı önizleme) ve WP 4.5 (waveform) bu çekirdeği
kullanır. Kaynak: `data/timeline/`. Eski tüm-PCM `AudioMixer`/`AudioPlan` API'si
**değişmedi** (karakterizasyon testleri yeşil); yeni API yanına eklendi.

## 1. Dosyalar ve API

| Dosya | İçerik |
| --- | --- |
| `PcmBlockSource.kt` | `PcmBlockSource` (akış girdisi) + `ShortPcmBlockSource`, `FloatPcmBlockSource`, `PcmSourceBlocks` (eski `PcmSource`'u uyarlar) |
| `PolyphaseResampler.kt` | `PolyphaseKernel` (windowed-sinc polifaz tablosu, önbellekli), `StreamResampler` (durumlu, kaynak penceresi üzerinde) |
| `AudioChannelMap.kt` | `ChannelLayout`, `AudioChannelMap` (mono pan / stereo denge / ITU downmix), `StereoDownmixSource` |
| `MasterLimiter.kt` | `LimiterConfig`, `LookaheadLimiter` (`process` / `flush` / `lookaheadFrames`) |
| `StreamingAudioMixer.kt` | `StreamingAudioMixer`, `TrackAudioState`, `DitherMode`, `MixDiagnostics`, `PcmQuantizer`, `TpdfDither` |
| `PcmTime.kt` | `PcmTime.ptsUs(sampleIndex, rate)` + tersi |
| `AudioPlan.kt` (genişletildi) | `AudioPlan.sourcePosition / sourcePositionAtMixOffset`, `exactSampleAt`, `SourcePosition`, `AudioPlacement.sourceStartResidual`, `PlacedClipAudio.trackId` |

```kotlin
// 1. Plan (eski, değişmedi): klipler, hızlar, yerleşim, şerit kimliği
val plan: AudioMixPlan = AudioPlan.mixPlan(project, audioProject, sourceRateHz = { rate(it) }, mixRateHz = 48000)

// 2. Mixer: kaynaklar istek üzerine açılır (klip ilk kez duyulurken), bellekte tüm PCM tutulmaz
val mixer = StreamingAudioMixer(
    plan = plan,
    sources = { sourceId -> decoderPool.open(sourceId) },   // PcmBlockSource? (null = eksik, raporlanır)
    tracks = listOf(TrackAudioState("a1", gainDb = -3f, muted = false, solo = false)),
    master = MasterAudioState.of(audioProject),
    limiter = LimiterConfig(),                               // null = limiter yok
    dither = DitherMode.OFF,
    maxBlockFrames = 1024,
)

// 3. Blok render: interleaved stereo float32, mix hızında, AYRILMIŞ tampon (tahsissiz)
mixer.renderBlock(mixStartSample, frames, out, outOffset = 0)
val block: FloatArray = mixer.renderBlock(mixStartSample, frames)   // kolaylık: yeni dizi döner

// 4. Canlı değişiklik (render iş parçacığında)
mixer.setTracks(newTrackStates); mixer.setMaster(newMaster)
mixer.diagnostics   // eksik kaynak / desteklenmeyen düzen / hız uyumsuzluğu
```

`PcmBlockSource.read(sourceSampleStart: Long, frames, out, outOffset)`:
`frames * channels` float (interleaved, −1..1) doldurur; istenen pencere
`[start, start+frames)` Long aralığında herhangi bir yerde olabilir; **`[0, frameCount)`
dışı her kare SESSİZLİK** (sarma/tekrar/tutma/istisna yok). Rastgele erişimdir (seek +
resampler geçmişi için küçük geri örtüşme istenir). Tek render iş parçacığı varsayımı.

## 2. Konumlar ve zaman

* **Tek konum formülü (AUD-06):** klibin mix örneği `k` (klip-yerel ofset `o = k − mixStart`)
  kaynağı şu kesirli konumda okur:
  `sourceStartSample + sourceStartResidual + o · sourceRate / mixRate`.
  Ofset terimi **tam rasyonel**: `o·sourceRate` Long çarpımı, `floorDiv/floorMod`; Double
  çarpımı yok, `Int` taşması yok (indeksler Long). `sourceStartResidual` = kırpılmış kaynak
  başlangıcının yuvarlamada kaybolan alt-örnek kısmı. `AudioPlan.sourceSampleAtMixOffset`
  bu sayının **yuvarlanmışıdır** (fark ≤ 0,5; testle sabit) — eski mixer'ın kendi formülü
  (`sourceStart + offset·ratio`, sıfır kalıntı) artık aynı fonksiyonu çağırır. Eşit hızda
  konum tam **kimlik**: `start + o`, kesir 0 (kalıntı bilerek atılır; yuvarlama da atardı).
* **Kapsam kuralı:** kaynak penceresi `[sourceStartSample, sourceEndSample) ∩ [0, frameCount)`
  dışı **sessizlik** — kırpılmış (trim) dışındaki gerçek ses süzgece de girmez (kenarda
  sızıntı yok). Film uzunluğu `totalMixSamples`; öncesi/sonrası sessiz.
* **PTS:** `PcmTime.ptsUs(k, rate) = floor(k · 1_000_000 / rate)` — örnek indeksinden
  **türetilir, biriktirilmez** (blok başına yuvarlanmış süre toplamı kayar: 1024 kare @44.1 kHz
  = 23219,95 µs). `k·1e6` çarpımı hiç oluşturulmaz (`k = q·R + r` bölünmesi; Long taşması yok,
  negatif k için gerçek floor). `sampleIndexAtOrAfterUs` seek için tersi.

## 3. Resampler (D15 "durumlu bantsınırlı")

Kaiser pencereli sinc, **polifaz tablosu**; tablo oran çifti başına bir kez kurulur
(`PolyphaseKernel.forRates`, önbellekli). Sıcak döngüde sin/cos/pow yok.

| Parametre | Değer | Gerekçe |
| --- | --- | --- |
| kesim | `0,4875 · s` çevrim/kaynak-örnek, `s = min(1, hedef/kaynak)` | −6 dB noktası düşük Nyquist'in %97,5'i: 44.1→48'de ses bandı (~19,6 kHz'e dek) ~0,1 dB içinde; aşağı örneklemede hedef Nyquist'in üstü alias'a düşmeden kesilir (alias filtresi **çekirdeğin kendisi**, `1/s` kadar gerilmiş) |
| pencere | Kaiser β = 8,6 (~87 dB durdurma bandı) | düz sinc'in ilk yan lobu yalnız −21 dB; 87 dB katlanan enerjiyi 16-bit taban gürültüsünün (−96 dB) altına iter |
| tap | `halfTaps = ceil(32 / s)` → yukarı/eşit oranda 64, 96→48'de 128 | geçiş bandı kaynak hızının ~%8,6'sı; **gerilir, kırpılmaz**, durdurma bandı orana göre bozulmaz |
| faz | 512 satır + 1 sarma satırı, komşu satırlar doğrusal enterpolasyon | enterpolasyon hatası < −100 dB; **her rasyonel oran** için tek tablo (44.1→48 = 160, 22.05→48 = 320 faz; tek tablo ikisine de yeter) |
| normalleştirme | her satır toplamı 1 | her fazda DC kazancı birim |
| üst sınır | kaynak/hedef ≤ 32:1 | tablo boyutu; aşılırsa klip sessiz + `unsupportedRates` |

**Durum:** `StreamResampler` kaynaktan kayan bir pencere (geçmiş + ileri bakış, `maxChunkFrames`
çıktı için boyutlandırılmış) tutar; blok sınırı, blok boyutu, seek ve `reset()` çıktıyı
**değiştirmez** — her çıktı yalnız kendi mutlak indeksine ve çevresindeki kaynak örneklerine
bağlıdır, tap sırası sabittir ⇒ **aynı girdi herhangi bir blok boyutuyla birebir aynı float'ları
verir** (testle sabit: 1, 7, 64, 1024, 4096; ayrıca dahili parçalama). Eşit hız: çekirdek hiç
çalışmaz, kaynak örnekleri kopyalanır (bit-exact). Hiçbir yerde tüm PCM tutulmaz; test, 3·10¹² örnek
uzaklıktan (Int'i çok aşan) başlayan bir render'ın yalnız gereken aralığı okuduğunu doğrular.

## 4. Konvansiyonlar (D15)

| Kaynak | Kural |
| --- | --- |
| mono | **sabit-güç pan** (`cos/sin`): merkez her kanalda 1/√2 (−3,01 dB), `L²+R²=1` her pan'de |
| stereo | **denge yasası**: merkez **(1, 1) = 0 dB, kazanç kaybı yok** (eski −3,01 dB düzelir). pan > 0: R=1, L=`cos(pan·π/2)` (±1'de tam 0); pan < 0 aynası |
| 5.1 (FL FR FC LFE BL BR) | ITU-R BS.775: `Lo = FL + 0,7071·FC + 0,7071·BL`, `Ro = FR + 0,7071·FC + 0,7071·BR`; LFE atılır. **Normalleştirilmez** (ön L/R birim kalır, stereo kaynak gibi; tepe riski limiter'ın işi) → sonra stereo denge |
| 7.1 (… BL BR SL SR) | 5.1'in surround çifti `(SL+BL)/√2`: `Lo = FL + 0,7071·FC + 0,5·BL + 0,5·SL` (R aynası) |
| diğer (3, 4, 5, 7, ≥9 kanal) | **desteklenmez**: klip sessiz + `diagnostics.unsupportedLayouts[clipId] = kanal` — tahmini katlama yok |

Eski `AudioMixer.renderBlock` (Int16, −3 dB stereo, alias'lı) **karakterizasyon referansı olarak**
kalır (testleri bilerek eski konvansiyonu sabitler); yeni konvansiyonlar `StreamingAudioMixer`'dadır.

## 5. Zincir

klip kaynağı → kanal katlama (5.1/7.1) → resample (eşitse kimlik) → klip kazancı → pan/denge
→ **fade in/out** → şerit kazancı → **şerit mute/solo kapısı** → toplama (float32, `acc`) →
master kazanç/mute → **limiter** → (isteğe bağlı TPDF dither) → son sert clamp ±1.

* **Fade:** doğrusal, depolanan niyet klip aralığına kısılır (`AudioPlan.fadeGain` ile aynı
  uçlar: giriş 0→1, çıkış bitiş kenarında 0, çakışınca çarpılır). Kazanç **mutlak ofsetten bir
  çarpma** (`off · 1/fadeLen`) — biriktirilen rampa değil; böylece sürüklenme yok ve blok
  kesimi tek bir biti değiştirmez. Pan/gain katsayıları klip başına bir kez hesaplanır.
* **Şerit durumu:** `TrackAudioState(trackId, gainDb, muted, solo)` listesi; `PlacedClipAudio.trackId`
  ile eşleşir. Duyulur ⇔ `!muted && (hiç solo yok || solo)`. **Mute her zaman kazanır** (mute+solo
  şerit sessiz; yine de diğerlerini susturur). Listede olmayan/şeritsiz klip "birim, solo değil":
  solo varken sessiz. Klibin kendi `muted`'ı şeritten bağımsız sessiz bırakır. Sessiz klip için
  kaynak hiç açılmaz.
* **Limiter** (`LookaheadLimiter`, algoritma referansı yalnız `core/src/Dynamics.cpp`): bağlı
  stereo tepe → gereken kazanç `min(1, tavan/tepe)` → son `lookahead+1` karede kayan **minimum** →
  birinci dereceden **release** (≥ minimum olamaz) → `lookahead+1` karede **hareketli ortalama**
  (tıkırtısız rampa) → gecikmeli ses × kazanç. **Garanti:** her kare için uygulanan kazanç
  ≤ o karenin gereken kazancı ⇒ `|çıkış| ≤ tavan` (gerçek aritmetikte; float yuvarlama < 1e-6).
  Tavanın altında kazanç **tam 1,0f**: sessiz sinyal bit-aynı geçer (yalnız gecikir). Varsayılan:
  tavan −1 dBFS (AAC enkoder aşımı için headroom), look-ahead 5 ms, release 60 ms.
  **Gecikme API'si:** `process` çıkışı `lookaheadFrames` kadar gecikir (reset sonrası ilk
  `lookaheadFrames` kare hazırlık sessizliği); giriş bitince `flush(out, off, max)` kuyruğu boşaltır
  (toplam `N + lookaheadFrames` kare; `[L, N+L)` işlenmiş girdi). **`StreamingAudioMixer` gecikmeyi
  kendisi telafi eder:** `renderBlock(t, n)` çıkış karesi `i` = mix zamanı `t+i` (limiter'ı plandan
  ileri okuyup besler; film sonu sonrası sessizlik olduğundan flush gerekmez). Sıralı olmayan `t`
  (seek) limiter'ı yeniden hazırlar.
* **Dither:** `DitherMode.TPDF_16` (varsayılan KAPALI) float çıkışa ±1 LSB(16-bit) TPDF ekler;
  gürültü (tohum, mutlak örnek, kanal) özetinden — blok boyutu/seek'ten bağımsız. **Stub**
  (dinleme testi yok); `PcmQuantizer.toPcm16` tüketici kenarında yuvarlar. AAC yolu (float) gerektirmez.
* **Tahsis:** klibin ilk duyulduğu anda ses başına bir pencere (resampler) açılır, bittiğinde
  bırakılır; blok yolu tahsis etmez. `maxBlockFrames`'den büyük istekler dahili parçalanır.

## 6. Kullanım notları — sonraki WP'ler

**WP 4.2 (sesli MP4 export, offline):** her kaynak için `PcmBlockSource` = MediaExtractor+MediaCodec
çözücüsü (kırpma/priming bilgisini kaynak içinde `read` penceresine çevirir; sınırlı çözücü havuzu).
`for (t in 0 until total step 1024) mixer.renderBlock(t, n, buf)` → float32 → AAC-LC. PTS:
`PcmTime.ptsUs(t, mixRate)` (İlk karenin indeksi; **asla** süre toplama). Limiter tavanı (−1 dBFS)
hazır headroom; In/Out aralığı = `mixStartSample` aralığı. Eski Int16 gereken yerde
`PcmQuantizer.toPcm16`. Son blok kısa olabilir; `total` plandan gelir (`flush` gerekmez).
Videonun kendi (linked) sesi, AUDIO şeridinde bir klip olarak planda yer aldığı sürece (`boundVideoId`) aynı yoldan girer; planda olmayan ses için plan (WP 4.3) önce klip üretmelidir.

**WP 4.4 (gerçek zamanlı önizleme):** render iş parçacığı `renderBlock`'u küçük bloklarla (256–1024)
çağırır; `setTracks`/`setMaster` aynı iş parçacığından (kazanç değişimi **yumuşatılmaz** — tıkırtı
gerekirse tüketici kısa rampa ekler). Seek = yeni `mixStartSample` ile çağrı (limiter otomatik
hazırlanır, `look-ahead` kadar fazladan karışım). Saat: mixer saat vermez; `AudioTrack.getTimestamp`
bağlaması ve video karesi seçimi WP 4.4'ün. `limiterMinGain` ölçer/uyarı için; `diagnostics`
kullanıcıya "ses işlenemedi" bildirimi için.

**WP 4.5 (waveform):** aynı `PcmBlockSource`'tan min/max kutuları; mixer'a gerek yok.

## 7. Bilinen boşluklar / cihaz bekleyenler

* **Decoder bağlaması yok:** `PcmBlockSource`'un MediaCodec uygulaması (seek/priming/trim, çözücü
  havuzu, geri-arama yoğunluğu), `AudioTrack` sink'i, saat/`getTimestamp`, ses odağı/rota — hepsi WP 4.2/4.4.
* **Dinleme kararları** (plan §6.3): 87 dB/Kaiser çekirdeğin ve doğrusal fade'in kulakla uygunluğu,
  limiter release'in müzikal davranışı, dither ihtiyacı — cihaz/dinleme.
* **Performans ölçülmedi:** 64–128 tap × iki satır enterpolasyonu × kanal × aktif klip; telefonda gerçek
  zamanlı yük ölçülmeli (gerekirse faz satırı enterpolasyonu kapatılıp `PHASES` artırılır).
* **Kazanç değişimi yumuşatma yok** (setTracks/setMaster anlık); kanal düzeni WAVE sırası varsayar
  (cihaz çözücüsünün gerçek sırası doğrulanmalı).
* Tek iş parçacığı; kaynak (`PcmBlockSource`) sahipliği/kapatılması çağıranın.

# Ritimcraw — Timeline waveform (WP 4.5)

Timeline'daki **ses blokları** (bağımsız ses klipleri ve bağlı video klibin ses
şeridindeki yarısı — ikisi de ses izinde durur) artık kaynağın dalga biçimini çizer.
Veri akışta üretilir (tüm PCM belleğe alınmaz), ikili birleştirmeli bir zoom
piramidinde tutulur, asset'in **içerik parmak izine** bağlı küçük bir dosyada
önbelleklenir. **Görsel doğrulanmadı** — çizim yalnız derlendi; cihazda bakılacaklar
§8'de.

## 1. Dosyalar

| Dosya | Rol | Test |
| --- | --- | --- |
| `data/audio/WaveformPyramid.kt` | `WaveformQuant` (8-bit nicemleme), `Waveform` (değişmez görünüm + `binsFor`), `WaveformBuilder` (artımlı piramit), `WaveformBinner` (blok → kutu), `WaveformGenerator` (akışta üretim, iptal, kısmi yayın) | `WaveformPyramidTest` (18) |
| `data/audio/WaveformCache.kt` | `WaveformKey` (parmak izi → anahtar), `WaveformCacheFile` (`.wfm` biçimi), `WaveformDiskCache` (atomik yazma, LRU kırpma), `WaveformMemoryCache` (bayt bütçeli LRU) | `WaveformCacheTest` (14) |
| `data/audio/WaveformRepository.kt` | `WaveformBackend` (platform sınırı), `WaveformState`, ilgi sayımı, yükleme sırası, iptal, kısmi durum | `WaveformRepositoryTest` (13) |
| `data/audio/WaveformMapping.kt` | klip dilimi (px) → kaynak örnek aralığı (trim dahil), görsel kazanç | `WaveformMappingTest` (5) |
| `data/audio/AndroidWaveformBackend.kt` | **ince Android bağı**: anahtar = `MediaFingerprinter` + `AndroidMediaProbe`; PCM = `MediaCodecExportAudioSources` (export'un decoder yolu, yeni MediaCodec kodu yok) | derlenir; cihazda doğrulanacak |
| `ui/timeline/TimelineWaveforms.kt` | Compose sağlayıcı (`revision` durumu), `rememberTimelineWaveforms`, ön-ayrılmış çizim tamponu, `drawWaveformSlice` | — (çizim) |
| `ui/timeline/TimelineSurface.kt` | ses bloğunda waveform Canvas'ı (dolgu üstünde, cue şeritleri + etiket altında) | — |
| `ui/timeline/TimelineScreen.kt` | **4 satır**: sağlayıcıyı oluşturur, `waveforms` + `audioProject`'i yüzeye geçirir | — |

## 2. Kutular (taban seviye)

- **256 örnek/kutu** (`Waveform.BASE_SAMPLES_PER_BIN`): 48 kHz'de ~5.3 ms, saniyede
  187.5 kutu. Kutular **kaynağın kendi örnekleme hızında** sayılır (44.1 kHz kaynak
  kendi örnekleriyle; mixer'ın AUD-06 kuralı).
- Her kutu bir **min** ve bir **max** taşır. Kaynak `PcmBlockSource` üzerinden
  8192 karelik bloklarla okunur; kutu toplayıcısı bloklar arasında yaşar, bu yüzden
  **blok kesimi sonucu değiştirmez** (1, 3, 255, 256, 257, 1000, 4096, 20000 karelik
  bloklarla aynı kutular — test). Son kısmi kutu tutulur
  (`binCount = ceil(frames / 256)`).
- **Kanallar: birleşik zarf.** Kutunun min'i *herhangi bir* kanalın en küçük örneği,
  max'ı en büyüğüdür (kanal zarflarının birleşimi; simetrik sinyalde
  `max(|L|, |R|)`). ~30 dp'lik bir şeritte kanal başına satır okunmaz; birleşim,
  yalnız bir kanalda olan tepeyi de gizlemez. Kanal başına veri tutulmaz.

## 3. Nicemleme

**8-bit işaretli doğrusal**, `-127..127 = -1..1`, **dışa yuvarlama**: min aşağı
(`floor`), max yukarı (`ceil`) yuvarlanır.

- Zarf hiçbir zaman küçülmez; sıfır olmayan bir tepe sıfıra yuvarlanmaz (0.0001'lik
  bir tık 1/127 olarak görünür). Hata `[0, 1/127)` ve yalnız dışa doğru (test:
  20 000 rastgele değer).
- Sessizlik tam 0; ±1 dışı değerler (float decoder taşması) kırpılır; NaN → 0.
- Logaritmik nicemleme seçilmedi: şerit doğrusal genlik çizer (düzenleyicilerin
  alışılmış görünümü), ~±15 px yükseklikte 8 bit doğrusal zaten pikselden incedir.

## 4. Zoom piramidi

- Seviye n+1 = seviye n'in **çiftlerinin** birleşimi (min'lerin min'i, max'ların
  max'ı). Tek kalan son kutu en sonda tek başına yukarı taşınır: her seviye
  `ceil(önceki / 2)` kutu, en üst seviye 1 kutu.
- Nicemleme monoton olduğu için **nicemlenmiş kutuları birleştirmek, float piramidi
  nicemlemekle birebir aynıdır** (test). Bu yüzden diskte yalnız taban seviye durur;
  piramit yüklemede O(n) ile yeniden kurulur (`Waveform.fromBase`).
- `WaveformBuilder` piramidi **artımlı** kurar: bir seviyenin sayısı çiftleşince son
  çift hemen üst seviyeye birleşir → üretim sırasında alınan anlık görüntü yeniden
  kurulum olmadan çizilebilir.
- Bellek: taban 375 B/s (48 kHz), tüm piramit ~750 B/s → **1 saat ≈ 2.7 MB**.

### Okuma: `binsFor(startSample, endSample, pixelCount, outMin, outMax)`

- Seviye seçimi (`levelFor`): kutusu bir pikselden **geniş olmayan en kaba seviye**
  (`256·2^L ≤ örnek/piksel`). Her piksel en az bir tam kutu kapsar (boşluk yok),
  yalnız birkaç kutuyu toplar. Taban çözünürlüğün altına yakınlaşınca seviye 0
  (komşu pikseller aynı kutuyu paylaşır).
- Piksel p, `[start + span·p/n, start + span·(p+1)/n)` örneklerini kapsar (Long
  aritmetik); değeri, ona **dokunan** kutuların min/max'ıdır → **muhafazakâr**: her
  sütun kapsadığı gerçek örnekleri içerir; tek örneklik tepe her zoomda görünür (test).
- Verisi olmayan sütun (0'dan önce, son'dan sonra, **henüz üretilmemiş**) `NaN`:
  sessizlikten (0) ayrıdır. Çizim `NaN`'ı merkez çizgisi olarak çizer.
- Tahsis yok: çıktı dizileri çağırandan.

## 5. Önbellek

### Anahtar

`WaveformKey` = parmak izinin **içerik** kısmı: `"<hashAlgorithm>:<sampleHash>:<sizeBytes>"`
(`MediaFingerprint`, WP 1.4: boyut + üç 64 KiB pencerenin SHA-256'sı). Dosya adı bu
kimliğin SHA-256'sının ilk 40 hex'i + `.wfm`.

- Taşınan / yeniden adlandırılan dosya **aynı** anahtarı korur (konum anahtarın
  parçası değil); baytları değişen dosya yeni anahtar alır → eski dosyaya hiç
  bakılmaz (geçersizleşme), eski dosya disk bütçesinde yaşlanıp silinir.
- Hash'i veya boyutu olmayan parmak izi → anahtar yok → bu oturumda waveform yok.
- Analiz sürümü ve kanal düzeni dosya **başlığında** doğrulanır (aşağıda); aynı içerik
  aynı kanal düzenini taşıdığı için anahtarda tekrarlanmaz.

### `.wfm` biçimi (big-endian)

```
u32  magic "RWFM"
u16  formatVersion    = 1
u16  analysisVersion  = 1   (kutu + nicemleme tarifi)
u8   quantization     = 1   (8-bit doğrusal, dışa yuvarlama)
u32  sampleRateHz
u16  channels
u16  samplesPerBin    (256)
u64  framesAnalyzed
u16  kimlik uzunluğu, ardından anahtar kimliği (UTF-8)
u32  binCount         (= ceil(framesAnalyzed / samplesPerBin) olmalı)
2 × binCount bayt     taban seviye, (min, max) sırayla, işaretli 8-bit
u32  CRC32 (yukarıdaki tüm baytlar)
```

Yalnız **tamamlanmış** waveform yazılır (kısmi olan reddedilir). Okumada herhangi bir
sapma — kısa dosya, yanlış magic, başka biçim/analiz/nicemleme sürümü, başka kimlik,
CRC uyuşmazlığı, tutarsız sayılar, min > max — **ıska** sayılır, dosya silinir ve
yeniden üretilir (test: her tek bayt bozulması, her kesme noktası, geçerli CRC'li
sürüm değişikliği).

- **Disk:** `cacheDir/waveforms/<key>.wfm` (platform silebilir; yeniden üretilebilir
  veri). Yazma: `.tmp` + rename (atomik). Bütçe **64 MiB** (≥ 40 saat ses), en eski
  erişilen (mtime; her isabette güncellenir) önce silinir; yarım kalmış `.tmp`'ler de.
- **Bellek:** bayt bütçeli LRU, **16 MiB**, içerik anahtarıyla (aynı içerikteki iki
  kaynak tek üretim paylaşır). Ekranda görünen bir bloğun waveform'u durum kaydında
  ayrıca tutulur; bütçe yalnız ekrandan çıkmışları etkiler.

## 6. Üretim, eşzamanlılık, iptal

`WaveformRepository` (saf Kotlin, `Executor` enjekte edilir):

1. **İlgi sayımı:** bir ses bloğu kompoze edilince `acquire(sourceId)`, kompozisyondan
   çıkınca `release`. Sanallaştırılmış şerit yalnız görünür pencere + pay kadar bloğu
   kompoze ettiği için bu, "ekrandakiler" demektir.
2. **Yükleme sırası:** bellek LRU → disk dosyası → decode + üretim → disk yazma.
3. **Sınırlı eşzamanlılık:** `withWorkers(threads = 1)` — tek, düşük öncelikli daemon
   iş parçacığı (önizlemenin kendi decode'u öncelikli kalsın; en çok 2'ye izin var).
   Aynı anda en çok bu kadar decoder açıktır.
4. **İptal:** bir kaynağı gösteren son blok gidince çalışan üretim iptal edilir; üretici
   her blok öncesi bayrağa bakar (gecikme ≤ 1 blok ≈ 170 ms ses). Kısmi iş atılır, disk
   yazılmaz; blok geri gelince baştan üretilir. Kuyrukta bekleyen iş hiç decoder açmadan
   biter. Proje kapanınca (`TimelineScreen` kompozisyondan çıkınca) `close()` hepsini
   iptal eder ve havuzu kapatır. İptalden sonra yeniden istenen kaynak **yeni** bir iş
   başlatır; eski işin sonuçları yok sayılır (jeton kontrolü).
5. **Kısmi gösterim:** üretim her 2048 taban kutusunda (~11 s ses) bir anlık görüntü
   yayınlar; `waveform(sourceId)` o ana kadar üretilen kısmı döndürür, şerit soldan sağa
   dolar. Kaba seviyeler tabandan en fazla kendi bir kutusu kadar geride olabilir.
6. **Kalıcı yanıtlar (oturum boyu):**
   - **Ses izi yok** (sessiz video) → `NoAudio`: waveform yok, **hata değil**, tekrar
     denenmez.
   - **`.mcraw`** → **WP 4.8'den beri waveform alır:** ortak sağlayıcı
     (`MediaCodecExportAudioSources`) MCRAW başlığını tanıyıp gömülü sesi native yoldan
     okur (tüm-klip PCM, süreç-geneli 256 MB önbellek — önizleme/export ile paylaşılır;
     `docs/AUDIO_EXPORT.md` §6.1). Waveform işçisi bloklayan `open` ile yüklemeyi bekler;
     piramit gerçek uzunluk üzerinden kurulur. Ön kısa devre artık yalnız still
     (`SourceKind.IMAGE`) kaynakları atlar. Gömülü sesi olmayan `.mcraw` → `NoAudio`.
   - Kimliklenemeyen (erişilemeyen) ya da decode edilemeyen kaynak → `Failed`
     (uyarı loglanır, çökme yok, bu oturumda yeniden deneme yok).

`onChanged` her durum değişiminde (kısmi ilerleme dahil) çağrılır; UI bunu bir
`revision` durumuna çevirir.

## 7. Çizim kuralları (`TimelineSurface`)

- **Nerede:** yalnız `TrackKind.AUDIO` şeridindeki bloklar (bağımsız ses klibi ve
  bağlı video'nun ses yarısı). Video şeridi değişmez (filmstrip).
- **Katman:** blok dolgusunun üstünde, cue şeritleri ve etiketin altında.
- **Yalnız görünen kısım:** blok zaten görünür dilim genişliğinde yerleşir; dilimin
  klip içindeki ofseti (`sliceOffset`, Double) `WaveformMapping.sourceSpan` ile kaynak
  örneklerine çevrilir: x pikseli kaynak karesi `sourceRange.start + x / pxPerFrame`,
  oradan `AudioPlan.exactSampleAt` (**mixer'ın kullandığı aynı kural**). Trim edilmiş
  klip, kaynağın tam çalınan bölümünü gösterir (test: kenarlar `placementOf`'un
  kaynak penceresiyle aynı).
- **Sütunlar:** 1 dp genişlik; zoom değişince örnek/sütun değişir → `binsFor` uygun
  piramit seviyesini seçer.
- **Kare başına tahsis yok:** min/max dizileri, aralık dizisi ve `Path` blok başına
  `remember` ile bir kez ayrılır (dilim genişlediğinde büyür). Tek bir dolu yol
  çizilir: üst kenar max (soldan sağa), alt kenar min (sağdan sola).
- **Yeniden çizim, yeniden kompozisyon değil:** sağlayıcının `revision`'u yalnız çizim
  lambda'sında okunur; waveform gelince/büyüyünce yalnız ses blokları yeniden çizilir.
  Oynatma sırasında da yalnız çizim fazı koşar (mevcut disiplin).
- **Kazanç:** klibin `AudioClip.gainDb`'si doğrusal ölçek olarak uygulanır (mixer'ın
  dB → doğrusal adımı), şeride kırpılır (taşan klip düz tepeli görünür — dürüst).
  **Mute** şekli düzleştirmez, rengi soldurur (alfa 0.45 → 0.2).
- **Renk:** `onSurfaceVariant` (seçili blokta `onPrimaryContainer`), alfa 0.45 —
  mevcut ses satırı dolgusu/etiketiyle uyumlu, sade. Yükseklik bloğun %80'i.
- **Waveform yoksa** (henüz yok / ses yok / hata): hiçbir şey çizilmez, mevcut düz
  blok görünümü korunur.
- Jest, zoom, oynatma ve sanallaştırma (görünür klip seti) **değişmedi**; bloğun
  pointer işleyicisi yok, tek dedektör aynı.

## 8. Cihazda doğrulanacaklar (görsel doğrulanmadı)

1. Ses klibi ve bağlı video'nun ses şeridinde waveform görünüyor mu; trim
   sonrası doğru bölüm mü (bilinen bir tık/clap'i ruler'la karşılaştır).
2. Zoom in/out sırasında seviye geçişlerinde sıçrama/titreme; uzun klipte (≥ 30 dk)
   yüksek zoom'da kaydırma akıcılığı (60 fps, kare başına tahsis yok).
3. İlk açılışta kısmi dolma (soldan sağa) ve ikinci açılışta anında görünme
   (disk önbelleği); uygulama önbelleği temizlenince yeniden üretim.
4. Hızlı kaydırmada iptal/yeniden başlama maliyeti (blok ekrandan çıkınca decoder
   kapanıyor mu, log'da takılan decoder yok mu).
5. Önizleme oynarken waveform üretiminin video decode'unu yavaşlatmadığı (tek düşük
   öncelikli iş parçacığı).
6. 44.1 kHz / mono / 5.1 kaynaklar, mp3/m4a/wav/flac/ogg/opus; HE-AAC (decoder
   çıkış hızı kapsayıcıdan farklıysa export yolu gibi `Failed` olur — bilinen boşluk,
   `docs/AUDIO_EXPORT.md`).
7. Sessiz video → düz blok, hata/log gürültüsü yok. **`.mcraw` (WP 4.8):** ses yarısında
   waveform görünüyor mu, Kütüphane editöründe duyulan sesle şekli uyumlu mu; ilk üretimde
   native yükleme süresi; gömülü sesi olmayan `.mcraw` düz blok.
8. Kazanç sürgüsü değişince ölçeğin güncellenmesi; mute'ta soluk görünüm.
9. Açık/koyu tema ve seçili blokta kontrast.

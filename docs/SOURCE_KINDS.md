# Kaynak türleri — `AUDIO` ve `IMAGE` (WP 2.2)

Ritimcraw kütüphanesi artık video dışı iki kaynak türünü katalogluyor: **ses** ve **durağan resim**.
Bu WP içe aktarma, probe, küçük resim ve kütüphane yüzeyini kapsar; **timeline'a ekleme yoktur**
(2.3 medya paneli, 3.2 resim klibi, 4.6 "Ses ekle").

| Dosya | İçerik |
|---|---|
| `data/SourceKinds.kt` | `SourceKind` (+ `AUDIO`, `IMAGE`, `UNKNOWN`), wire okuma/yazma, `SourceKindRules` (tüketici tablosu, `importKind`) |
| `data/MediaSignatures.kt` | Bayt imza tablosu (saf), tür eşlemesi, animasyon sezimi |
| `data/SourceMediaInfo.kt` | `AudioSourceInfo`, `ImageSourceInfo` (kalıcı alanlar), `ImageOrientation` (EXIF matematiği) |
| `data/SourceImportGate.kt` | İçe aktarma kapısının saf kararları (`ImportGateVerdict`), `AudioProbeCache` |
| `data/SourceRepository.kt` | Yeni alanlar, bilinmeyen tür/alan korunumu, bayt kanıtlı tür, `setAudioInfo` / `setImageInfo` |
| `engine/ImageThumbnails.kt` | Android: örneklenmiş + EXIF uygulanmış decode, bounds/EXIF/renk alanı okuma |
| `engine/ClipThumbnails.kt` | Türe göre yönlendirme (resim → decoder, ses/bilinmeyen → hiçbir şey açılmaz) |
| `ui/library/SourceImportRunner.kt` | Android: kapı (baş okuma + WP 4.7 probe) ve içe aktarma sonrası facts geçişi |
| `ui/library/SourceKindUi.kt` | Hata metinleri, bilgi sheet'i modeli + `RitimSheet` bilgi sayfası, tür glifleri |

## 1. Wire adları ve göç güvenli okuma (D17)

Kaynak kaydının `"kind"` alanı mevcut desenle (enum adı, BÜYÜK harf) yazılır:

| Tür | Wire | Not |
|---|---|---|
| `MCRAW` | `"MCRAW"` | değişmedi |
| `ENCODED` | `"ENCODED"` | değişmedi |
| `AUDIO` | `"AUDIO"` | yeni |
| `IMAGE` | `"IMAGE"` | yeni |
| `UNKNOWN` | **ham değer aynen** | bu sürümün tanımadığı her dize |

Okuma (`SourceKind.fromWire`):

- tam eşleşen bilinen ad → o tür (büyük/küçük harf duyarlı: `"audio"` bilinmeyendir);
- alan yok / dize değil / boş → `MCRAW` (WP 2.2 öncesi kayıtların eski varsayılanı — bunlar MotionCam klipleri);
- **başka her dize → `UNKNOWN`**, ham değer `MediaSource.unknownKind` içinde tutulur ve yazımda **aynen** geri yazılır.
  Artık MCRAW'a **düşmez**. `UNKNOWN` kaynak kütüphanede "Desteklenmeyen kaynak" olarak görünür, açılmaya
  çalışılmaz, küçük resim/probe/proxy/timeline/export'a girmez; aynı baytların yeniden içe aktarılması türünü
  değiştirmez (`SourceKindRules.importKind`).

**Bilinmeyen alanlar:** bir kayıttaki bu sürümün okumadığı anahtarlar `MediaSource.extras` içinde dosya
sırasıyla tutulur ve bilinen alanlardan sonra ham olarak (`ProjectJson.renderRaw`) geri yazılır. `"audio"` /
`"image"` nesnelerinin içindeki bilinmeyen anahtarlar da aynı şekilde (`AudioSourceInfo.extras`,
`ImageSourceInfo.extras`) korunur; yeniden probe bunları silmez. Tüm dizeler `JsonWire.quote` (D16) ile yazılır.

**Video kayıtları bayt-özdeştir:** `audio`/`image` alanları yalnız doluyken yazılır; WP 2.2 öncesi bir
MCRAW/ENCODED kaydı okunup yazıldığında birebir aynı kalır (`SourceKindsWireTest`).

**Eski sürüm notu (değiştirilemez):** WP 2.2 öncesi bir Ritimcraw sürümü `"AUDIO"` / `"IMAGE"` /
bilinmeyen türleri **MCRAW** olarak okur (eski `valueOf` + varsayılan). O sürüm bu dosyayı yeniden yazarsa
bu kayıtların türü `"MCRAW"` olur ve `audio`/`image`/bilinmeyen alanları kaybolur; o sürümde ses/resim satırı
açılınca MCRAW çözücüsü dürüstçe "okunamadı" der (çökme değil). Bu sürüme dönülünce, aynı dosyanın yeniden
içe aktarılması baytlardan türü onarır (`importKind`: bayt kanıtı `AUDIO`/`IMAGE` eski bir `MCRAW` kaydını
düzeltir). Ad tabanlı onarım (`heal`) video dışı türlere hiç dokunmaz.

### Kalıcı alanlar

```json
{"id":"…","uri":"…","fingerprint":"…","kind":"AUDIO","access":"OK","displayName":"song.mp3",
 "width":0,"height":0,"frameCount":0,"cfa":"","durationUs":221000000,
 "audio":{"format":"mp3","codec":"audio/mpeg","sampleRateHz":44100,"channels":2,"layout":"STEREO","durationApprox":true}}

{"id":"…","kind":"IMAGE", … ,"width":4032,"height":3024,"frameCount":0,"cfa":"","containerOrientationDeg":90,
 "image":{"format":"jpeg","exifOrientation":6,"colorSpace":"Display P3","animated":false}}
```

| Alan | Ses | Resim |
|---|---|---|
| `durationUs` | süre (WP 4.7 `durationUs`, konteyner düzeyi) | — |
| `audio.durationApprox` | süre tahmini (WP 4.7 `DURATION_APPROX`) → satırda `≈` | — |
| `audio.format` | `AudioFormat.wireName` (içerikten) | — |
| `audio.codec` | seçilen izin MIME'ı | — |
| `audio.sampleRateHz`, `channels` | **çözücü çıkışı** (HE-AAC'ta konteynerden farklı olabilir) | — |
| `audio.layout` | `ChannelLayout.name` | — |
| `width`/`height` | — | **saklanan** (yönsüz) piksel boyutu — video alanlarının kuralı |
| `containerOrientationDeg` | — | EXIF dönüşü (0/90/180/270, `ExifInterface.getRotationDegrees` kuralı: 5→270, 7→90) |
| `image.exifOrientation` | — | ham EXIF 1..8 (0 = yok); aynalamayı da taşır |
| `image.colorSpace` | — | decoder'ın bildirdiği renk alanı adı (boş = bildirilmedi) |
| `image.animated` | — | animasyon kanıtlandı (yalnız ilk kare kullanılır) |
| `image.format` | — | `jpeg`/`png`/`webp`/`gif`/`heif`/`avif` (imzadan; yoksa decoder MIME'ı) |

Görünen (dik) boyut `ImageOrientation.displaySize` ile hesaplanır; satır ve sheet bunu gösterir.

## 2. İçe aktarma kapısı

### Bayt imza tablosu (`MediaSignatures.detect`, ilk 4 KiB)

| İmza | Bayt | Tür |
|---|---|---|
| MCRAW | `"MOTION "` + sürüm 3 | MCRAW |
| DNG | TIFF (`II*\0` / `MM\0*`) + IFD0'da DNGVersion (0xC612) — ya da IFD başa sığmıyorsa yalnız imza | MCRAW (DNG mevcut yolunda kalır) |
| düz TIFF | TIFF, DNGVersion yok / geçersiz IFD ofseti | **ret** |
| MP4 video | `ftyp` @4, genel/video marka (isom, mp42, qt, 3gp…) | ENCODED |
| MP4 ses | `ftyp` marka `M4A ` `M4B ` `M4P ` `F4A ` `F4B ` | AUDIO |
| HEIF/HEIC | `ftyp` marka heic/heix/heim/heis/hevc/hevx/hevm/hevs/mif1/msf1 | IMAGE |
| AVIF | `ftyp` marka avif/avis | IMAGE |
| JPEG | `FF D8 FF` | IMAGE |
| PNG | `89 'PNG' 0D 0A 1A 0A` | IMAGE |
| GIF | `GIF87a` / `GIF89a` | IMAGE |
| WebP | `RIFF….WEBP` | IMAGE |
| WAV | `RIFF….WAVE`, `RF64….WAVE` | AUDIO |
| FLAC | `fLaC` | AUDIO |
| Ogg | `OggS` | AUDIO |
| ID3 | `ID3` + sürüm 2..4 (mp3; ADTS/flac da olabilir — probe çözer) | AUDIO |
| ADTS | `FFF` eşitleme, katman 00, örnekleme indeksi < 13 | AUDIO |
| MPEG ses | `FFE` eşitleme, sürüm≠01, katman≠00, bit hızı≠15, örnekleme≠3 | AUDIO |

İçerik kazanır; ad yalnız tek bağı çözer: **genel markalı `ftyp` + ad `.m4a/.m4b/.m4r/.m4p`** → AUDIO
(baytları video başıyla aynı olan yalnız-ses MP4). Kesik baş (imzanın tamamı yoksa) → bilinmeyen; hiçbir
sınır dışı okuma yok.

### Kapı kararları (`SourceImportGate.decide`)

| Bayt türü | Karar |
|---|---|
| AUDIO | **WP 4.7 `AudioProbe` (çözücü denemesi dahil) → `AudioImportAdvice.canImport`**; ret → `AudioImportKey` → string (en+tr). Kabul edilen sonuç `AudioProbeCache`'e yazılır (içe aktarma sonrası geçiş tekrar probe etmez). |
| IMAGE / MCRAW / ENCODED | kabul (tür baytlardan) |
| bilinmiyor + ad ses iddia ediyor | ret: `DAMAGED_HEADER` ("ses dosyası bozuk ya da eksik") |
| bilinmiyor + ad resim iddia ediyor | ret: `import_image_unreadable` |
| bilinmiyor + başka ad | kabul, tür yok → WP 2.2 öncesi seçici davranışı (ad kuralı; kötü dosya açılışta dürüstçe hata verir) |

Bayt ses kanıtlıyken ad/MIME, WP 4.7 ön-filtresi onları **makul** bulmuyorsa probe'a verilmez
(`audioRequest`: "song.jpg" içinde mp3 → ada göre `NOT_AUDIO` vetosu olmaz; içerik kazanır).

Kapının uygulandığı yerler:

- **SAF seçici** (kütüphane "+", boş kütüphane düğmesi): `SourceImportRunner.gate` IO'da, ret → snackbar.
  MIME filtresi `*/*` olarak kaldı: `audio/*` ve `image/*` zaten kapsanıyor; daraltmak sağlayıcının
  `.mcraw` için bildirdiği MIME'a bağımlılık getirirdi (mevcut MCRAW akışı değişmesin diye).
- **Paylaşım / "Birlikte aç"**: `ShareIntents.sniff` artık `AUDIO`/`IMAGE` döndürür, `CLAIMED_MIMES` ve
  manifest `audio/*` ekledi; ses ayrıca probe kapısından geçer (ret = sayılan reddedilen dosya).
- **Depo**: `SourceRepository.import` parmak izinin okuduğu başın ilk 4 KiB'ını aynı tabloyla sınıflar
  (`importKind`): bayt kanıtı AUDIO/IMAGE ad kuralını yener, video dışı kayıt ad kuralıyla videoya dönmez.
- **Klasörden içe aktarma** (Kitaplık) yalnız video uzantılarını listeler (değişmedi). WP 2.3: medya panelinin
  Klasör sekmesi aynı tarayıcıyı türün isim kuralıyla (ses/resim) açar ve önce bu kapıdan geçirir (`docs/MEDIA_PANEL.md` §7).

## 3. Probe

- **Ses** (`SourceImportRunner.persistAudio`): kapının önbelleğe aldığı `Supported` (yoksa yeniden probe) →
  `setAudioInfo`: süre, `durationApprox`, örnekleme hızı, kanal + düzen, codec, biçim.
- **Resim** (`persistImage`): `BitmapFactory` bounds (piksel çözmeden), `ExifInterface` yönü, `outColorSpace`
  adı, `outMimeType`; ilk 64 KiB'tan animasyon: GIF (iki görüntü tanımlayıcı ya da NETSCAPE2.0/ANIMEXTS
  döngü uzantısı), WebP (VP8X animasyon bayrağı / ANIM/ANMF), PNG (IDAT'tan önce acTL = APNG), HEIF/AVIF
  dizi markası (msf1/hevs/avis…). Animasyon → `animated=true`, bilgi sheet'inde "yalnızca ilk kare kullanılır,
  animasyon desteklenmez" notu.
- Video metadata probe'u (`MetadataExtractor`) yeni türleri **açmaz**; `MetadataBuilder.notVideo` tümü
  UNKNOWN bir kayıt döner. `AppNav.probeMetadata` video dışı türü doğrudan bu geçişe yönlendirir; proxy
  değerlendirmesi çağrılmaz.
- `SourceRepository` facts yazıcıları (`backfillStats`, `setAudioInfo`, `setImageInfo`) tek kilitle
  sıralanır: küçük resim geçişi ile facts geçişi aynı anda yazınca birbirinin alanını ezmez.

## 4. Küçük resim

- **Resim:** `ClipThumbnails.generate` türe göre yönlendirir → `ImageThumbnailDecoder`: bounds → EXIF →
  `inSampleSize` (`ImageOrientation.sampleSize`: uzun kenarı ≥ 256 tutan en büyük 2'nin kuvveti; 48 MP
  foto ~1/16 piksel ile çözülür) → tek `Matrix` (uzun kenar ≤ 256'ya ölçek, sonra EXIF planı: döndür, sonra
  aynala) → aynı `files/thumbnails/<id>.png` önbellek anahtarı. İstatistik olarak saklanan boyut +
  `containerOrientationDeg` = EXIF dönüşü yazılır; `ThumbnailRules.needsThumbnail` yeniden üretim
  korumasını değiştirmeden kullanır. Animasyonlu GIF/WebP → BitmapFactory'nin ilk karesi.
- **Ses:** bitmap yok (`hasBitmapThumbnail=false`); satır/hücre `ic_track_audio` glifli plaka gösterir
  (gerçek dalga formu WP 4.5).
- **Bilinmeyen:** uyarı glifi; hiçbir şey açılmaz.

## 5. Kütüphane

- **Rozet** (`LibraryRowModel.kindBadge`): MCRAW (MotionCam mavisi), MP4, ses → probe biçimi (MP3/AAC/M4A/
  WAV/FLAC/OGG/OPUS) → yoksa uzantı → yoksa `AUDIO`; resim → JPEG/PNG/WEBP/GIF/HEIF/AVIF → uzantı → `IMAGE`;
  bilinmeyen → rozet yok, satır "Desteklenmeyen kaynak".
- **Destek satırı:** resim → dik boyut (`3024×4032`); ses → süre (tahminse `≈`) + örnekleme (`44.1 kHz`);
  video değişmedi.
- **Tür filtresi:** `Tümü / Video / MCRAW / Sıkıştırılmış / Ses / Resim` (mevcut filtre menüsü + sıralama
  altyapısı; QA-26'nın her zaman boş DNG / Mi-Log / Fotoğraflar yer tutucuları kaldırıldı — Resim artık
  gerçek fotoğraf filtresi, DNG ve Mi-Log video türü olarak içe aktarılıyor). Bilinmeyen kaynak yalnız Tümü'nde.
- **Dokunma:** video → renk editörü (değişmedi); ses/resim/bilinmeyen → **klip editörü AÇILMAZ**, kısa bilgi
  sheet'i (`SourceInfoSheet`, `RitimSheet` kabuğu): tür, biçim, süre (≈), örnekleme, kanallar, codec / boyut,
  yön (döndürme + aynalama), renk alanı; notlar (animasyon, "renk editörü yalnız video/RAW", bilinmeyen tür
  açıklaması).
- Seçim çubuğundaki "Proxy oluştur" video dışı seçili satırları atlar. İçe aktarma tostu türü söyler
  ("Ses içe aktarıldı" / "Resim içe aktarıldı").
- a11y: video dışı glifler `contentDescription` taşır (tür adı); tüm yeni metinler en + tr.

## 6. Tüketici davranış tablosu

| Tüketici | MCRAW / ENCODED | AUDIO | IMAGE | UNKNOWN |
|---|---|---|---|---|
| Kütüphane dokunma (`SourceKindRules.opensEditor`) | editör | bilgi sheet'i | bilgi sheet'i | bilgi sheet'i |
| Paylaşım sonrası "editör / timeline" sorusu | sorulur | sorulmaz, "içe aktarıldı" snackbar | sorulmaz | — (paylaşım kapısı reddeder) |
| Per-klip export (`canExport`) | evet | hayır (editöre girmez) | hayır | hayır |
| Timeline medya paneli (`canAddToTimeline`, WP 2.3) | eklenir (linked pair) | **eklenir** (bağımsız ses klibi) | listelenir, eklenemez (`IMAGE_CLIPS_ENABLED`, 3.2) | listelenmez |
| Proxy (`ProxySourceKind.of`, seçim menüsü) | MCRAW/ENCODED | `null` → yok | `null` → yok | `null` → yok |
| Küçük resim (`ClipThumbnails`) | video motorları | glif, hiçbir şey açılmaz | decoder + PNG | uyarı glifi |
| `ThumbnailRules.needsThumbnail` | eskisi gibi | her zaman false | eskisi gibi | her zaman false |
| Video metadata (`MetadataExtractor.probe`) | okur | `notVideo` (boş) | `notVideo` | `notVideo` |
| Facts geçişi (`SourceImportRunner.probeAndPersist`) | — | `setAudioInfo` | `setImageInfo` | — |
| Gyro / gcsv eşleme (`canAttachGyro`) | yalnız MCRAW | hayır | hayır | hayır |
| Motor yolu (`SourcePathDecision.decideOrNull`) | MCRAW/ENCODED | `null` | `null` | `null` |
| Ad tabanlı tür onarımı (`heal`) | eskisi gibi | dokunmaz | dokunmaz | dokunmaz |
| Yeniden içe aktarma (`importKind`) | ad kuralı | bayt kanıtı | bayt kanıtı | **asla değişmez** |
| Kütüphane filtresi | Video / MCRAW / Sıkıştırılmış | Ses | Resim | yalnız Tümü |

`SourcePathDecision.decide` imzası değişmedi (video tüketicileri); video dışı türü görebilecek her yol ya
`SourceKindRules` kapısından ya da `decideOrNull`'dan geçer.

## 7. Sonraki WP'ler için notlar

- **2.3 (medya paneli):** tür seçimi `LibraryFilter.VIDEO/AUDIO/IMAGE.matches` ile aynı kuralı kullanmalı;
  ekleme izni `SourceKindRules.canAddToTimeline` — ses/resim yerleşimi geldiğinde bu tabloyu genişletin
  (fonksiyon kapsamlı `when`, derleyici zorlar). "Klasörden ekle" için `VideoTree.SUPPORTED_VIDEO_EXTENSIONS`
  dışına ses/resim uzantıları eklenirse içe aktarma yine `SourceRepository.import` + kapıdan geçmeli.
  Bilinmeyen kaynaklar eklenemez.
- **3.2 (resim klibi):** `width/height` saklanan boyuttur; çizim `ImageOrientation.plan(image.exifOrientation)`
  ile dikleştirilmeli (küçük resim ile aynı tablo). HEIF/AVIF'te EXIF + `irot` çift uygulanma riski cihazda
  doğrulanmalı. Animasyonlu kaynakta yalnız ilk kare.
- **4.6 (Ses ekle):** `SourceImportRunner.gate` / `AudioImportText` hazır; `AudioProbeResult` kalıcı değildir —
  kalıcı özet `MediaSource.audio`. Birden çok ses izi seçimi (`audioTracks`) bu WP'de saklanmıyor; seçili iz
  `AudioProbe`'un varsayılanıdır. `durationApprox` olan kaynağın süresine kırpmada güvenmeyin (WP 4.7 notu).
- **4.5 (waveform):** ses satırındaki glif plakası `SourceKindGlyph(AUDIO)`; gerçek dalga formu küçük resmi
  `hasBitmapThumbnail(AUDIO)` true yapılarak aynı `<id>.png` anahtarına yazılabilir.

## 8. Cihazda doğrulanacaklar (JVM'de doğrulanamaz)

- SAF seçicide ses/resim seçimi; ret snackbar metinleri (en/tr), içe aktarma tostu.
- `AudioProbe` kabul/ret gerçek dosyalarla (WP 4.7 listesi) ve kapının süresi (kullanıcı beklemesi).
- `BitmapFactory`/`ExifInterface` HEIC/AVIF/WebP/GIF davranışı; EXIF 2–8 küçük resimlerin dikliği ve
  aynalaması; HEIF'te çift döndürme olmadığı; 48 MP+ fotoğrafta bellek.
- Renk alanı adları (`outColorSpace`), animasyon notu.
- Kütüphane satır/ızgara görünümü: glifler, rozetler, tür filtresi, bilgi sheet'i (görsel doğrulanmadı).
- Paylaşım menüsünde ses dosyaları için Ritimcraw'ın görünmesi (manifest `audio/*`).

# Ses içe aktarma probe'u + biçim matrisi (WP 4.7)

Yalnız veri/mantık katmanı: `app/src/main/java/com/ritim/ritimcraw/data/audio/`. UI yok; henüz hiçbir üretim kodu çağırmaz. Tüketiciler: **2.4** (medya paneli, ses/video kaynağı satırı), **4.6** ("Ses ekle" akışı), **4.2** (ses export'u için kaynak bilgisi). Android bağımlılığı küçük bir arayüzün arkasında; testler sahte uygulama kullanır (JVM, cihazsız).

| Dosya | İçerik |
| --- | --- |
| `AudioFormatMatrix.kt` | `AudioFormat` (matris satırları), `AudioFormatMatrix` (uzantı/MIME ön filtresi, bayt imzası `sniff`, `identify`, `parseWavHeader`, `layoutFor`), `LayoutVerdict` |
| `AudioProbeResult.kt` | `AudioProbeResult` (`Supported` / `Unsupported` / `NeedsPermission` / `Unreadable`), `UnsupportedReason`, `UnreadableCause`, `AudioProbeWarning`, `DurationSource`, `AudioPriming`, `PcmEncoding`, `AudioTrackSummary` |
| `AudioExtractorPort.kt` | `AudioExtractorPort` + `AudioExtractorSession` (extractor), `CodecAvailability`, `TrialDecode`, `AudioTrackFormat` |
| `AudioProbe.kt` | `AudioProbe` (`suspend probe`), `AudioProbeRequest`, `AudioProbeOptions` |
| `AudioImportAdvice.kt` | `AudioImportAdvice` (sonuç → sembolik anahtarlar), `AudioImportKey`, `AudioImportNextStep`, iz seçimi `orderTracks` / `defaultTrack` |
| `AndroidAudioExtractorPort.kt` | `MediaExtractor` / `MediaCodec` / `MediaCodecList` uygulaması (derlenir, host testinde çağrılmaz) |

## 1. Kullanım

```kotlin
val probe = AudioProbe(AndroidAudioExtractorPort(context), AndroidCodecAvailability())

val result = probe.probe(AudioProbeRequest(uri, displayName, mimeType))   // suspend; ana iş parçacığında IO yok
val advice = AudioImportAdvice.of(result)                                   // canImport, primary anahtar, notes, nextStep
```

* `probe` asla dosya sorunu için istisna atmaz: her şey bir sonuçtur. İptal edilirse (`CancellationException`) bloklu extractor çağrısı interrupt ile kesilir (`runInterruptible`). Toplam üst sınır `totalTimeoutMs` (20 sn) → `Unreadable(TIMEOUT)`.
* `AudioProbeOptions.trialDecode = false` yalnız "metadata" isteyen çağıran içindir (uyarı `NOT_DECODE_TESTED`); içe aktarma kararı için açık bırak.
* Dosya seçici: `AudioFormatMatrix.pickerMimeTypes` = `audio/*`, `video/*`.

## 2. Biçim matrisi

İki aşama, ucuzdan pahalıya. **İçerik kazanır**: uzantı/MIME yalnız *iddia*dır (`declaredFormat`), sonuçtaki `format` baytlardan çıkar; ikisi çelişirse `Supported.warnings` içine `FORMAT_MISMATCH` girer (aynı kapsayıcı çiftleri — `.mp4` ama video izi yok, `.ogg` içinde opus — çelişki sayılmaz).

| Satır | Uzantı | MIME (iddia) | Bayt imzası | Extractor iz MIME'ı | Süre metadata'sı |
| --- | --- | --- | --- | --- | --- |
| `MP3` | mp3, mp2 | audio/mpeg, audio/mp3 | `ID3` ya da MPEG ses çerçevesi (`FF Ex`, layer ≠ 00) | audio/mpeg | **tahmin** (VBR/Xing'siz) → yürüyüşle doğrulanır |
| `AAC_ADTS` | aac, adts | audio/aac, audio/aacp, audio/x-aac | `FF F1` / `FF F9` (ADTS) | audio/mp4a-latm | **tahmin** → yürüyüşle doğrulanır |
| `M4A` | m4a, m4b, m4r | audio/mp4, audio/x-m4a | `ftyp` + video izi yok | audio/mp4a-latm, audio/alac | güvenilir |
| `WAV` | wav, wave, bwf | audio/wav, audio/x-wav, audio/vnd.wave | `RIFF…WAVE` / `RF64` | audio/raw (PCM int8/16/24/32, float), audio/g711-alaw/-mlaw | güvenilir (başlık yoksa/0 ise yürüyüş) |
| `FLAC` | flac | audio/flac | `fLaC` | audio/flac | güvenilir |
| `OGG_VORBIS` | ogg, oga | audio/ogg, application/ogg | `OggS` + iz vorbis | audio/vorbis | güvenilir |
| `OPUS` | opus | audio/opus | `OggS` + iz opus | audio/opus | güvenilir |
| `VIDEO_AUDIO` | mp4, m4v, mov, 3gp, mkv, webm, ts… | video/* | `ftyp` / EBML + **video izi var** | iz başına | güvenilir |
| `OTHER` | amr, awb, mka, caf, aif, wma… | audio/* (diğer) | — | herhangi | extractor+çözücü kabul ederse içe aktarılır |

ID3 etiketli aac/flac dosyası `MP3` imzası taşır; **iz MIME'ı** belirler (`identify`). WAV'ın `fmt ` parçası başlık baytlarından ayrıca okunur (`parseWavHeader`, extensible alt-biçimi çözülür): extractor reddettiğinde ADPCM/MP3-in-WAV gibi etiketler `NO_DECODER` olur (neden: "WAV biçim etiketi 0x2"), diğer her ret `DAMAGED_HEADER`.

### Akış

1. **Ön filtre** (`preFilter`, ağsız, dosya açmaz): fotoğraf/PDF/metin adı ya da MIME'ı (ve ses/video uzantısı yok) → `Unsupported(NOT_AUDIO)`. Bilinmeyen uzantı ya da `octet-stream` **geçer**: içerik karar verir.
2. İzin (`canRead`, `SecurityException`) → `NeedsPermission`; yok dosya → `Unreadable(NOT_FOUND)`; sağlayıcı hatası → `Unreadable(IO_ERROR)`; boş dosya → `DAMAGED_HEADER`.
3. İlk 4 KiB oku → `sniff` → extractor aç. Parser reddi: bilinen imza → `DAMAGED_HEADER` (WAV etiketi bilinmiyorsa `NO_DECODER`), imza yok → `UNKNOWN_CONTAINER`.
4. DRM (`isDrmProtected`, şifreli örnek) → `Unsupported(DRM)`; ses izi yok (yalnız video / iz yok) → `NO_AUDIO_TRACK`.
5. Ses izleri `orderTracks` sırasıyla denenir; ilk içe aktarılabilir iz seçilir (hepsi başarısızsa **tercih edilen izin** nedeni raporlanır). İz başına: örnekleme hızı/kanal raporlanmıyor → `DAMAGED_HEADER`; çözücü yok (`MediaCodecList`) → `NO_DECODER`; kanal düzeni (aşağıda); hız dönüştürülebilir mi (`4 kHz..768 kHz` ve `PolyphaseKernel.supports`) → `UNSUPPORTED_SAMPLE_RATE`; **gerçek çözme denemesi** (`trialDecode`: ilk paketler gerçek `MediaCodec` ile, 3 sn tavan) → `NO_DECODER` / `DRM` / `DECODE_FAILED`.
6. Çözücünün **çıkış** hızı/kanalı konteynerinkinden farklıysa (HE-AAC SBR: 24→48 kHz) rapor edilen değerler çıkış değerleridir (`containerSampleRateHz`/`containerChannels` ayrı tutulur, uyarı `DECODER_OUTPUT_DIFFERS`) ve yeniden denetlenir.
7. Süre türetme (§3), `priming`, uyarılar → `Supported`.

### Kanal düzeni (WP 4.1 ile)

`AudioFormatMatrix.layoutFor(channels, mask)` → `ChannelLayout` (`MONO/STEREO/SURROUND_5_1/SURROUND_7_1`, `AudioChannelMap` bunları stereo'ya katlar):

| Kanal | Sonuç |
| --- | --- |
| 1, 2 | `MONO`, `STEREO` (maske yok sayılır) |
| 6 | `SURROUND_5_1`; maske verilmişse FL FR FC LFE + (BL BR **ya da** SL SR) olmalı, değilse `UNSUPPORTED_LAYOUT` (6.0 hexagonal vb. yanlış matrisle katlanırdı) |
| 8 | `SURROUND_7_1`; maske verilmişse tam 7.1 |
| 3, 4, 5, 7 (ve ≤ 0) | `UNSUPPORTED_LAYOUT` |
| > 8 | `TOO_MANY_CHANNELS` |

Düzen sorunları çözme denemesinden **önce** (konteyner iddiasıyla) ve çıkış kanalı farklıysa yeniden bulunur: kullanıcı erken, anlaşılır neden görür. Karıştırıcı (WP 4.1) bu kaynağı zaten sessiz + `MixDiagnostics.unsupportedLayouts` ile işler; probe onu içe aktarma anında önler.

## 3. Süre türetme kuralı

`Supported.durationUs`, seçilen izin **konteyner düzeyi** uzunluğudur (encoder delay/padding **çıkarılmaz**; onlar `priming` alanında, kırpma WP 4.1 `PcmSource`'un işidir).

1. Extractor süresi **kullanılabilir** ⇔ `1 µs .. 72 saat`. Yok, `0`, negatif ve absürt (`Long.MAX_VALUE` gibi canlı yayın değerleri) = "bilinmiyor".
2. Kullanılabilir + güvenilir biçim → `METADATA`, `durationApprox = false`, **yürüyüş yok**.
3. Kullanılabilir + biçimin süresi **tahmin** (`AudioFormat.durationIsEstimated`: MP3, ham ADTS) → örnekler yürünür (`refineEstimatedDurations`, varsayılan açık):
   * uca varırsa → `DERIVED`, `approx = false`;
   * tavana çarparsa → metadata korunur: `METADATA_UNVERIFIED`, `approx = true`.
4. Bilinmiyor → örnekler yürünür:
   * uca varırsa → `DERIVED = son örnek zamanı + son örnek aralığı` (hata ≤ bir paket); tek örnek varsa `approx = true`;
   * tavana çarparsa ve dosya boyutu biliniyorsa → `DERIVED_EXTRAPOLATED` (`görülen süre × boyut / okunan bayt`), `approx = true`;
   * boyut bilinmiyorsa → `DERIVED_LOWER_BOUND` (görülen süre, **alt sınır**), `approx = true`;
   * hiç örnek yoksa → `Unsupported(DAMAGED_HEADER, "no samples")`; yürüyüş ortasında extractor çökerse kalan kısmi sonuç alt sınır olur (çökme hata değildir).
5. **Tavanlı iş**: en çok `maxScanSamples` (600 000) örnek **ve** `scanBudgetMs` (3 sn, saat enjekte edilebilir); saat 256 örnekte bir ve interrupt de orada denetlenir. Saatlik dosya sınırsız yürünmez.

`durationApprox` doğruysa `warnings` içinde `DURATION_APPROX` bulunur. UI ipucu: "≈" göster, **içe aktarmayı engelleme**.

## 4. İçe aktarma politikası (`AudioImportAdvice`)

`AudioImportAdvice.of(result)` → `canImport`, `primary: AudioImportKey` (başlık; içe aktarılabilirse `OK`), `notes` (yalnız içe aktarılabilir dosyada, sabit sırada), `nextStep` (`NONE / RETRY / PICK_AGAIN / CHOOSE_OTHER_FILE`). Anahtarlar `audio_import.…` biçiminde **sembolik** kimliklerdir (`AudioImportKey.key`); metin kaynağı değildir, 2.4 string resource'a bağlar. Örn. `audio_import.unsupported.no_decoder` → "bu dosya desteklenmiyor: çözücü yok".

| Sonuç | Birincil anahtar | Sonraki adım |
| --- | --- | --- |
| `Supported` | `ok` (+ notlar: biçim uyuşmazlığı, süre yaklaşık, çözücü çıkışı farklı, birden çok ses izi, çözme denenmedi) | — |
| `Unsupported(reason)` | `unsupported.<reason>` | başka dosya seç |
| `NeedsPermission` | `needs_permission` | dosyayı yeniden seç |
| `Unreadable(NOT_FOUND)` | `unreadable.not_found` | başka dosya / relink |
| `Unreadable(IO_ERROR / TIMEOUT)` | `unreadable.io_error` / `timeout` | yeniden dene |

**Varsayılan iz seçimi** (`orderTracks`, birden çok ses izi olan video): ① konteynerin *varsayılan* işaretlediği iz → ② `preferredLanguages` listesindeki dil (liste sırası; `tr` / `tur` / `tr-TR` aynı, `und` eşleşmez) → ③ en küçük iz indeksi (ilk ses izi). Video/diğer izler elenir. Seçilen iz içe aktarılamazsa (çözücü yok, 7 kanal…) sıradaki denenir. Tüm izler `Supported.audioTracks` içinde (iz seçici UI için), seçim `trackIndex`.

## 5. Kullanım notları

* **2.4 (medya paneli):** kaynak eklerken `probe` → `Supported` ise ses kaynağı satırı için `format`, `durationUs` (+≈), `sampleRateHz`, `channelLayout`, `hasVideo`, `language`; yukarıdaki anahtarlar hata/uyarı rozeti. `NeedsPermission` mevcut `MediaState.ACCESS_REQUIRED` yoluyla aynı eylemi (yeniden seç) kullanır. Probe sonucu **kalıcı değildir**; her içe aktarmada yeniden türetilir. Parmak izi süresi için `durationUs / 1000`.
* **4.6 ("Ses ekle"):** dosya seçici → `AudioFormatMatrix.pickerMimeTypes`; seçimden hemen sonra (UI iş parçacığı dışı bir coroutine'de) `probe`; `advice.canImport` false ise klip eklenmez, `primary` gösterilir. Birden çok iz varsa `audioTracks` ile seçici göster, varsayılan `trackIndex`. `Supported.trackIndex`, `PcmSource`'a (4.1) hangi extractor izini açacağını söyler; `priming` kırpma için oradadır.
* **4.2 (ses export'u):** kaynak hız/kanal bilgisi için `sampleRateHz`/`channels` (çözücü ÇIKIŞI) kullanılır; `AudioPlan.mixPlan(sourceRateHz = …)` buradan beslenebilir. `DURATION_APPROX` olan kaynağın süresine export kırpmasında güvenme: gerçek `frameCount` çözücüden gelmeli.

## 6. Cihazda doğrulanamayanlar (host testi kapsamaz)

Codec varlığı ve extractor davranışı cihaza/Android sürümüne özgüdür. Probe mantığı sahte portla JVM'de kilitlidir; aşağıdakiler **gerçek cihazda** bir kez elle denenmeli (`AndroidAudioExtractorPort`):

1. `MediaCodecList` `REGULAR_CODECS` yalnız `audio/raw`, mp3, aac, flac, vorbis, opus çözücülerini bildiriyor mu (özellikle **opus**, **flac**, 24-bit/float **WAV** `audio/raw`).
2. WAV: 24-bit paketli ve float için extractor `KEY_PCM_ENCODING` veriyor mu; 32-bit int, A-law/μ-law, extensible 5.1 kabul ediliyor mu; WAV extractor'ın ADPCM'i reddedişi (`NO_DECODER` yolu) beklenen mi.
3. `KEY_ENCODER_DELAY` / `KEY_ENCODER_PADDING` (mp3 LAME etiketi, MP4 `iTunSMPB`) extractor tarafından gerçekten doldurulur mu — doldurulmuyorsa `priming == null` kalır (hata değil).
4. `KEY_CHANNEL_MASK` 5.1/7.1 dosyalarda rapor ediliyor mu ve §2'deki maskelerle (`0xFC`, `0x183C`, `0x18FC`) uyumlu mu; çözücü çıkış maskesi aynı mı. Uyumsuz çıkarsa maske denetimi gevşetilmeli.
5. HE-AAC (SBR/PS): çözücü çıkış hızı/kanalı (`DECODER_OUTPUT_DIFFERS`) ve ilk `dequeueOutputBuffer`'ın boş (priming) tampon vermesi.
6. DRM: `MediaExtractor.getPsshInfo()` korumalı bir dosyada dolu mu; şifreli örnekte `SAMPLE_FLAG_ENCRYPTED`.
7. `extractor.setDataSource` hata veren dosyada `IOException` mı `RuntimeException` mı atıyor (her ikisi de `AudioSourceRejectedException`'a çevrilir, ama gerçek bir sağlayıcı I/O hatası da aynı yola düşer: başlık okuması az önce başardığı için "reddedildi" varsayılır).
8. Takılan SAF sağlayıcısında `runInterruptible` interrupt'ı `MediaExtractor` yerel okumasını gerçekten çözüyor mu; çözmüyorsa `totalTimeoutMs` sonrası thread geç döner (sonuç yine `TIMEOUT`, ama iş parçacığı o ana kadar meşgul kalır).
9. Büyük (saatlik VBR mp3, 10 saatlik opus) dosyada §3'ün yürüyüş süresi ve `scanBudgetMs` yeterliliği.

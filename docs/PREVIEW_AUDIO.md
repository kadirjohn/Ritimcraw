# Ritimcraw — Gerçek zamanlı önizleme sesi (WP 4.4, D15)

Timeline oynatılırken **tüm ses şeridi klipleri** (video kliplerin bağlı sesi + bağımsız AUDIO
klipleri; still sessiz) export ile **aynı tarifle** gerçek zamanlı karıştırılır ve **tek bir
`AudioTrack`** (MODE_STREAM, float, stereo, 48 kHz) üzerinden çalınır. Oynatma saati bu sink'in
**ses saatidir**: video kareleri ve playhead ondan seçilir. Mixer çekirdeği: `docs/AUDIO_MIXER_CORE.md`;
decoder bağı ve havuz: `docs/AUDIO_EXPORT.md` §6.

**Cihazda doğrulanmadı** (§9): A/V senkronu, gecikme, underrun, odak/rota davranışı — bu WP'de ses
duyulamadı; tüm karar mantığı host testli, Android tarafı ince bağdır.

## 1. Dosyalar

| Dosya | Rol | Test |
| --- | --- | --- |
| `export/TimelineAudioMix.kt` | **tek tarif**: `plan` (AudioPlan.mixPlan + link kapısı), `trackStates` (WP 1.2 bayrakları), `mixer` (master + −1 dBFS limiter), `skipWarnings` — export planlayıcısı ve önizleme ikisi de bunu çağırır | `PreviewExportParityTest` |
| `ui/timeline/playback/PlaybackClock.kt` | `PlaybackClock` sözleşmesi, `MonotonicPlaybackClock`, `TransportClock` (ses saati), `AudioClockMath`, `AudioEpoch`, `SinkClockSource` | `TransportClockTest` |
| `ui/timeline/playback/PreviewFeederCore.kt` | besleyici durum makinesi: priming, blok sırası, seek/pause/stop, son, underrun sayacı, takılma (stall) tespiti; `PreviewPcmSink`, `PreviewMixSource` arayüzleri | `PreviewFeederCoreTest` |
| `ui/timeline/playback/PreviewMix.kt` | `PreviewMixInput` (kesinleşmiş proje + ses projesi), `PreviewMix` (`TimelineAudioMix` üzerinden `StreamingAudioMixer`) | `PreviewExportParityTest` |
| `ui/timeline/playback/PreviewAudioEngine.kt` | besleyici iş parçacığı + komut kuyruğu; sağlayıcı/havuz/mix/sink yaşam döngüsü | `PreviewAudioEngineTest` |
| `ui/timeline/playback/AudioSystemPolicy.kt` | odak/gürültü/rota olay → eylem tablosu (`AudioFocusCoordinator`) | `AudioFocusCoordinatorTest` |
| `ui/timeline/playback/TimelinePlayback.kt` | oynatma döngüsünün saf kare seçimi (en yakın kare, son, tik gecikmesi) | `TimelinePlaybackTest` |
| `ui/timeline/playback/AudioTrackPreviewSink.kt` | **ince Android**: `AudioTrack` float stereo, non-blocking yazma, `getTimestamp`, 32-bit head genişletme | derlenir; cihazda |
| `ui/timeline/playback/AndroidAudioSystem.kt` | **ince Android**: `AudioFocusRequest`, `ACTION_AUDIO_BECOMING_NOISY`, `AudioDeviceCallback` | derlenir; cihazda |
| `ui/timeline/TimelineScreen.kt` | motor + odak bağlama, saatle sürülen oynatma döngüsü; eski ses efekti kaldırıldı | — |

## 2. Mimari

```
TimelineScreen (ana iş parçacığı)
  mixInput = (kesinleşmiş TimelineProject, AudioProject)   — sürükleme önizlemesi değil
  LaunchedEffect(mixInput) → engine.prepare(input)           — probe ilk oynatmadan önce, arka planda
  play:  focus.onPlayRequested() → engine.play(pts[startFrame], input, audible)
           clock.seek(from); clock.start()   (yeni nesil = generation)
           Start(gen, from, input) ───────────────► besleyici iş parçacığı (THREAD_PRIORITY_AUDIO)
  döngü: pos = clock.positionUs()                               ensureMix(input)  (değiştiyse yeniden kur)
         idx = TimelinePlayback.frameAt(pts, pos)               core.start(gen, from): pause+flush, mixer.reset,
         playhead = idx; renderPlanFrame(idx, PLAYBACK tier)      imleç = sampleIndexAtOrAfterUs(from)
         son kare → engine.stop()                               core.step(): 512 karelik bloklar, non-blocking
         çıkış (pause/scrub/plan değişimi) → engine.pause()        yazma; tampon dolunca play() + AudioEpoch → saat
```

* **Tek sink:** her şey bir `AudioTrack`'e gider; kaynak sayısı ne olursa olsun karışım mixer'dadır.
* **Kaynaklar:** `MediaCodecExportAudioSources` (export'un MediaExtractor+MediaCodec bağı, probe önbellekli)
  + tek `PcmSourcePool` (**en çok 3 decoder**, LRU) motorun ömrü boyunca yaşar: proje yeniden kurulunca
  decoder'lar sıcak kalır. Açılamayan/okurken ölen kaynak **sessiz + tek uyarı** (export'taki gibi) ve
  ekran yeniden açılana dek yeniden denenmez. Mixer'ın `missingSources` tanısı klip başına bir kez loglanır.
* **Render yolu tahsissiz:** tek önceden ayrılmış 512×2 float tampon; mixer'ın blok yolu tahsis etmez.
  (Tahsis yalnız başlatma/seek'te: start başına bir `AtomicLong`, epoch nesnesi.)
* **Log:** `ritim-preview-audio` etiketi — underrun (artış + toplam), sink açılamadı/yazma hatası/takılma,
  plan atlamaları (ses izi yok / kaynak yok), sessiz klipler.

## 3. Saat sözleşmesi (`PlaybackClock`, `TransportClock`)

`positionUs()` = proje zaman çizgisinde µs (0 = çıktı karesi 0; `TimelinePreviewPlan.ptsUs()` ve export
PTS ızgarasıyla aynı köken). `start()` / `pause()` / `seek(us)`; ana iş parçacığı. Her `start` ve koşarken
`seek` **yeni bir nesil** başlatır; besleyiciden gelen eski nesil epoch'u/raporu yok sayılır.

Mevcut nesil için konum:

| Durum | Konum |
| --- | --- |
| **PENDING** (besleyici henüz priming'de, epoch yok) | başlangıç konumunda **TUT** (görüntü sesi bekler → ikisi birlikte başlar). `grace` = 500 ms içinde epoch gelmezse oradan itibaren duvar saati (takılı decoder önizlemeyi sonsuza dek dondurmaz) |
| **AUDIO** (bu neslin `AudioEpoch`'u var) | `ptsUs(originSample + f)`; `f` = (1) taze `getTimestamp` → `(ts.frame − base) + (now − ts.nanoTime)·rate/1e9`; yoksa (2) `playbackHeadPosition − base`; o da ilerlemediyse (3) 0 (başlangıçta tut). **Yazılan karelerle kırpılır** (`f ≤ written`): underrun'da görüntü sesle birlikte durur |
| **MONOTONIC** (besleyici "ses yok" dedi: cihaz yok, sessiz proje, odak reddi, takılma) | raporun görüldüğü andaki konumdan duvar saati (`System.nanoTime`) |
| **PAUSED** | donmuş konum |

* **Bayat timestamp koruması:** `ts.nanoTime < epoch.startNanos` veya `ts.frame < base` olan timestamp
  reddedilir (seek öncesi timestamp görüntüyü zıplatamaz).
* **Taban (`baseFrames`):** flush'tan sonra, `play()`'den hemen önce okunan head konumu; konumlar ona göre
  **göreli** — platformun flush'ta sayacı sıfırlayıp sıfırlamaması fark etmez (testli).
* **Monotonluk:** bir başlangıç içinde konum asla azalmaz (head tahmini çıkış gecikmesi kadar öndedir;
  timestamp gelince görüntü geri adım atmak yerine bekler).
* **Sürüklenme:** saat cihazın sunduğu kareleri izler, duvar saatini değil (cihaz %0,5 yavaşsa 10 s duvar
  = 9,95 s konum; testli). µs, örnek indeksinden türetilir (`PcmTime.ptsUs`), biriktirilmez.
* Başlangıç örneği `sampleIndexAtOrAfterUs(from)` (≤ 1 örnek ≈ 21 µs yukarı yuvarlama).
* **Video karesi seçimi:** `TimelinePlayback.frameAt` = `PtsTimeline.frameAt`'in aynısı (en yakın kare,
  eşitlikte önceki; testle eşit), ikili arama. Tik: sonraki karenin vaktine kadar, 1–40 ms. Önizleme
  pompasının latest-wins / tier davranışı **değişmedi** (oynatma sırasında pompa `hold`, döngü PLAYBACK
  tier'da render eder).

## 4. Seek / pause / scrub / son

| Olay | Ses | Saat |
| --- | --- | --- |
| Play (her başlangıç, resume dahil) | sink pause + **flush**, `mixer.reset()` (limiter sıfırlanır), imleç = playhead örneği, tampon dolana dek ön-doldurma, sonra `play()` | yeni nesil, PENDING → AUDIO |
| Pause | `AudioTrack.pause()`; kuyruktaki kareler tutulur (sonraki play zaten flush eder) | donar; konum korunur |
| Seek | timeline'da seek = scrub/ruler/frame-step → hepsi önce **pause** eder; sonraki play yeni konumda yeniden doldurur (motorun `play(from)`'u seek + start'tır) | — |
| Scrub / kare adımı (jog) | **ses YOK** (bugünkü davranış korunur: scrub oynatmayı durdurur, kare adımı duraklatır; scrub/jog sesi bilinçli olarak yok) | PAUSED |
| Proje sonu (son kare gösterildi) | `stop()` = pause + flush (kuyruk düşer); oynatma durur, playhead son karede | PAUSED |
| Plan/proje değişimi (oynarken) | döngü yeniden anahtarlanır: pause → yeni mix ile play (yeniden doldurma) | yeni nesil |
| Rota değişimi | sink bırakılır; oynuyorsa o anki konumda yeni sink'le yeniden başlar | yeni nesil |

Besleyici durumları: `IDLE → PRIMING → PLAYING ⇄ PAUSED`, her yerden `UNAVAILABLE` (cihaz yok, sessiz
proje, yazma hatası, takılma: kuyrukta kare varken head **750 ms** ilerlemezse sink bırakılır, saat duvar
saatine geçer). Sonraki `start` yeni bir sink açmayı tekrar dener.

## 5. Besleme planı ve tampon boyutu (karar)

* **Blok:** 512 kare (48 kHz'de 10,7 ms) — komutlar bloklar arasında ≤ ~11 ms gecikmeyle işlenir.
* **Yazma:** `WRITE_NON_BLOCKING`; tampon dolunca ~5 ms bekle, sonra doldur. Kısmen kabul edilen blok
  bitirilmeden yenisi render edilmez (hiçbir kare iki kez render edilmez/atlanmaz; testli).
* **AudioTrack tamponu:** `max(2 × getMinBufferSize, 100 ms)` = 48 kHz'de çoğu cihazda **4800 kare**.
  Gerekçe: A/V senkronu gecikmeden etkilenmez (saat *sunulan* kareyi okur), pause anında durur, seek flush
  eder — gecikmenin kullanıcıya görünen tek etkisi oynatma başlangıcındaki ön-doldurmadır (render ≪ 100 ms).
  Öte yandan render iş parçacığı klip sınırında MediaCodec seek/açılışı (onlarca ms) yapar; 100 ms bunu
  underrun'sız geçirir. `PERFORMANCE_MODE_LOW_LATENCY` kullanılmadı (istediğimiz tamponu küçültür).
  Platformun yuvarladığı gerçek boyut `bufferSizeInFrames`'ten okunur.
* **Ön-doldurma:** tampon dolana (veya film sesi bitene) dek yaz, sonra `play()` + epoch.
* **Underrun:** `AudioTrack.getUnderrunCount()` artışı her adımda okunur, loglanır (artış + toplam).

## 6. Ses odağı ve rota (olay → eylem)

`AudioFocusCoordinator` (saf) + `AndroidAudioSystem` (ince). Odak: `AUDIOFOCUS_GAIN`, USAGE_MEDIA /
CONTENT_TYPE_MOVIE, `setWillPauseWhenDucked(false)`.

| Olay | Oynuyor | Eylem | Odak | Kazanınca devam |
| --- | --- | --- | --- | --- |
| Play (kullanıcı) | — | odak iste; **reddedilirse sessiz oynat** (duvar saati) | istenir | temizlenir |
| Pause / son / scrub (kullanıcı) | — | — | bırakılır (geçici kayıpla duraklatıldıysa tutulur) | — |
| `AUDIOFOCUS_LOSS` | evet | **dur** | bırakılır | temizlenir |
| `AUDIOFOCUS_LOSS_TRANSIENT` | evet | **pause** | tutulur | **ayarlanır** |
| `…_TRANSIENT_CAN_DUCK` | — | yok (sistem kısar) | tutulur | değişmez |
| `AUDIOFOCUS_GAIN` | hayır + devam ayarlı | **devam** | tutulur | temizlenir |
| `ACTION_AUDIO_BECOMING_NOISY` | evet | **pause** (otomatik devam yok) | bırakılır | temizlenir |
| `AudioDeviceCallback` (çıkış eklendi/çıktı) | — | **sink'i yeniden oluştur, konumu koru** (oynuyorsa) | değişmez | değişmez |

Kayıt anındaki ilk "eklendi" bildirimi (zaten bağlı cihazlar) değişim sayılmaz; yalnız `isSink` cihazlar.

## 7. Önizleme = export

* Plan, şerit kuralları, master ve limiter **tek yerde**: `TimelineAudioMix`. `AudioExportPlanner` ve
  `PreviewMix.build` ikisi de onu çağırır — ayrı kopya yok.
* **Şerit bayrakları** (WP 1.2 şeması `muted` / `solo`; şerit kazancı şemada yok → 0 dB): mute her zaman
  kazanır, solo varken solo olmayanlar sessiz (mixer kuralları). Export artık da aynı bayrakları kullanır:
  `TimelineMp4Exporter.audioTracks` varsayılanı `null` = proje bayrakları (önceden boş liste = hepsi açık;
  bayrakları değiştiren UI WP 3.1'de geleceği için bugün kullanıcıya görünen fark yok).
* **Link durumları** (`AudioProject`): yalnız ATTACHED yerleşir; DETACHED / REMOVED / LINKED_EDITED sessiz —
  ikisinde de `AudioPlan.mixPlan`'ın aynı kapısı.
* `PreviewExportParityTest`: aynı proje (bağlı ses + 44.1 kHz mono bağımsız ses + still) için önizleme
  planı == export planı; önizlemenin 512'lik bloklarla render ettiği float'lar export besleyicisinin
  niceleme kuralıyla 16-bit'e çevrilince export'un 1024'lük bloklarıyla **örnek örnek aynı**; mute, solo,
  REMOVED link ve master mute altında da.

## 8. Eski ses yolunun durumu ve bilinen boşluklar

* **Timeline'da `EditorAudioPlayback` yolu kapatıldı** (o anki video klibinin kendi sesini tüm-klip PCM ile
  çalan efekt ve denetleyici `TimelineScreen`'den kaldırıldı). **Kütüphanedeki tek-klip editörünün sesi
  değişmedi** (`ClipEditorScreen` → `EditorAudioPlayback`, dokunulmadı).
* **MCRAW kaynaklarının gömülü sesi önizlemede de sessiz** — export'ta olduğu gibi (`MediaExtractor` .mcraw
  açamaz → probe `null` → plan `RATE_UNKNOWN`). Eski yol bunu native tüm-klip PCM ile çalıyordu; bu bir
  **bilinçli gerileme**: önizleme artık export'un duyulacağını duyurur. Çözüm (ayrı iş): native MCRAW sesini
  `ExportAudioSources`'a bir `PcmBlockSource` olarak bağlamak — o zaman önizleme ve export birlikte kazanır.
* **Ses yarısı olmayan eski video klipleri** (metadata'da ses KNOWN değilken eklenmiş, bağlı AUDIO klibi yok)
  önizlemede de sessiz (export'la aynı). Eskiden kaynak ATTACHED ise çalardı.
* Başarısız kaynak ekran yeniden açılana dek sessiz kalır (havuzun hata hafızası).
* Kazanç değişimi yumuşatılmaz (mixer `setTracks` anlık); bayrak UI'ı gelince (3.1) değişim zaten oynatmayı
  yeniden başlatır (plan değişimi → yeniden doldurma).
* Çok uzun oynatmada (≈ 24,8 saat) 32-bit head sayacı genişletmesi testsiz (cihaz bağında).

## 9. Cihazda doğrulanacaklar

* **A/V senkronu:** dudak senkronu / alkış testi; `getTimestamp` ile seçilen karenin sesle hizası,
  başlangıçta (PENDING tutuşu → ilk timestamp) ve uzun oynatmada sürüklenme.
* **Gecikme:** play'e basma → ilk ses/kare; seek sonrası yeniden doldurma süresi; 100 ms tamponun gerçek
  boyutu (`bufferSizeInFrames`) ve `getMinBufferSize` değerleri.
* **Underrun:** klip sınırlarında (decoder açılışı/seek, 3'ten fazla kaynak ve LRU tahliyesi), 44.1→48 kHz
  resampler yükü, çok klipli projelerde `ritim-preview-audio` logundaki underrun sayısı.
* **Odak/rota:** telefon çağrısı (geçici kayıp → pause → bitince devam), başka müzik uygulaması (kalıcı kayıp
  → dur), bildirim sesi (duck), kablolu kulaklık çıkarma (pause), Bluetooth bağlama/kopma (sink yeniden
  oluşturma, konum korunur), cihaz yokken (duvar saati).
* **Flush'ta head sayacı:** platformun davranışı (sıfırlıyor mu) — saat iki durumu da destekliyor.
* `AudioTimestamp`'ın ilk geçerli olduğu an ve `playbackHeadPosition` tahminiyle farkı (görüntü tutması).
* Mute/solo bayraklarıyla (elle düzenlenmiş project.json) önizleme = export dinleme karşılaştırması.

## 10. Testler

`TransportClockTest` (17), `PreviewFeederCoreTest` (16), `AudioFocusCoordinatorTest` (10),
`TimelinePlaybackTest` (4), `PreviewExportParityTest` (6), `PreviewAudioEngineTest` (3, gerçek besleyici
iş parçacığı + sahteler). Export tarafının mevcut testleri (`AudioExportPlannerTest`,
`TimelineMp4ExporterTest`, `MediaPanelAudioExportTest`, …) değişmeden yeşil.

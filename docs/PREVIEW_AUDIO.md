# Ritimcraw — Gerçek zamanlı önizleme sesi (WP 4.4, D15)

Timeline oynatılırken **tüm ses şeridi klipleri** (video kliplerin bağlı sesi + bağımsız AUDIO
klipleri; still sessiz) — WP 4.8'den beri **ses yarısı olmayan video kliplerin kendi sesi** ve
**MCRAW gömülü sesi** de (§8) — export ile **aynı tarifle** gerçek zamanlı karıştırılır ve **tek bir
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
| `export/McrawAudioSources.kt` (WP 4.8) | MCRAW tüm-klip PCM önbelleği (`McrawPcmCache`, 256 MB LRU), `McrawExportAudioSources` (bloklayan + gerçek-zamanlı açılış), `RoutedExportAudioSources` (kapsayıcı türüne göre dal) | `McrawAudioSourcesTest`, `PreviewExportParityTest` |
| `export/MediaCodecExportAudioSources.kt` (WP 4.8) | **ince Android**: başlık sniff'i ("MOTION " v3), native okuyucu (`NativeMcrawAudioReader`), süreç-geneli önbellek | derlenir; cihazda |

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
* **Kaynaklar:** `MediaCodecExportAudioSources` (export'un sağlayıcısı, probe önbellekli; WP 4.8'den beri
  `.mcraw` → native tüm-klip PCM, diğerleri → MediaExtractor+MediaCodec — §8.1)
  + tek `PcmSourcePool` (**en çok 3 decoder**, LRU; havuz kaynakları **gerçek-zamanlı kapıdan**,
  `openRealtime`, açar) motorun ömrü boyunca yaşar: proje yeniden kurulunca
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
* **Kendi sesi kuralı (WP 4.8, §8.2):** ses yarısı olmayan video klibin kaynağının sesi — önizlemede ve
  export'ta aynı `TimelineAudioMix.plan` (`videoOwnAudio = true`) ile.
* `PreviewExportParityTest`: aynı proje (bağlı ses + 44.1 kHz mono bağımsız ses + still) için önizleme
  planı == export planı; önizlemenin 512'lik bloklarla render ettiği float'lar export besleyicisinin
  niceleme kuralıyla 16-bit'e çevrilince export'un 1024'lük bloklarıyla **örnek örnek aynı**; mute, solo,
  REMOVED link ve master mute altında da. **WP 4.8 ekleri:** bağlantısız video klibin kendi sesi (bağlı çiftle
  aynı örnekler = çift ses yok; REMOVED → sessiz); **MCRAW** bağlı çift + bağlantısız MCRAW klip (sahte native
  okuyucu, ortak önbellek: kaynak bir kez okunur) örnek örnek aynı; yükleme kuralı (yükleniyor = sessizlik,
  yüklenince sonraki bloktan devreye girer).

## 8. Eski ses yolunun durumu, MCRAW ve kendi sesi (WP 4.8)

* **Timeline'da `EditorAudioPlayback` yolu kapatıldı** (o anki video klibinin kendi sesini tüm-klip PCM ile
  çalan efekt ve denetleyici `TimelineScreen`'den kaldırıldı). **Kütüphanedeki tek-klip editörünün sesi
  değişmedi** (`ClipEditorScreen` → `EditorAudioPlayback`, dokunulmadı; WP 4.8 de dokunmadı).
* WP 4.4'ün bildirdiği iki gerileme (MCRAW sessiz, ses yarısı olmayan eski video klipleri sessiz) **WP 4.8'de
  giderildi** — önizleme ve export **birlikte** (tek sağlayıcı, tek tarif):

### 8.1 MCRAW gömülü sesi

* **Dal (kaynak türü):** `MediaCodecExportAudioSources` artık bir yönlendiricidir
  (`RoutedExportAudioSources`): kaynağın ilk 8 baytı MCRAW başlığıysa ("MOTION " + sürüm 3,
  `MediaSignatures.detect`; kaynak başına bir kez) → **native yol** (`McrawExportAudioSources`), değilse
  MediaExtractor + MediaCodec. Export, önizleme ve waveform aynı sınıfı kurduğu için üçü birlikte kazanır
  (`TimelineScreen.kt`'e dokunulmadı).
* **Native çağrılar (C++ değişmedi):** `nativeAudioInfoForFd` (= `[hız, kanal]`, başlık) ve
  `nativeReadAudioForFd` (= tüm klibin serpiştirilmiş 16-bit PCM'i) — Kütüphanenin CinemaDNG export'unun
  kullandığı tek-atımlık fd kapıları (her çağrı kendi geçici native `Source`'unu açar; fd natively dup'lanır).
  İnce sarmalayıcı: `NativeMcrawAudioReader`; mantık sahte okuyucu arkasında host testli.
* **Kütüphane = timeline:** Kütüphanenin MP4 export'u MCRAW sesini **ham** olarak yazar (klibin kendi hızı ve
  kanal düzeni); `nativeAudioNormalize` (BS.1770 loudness) ve `nativeAudioReshape` (remix + resample) **yalnız**
  iş ayarlarında loudness hedefi / çıkış hızı-kanalı seçilmişse koşar — bunlar teslim tercihidir, klibin sesi
  değil (tek-klip editörü de ham PCM'i çalar). Timeline da **aynı ham PCM'i** kullanır: normalize/reshape
  YOK; 48 kHz'e resample ve kanal eşleme mixer'da (WP 4.1). Hız/kanal `nativeAudioInfo*`'dan.
* **Uzunluk:** MCRAW başlığı ses uzunluğunu vermez → probe kare sayısı `OPEN_ENDED_FRAMES` (2^40); her okuma
  yerleşimle sınırlıdır, gerçek sonun ötesi sessizlik (PcmBlockSource sözleşmesi) — uzunluk hiç kısa tahmin
  edilmez. Bloklayan açılış gerçek uzunluğu bildirir (waveform bunu kullanır).
* **Bellek — tavanlı LRU (karar: 256 MB):** `McrawPcmCache` süreç genelinde **tek**; her kaynağın PCM'i
  **bir kez** okunur ve önizleme, waveform ve export arasında paylaşılır. Toplam yerleşik PCM ≤ **256 MB**;
  yeni klip eklenirken en eski kullanılan(lar) bırakılır. Gerekçe: 256 MB ≈ 48 kHz stereo 16-bit'te
  **~24 dk** (11 MiB/dk) — çok klipli bir timeline'ın kamera çekimleri sıcak kalır. PCM **Java yığını dışında**
  (doğrudan `ByteBuffer`) tutulur: uygulamada `largeHeap` yok ve ~256 MB'lık Java yığın sınırıyla yarışmamalı.
  Tavandan büyük **tek** klip yüklenmez (sessiz + uyarı; sınır bozulmaz). Bırakılmış ama hâlâ açık bir
  kaynağın tuttuğu kayıt o kaynak kapanınca serbest kalır (havuzlar en çok 3 açık tutar) → en kötü durum
  tavan + birkaç açık klip. Yükleme sırasında geçici olarak bir klibin PCM'i Java yığınında da bulunur
  (JNI dizisi; tek yükleyici iş parçacığı → aynı anda en çok bir klip).
* **Yükleme kuralı (besleyici bloklanmaz):** native okuma yalnız **tek** "ritim-mcraw-audio" iş parçacığında.
  Önizleme havuzu kaynakları `openRealtime` ile açar: kaynak hemen döner; PCM yerleşik değilse yükleme başlar
  ve o kaynak **yüklenene kadar sessizlik** okur; yükleme biter bitmez **sonraki bloktan** gerçek örneklerle
  devreye girer (başlangıçta küçük bir tık olabilir; geçiş yumuşatılmaz). Yükleme başarısızsa sonraki okuma
  hata atar → havuz kaynağı başarısız sayar (tek uyarı, sessiz, ekran yeniden açılana dek yeniden denenmez;
  önbellek başarısızlığı hatırlamaz — yeni ekran yeniden dener).
  **İleri bakış:** `PreviewMix.render` start/seek'te ve sonra her 1 s'de bir, imleçten itibaren **10 s** içinde
  çalacak klipleri `prefetch` ile ipucu verir → yükleme oynatma kafası gelmeden başlar (tahsissiz döngü;
  yerleşik/yüklenen kaynak için yalnız bir harita bakışı).
  Export ve waveform `open` ile **bloklayarak** bekler (zaman aşımı 120 s → kaynak sessiz + uyarı).
* **Waveform:** `.mcraw` artık waveform alır — aynı sağlayıcı, bloklayan açılış (`docs/WAVEFORM.md`).

### 8.2 Ses yarısı olmayan video klipler ("ses ekli")

`AudioPlan.playsOwnAudio` + `mixPlan(videoOwnAudio = true)` (`TimelineAudioMix.plan` her zaman açar):

| Video klibi (VIDEO şeridinde, `kind = VIDEO`, kaynağı var) | Karışıma giren |
| --- | --- |
| `linkedAudioId == null`, kaynakta ses var, link **ATTACHED** (varsayılan) | **klibin kendi sesi** — klibin zaman aralığı ve kaynak ofsetiyle, ses klibiyle birebir aynı yerleşim (`placementOf`), `boundVideoId` = kendisi, şerit = video şeridi |
| link DETACHED / REMOVED / LINKED_EDITED | hiçbir şey (uyarısız) |
| bağlı ses yarısı **var** (`linkedAudioId` → AUDIO klibi) | **yalnız ses yarısı** — çift ses YOK |
| `linkedAudioId` sarkıyor (yarı tek başına silinmiş) veya göç kaydı `extras.droppedLinkedAudioId` | hiçbir şey — **silinen ses geri gelmez** (karar) |
| kaynakta ses izi yok / still (`IMAGE`) / metin | hiçbir şey, **uyarı yok** (istenen bir ses yoktu) |

* Şerit kuralı: video şeridinin `muted` bayrağı kendi kliplerinin sesini susturur; video şeridinin `solo`'su
  ses solosu **değildir** (ses şeritlerini susturmaz); bir ses şeridi solo'daysa video kliplerin kendi sesi de
  (solo olmayan her şerit gibi) susar. Kazanç/pan/fade: klip kimliğine göre `AudioClip` satırı (yoksa birim).
* Klip hızı: şemada `sourceRange` ve `timelineRange` süreleri eşittir (hız alanı yok) — yerleşim ses klibiyle
  aynı kuralla; bir hız alanı gelirse ikisi birlikte değişir.
* **Davranış değişikliği (D14 ruhu: Kütüphanede duyulan = timeline'da duyulan):** bu klipler artık hem
  önizlemede hem **export'ta** ses getirir (WP 4.2–4.4 export'u onları sessiz yazıyordu). Yalnız video
  kliplerden oluşan, kaynaklarında ses olan bir proje artık **sesli** MP4 üretir.

### 8.3 Kalan bilinen boşluklar

* Başarısız kaynak ekran yeniden açılana dek sessiz kalır (havuzun hata hafızası).
* Kazanç değişimi yumuşatılmaz (mixer `setTracks` anlık); bayrak UI'ı gelince (3.1) değişim zaten oynatmayı
  yeniden başlatır (plan değişimi → yeniden doldurma).
* Çok uzun oynatmada (≈ 24,8 saat) 32-bit head sayacı genişletmesi testsiz (cihaz bağında).
* MCRAW yüklemesi bitene kadar o klip sessiz (ileri bakış bunu çoğunlukla gizler; doğrudan uzun bir MCRAW
  klibin ortasına seek edip play'e basınca ilk yükleme süresi kadar sessizlik duyulur). Geçişte fade yok.
* Bellek baskısında (`onTrimMemory`) önbellek kendiliğinden boşaltılmaz (tavan yine geçerli).
* Video şeridindeki kendi sesin waveform'u yok (waveform yalnız AUDIO şeridi bloklarında çizilir).

### 8.4 Klip ses alanları ve "Sesi ayır" (WP 4.3)

* **Klip alanları tek yerde:** seviye (`gainDb`), pan (−1..+1, sabit güç), fade in/out (ms; mixer'da örnek
  hassas, klipten uzunsa render'da kırpılır) — klibin `AudioClip` satırı (`AudioProject`, kimlikle birleşir).
  Mix (`ClipAudioState.of`), export ve waveform aynı satırı okur; ikinci kaynak yok. Satır yoksa birim.
* **Bağlı çift:** video `linkedAudioId` → ses klibi (otorite); iki yarı da `linkId = "l-<videoId>"` taşır
  (1.2 şeması; split'in sağ parçaları ve çoğaltma **yeni** çift kimliği alır). Taşı / trim / böl / çoğalt / sil
  **birlikte** (ses yarısından yapılan da çifte uygulanır); karşı şerit kilitliyse düzenleme reddedilir + uyarı.
* **Sesi ayır** (`TimelineEdit.DetachAudio`): bağ kopar, ses bağımsız klip olur (başka ses şeridine taşınabilir);
  video `extras.detachedAudioId` alır → `AudioPlan.playsOwnAudio` false → videonun **kendi sesi çalmaz**.
  Sonuç: tek ses, **çift ses yok** — kural `TimelineAudioMix.plan` içinde, önizleme = export. İşaret D17
  extras'ında kaydedilir/yüklenir (yeniden açınca çift ses dönmez); split/çoğaltma işareti taşır.
* Ses yarısı tek başına silinmek istenirse önce **Ayır**, sonra **Sil** (video sessiz kalır — silinen ses
  geri gelmez kuralı).
* Kaynak başına AUD-02 link kaydı (DETACHED/REMOVED) kapısı değişmedi; timeline'daki eski "Bağlı ses"
  düğmeleri kaldırıldı (klip düzeyi **Ayır** onların yerini aldı). Eski bir projede kalmış kaynak kaydı için
  geri yükleme UI'ı artık yok (bilinen boşluk).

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
* **WP 4.8 — MCRAW:** gerçek `.mcraw` çekimin gömülü sesi timeline önizlemesinde ve export'ta Kütüphane
  editöründe duyulanla **aynı** mı (seviye, hız, kanal; A/V hizası — ses örnek 0 = klibin ilk karesi
  varsayımı); `nativeReadAudioForFd` süresi (uzun klipte yükleme kaç ms/s), ileri bakışın klip başındaki
  sessizliği gizleyip gizlemediği, seek sonrası yükleme sessizliği ve yüklenme anındaki tık; 256 MB tavanda
  çok klipli projede bellek (native heap) ve LRU tahliyesi; sniff'in SAF/`content://` URI'lerinde çalışması;
  önizleme + waveform + export'un aynı anda farklı native `Source` açmasının (ayrı iş parçacıkları) güvenli
  olduğu.
* **WP 4.3 — Ayır:** bağlı çiftte Ayır'dan sonra tek ses (çift yok), ayrılan sesin başka şeride taşınınca
  aynı yerde çalması; seviye/pan/fade'in önizleme ve export'ta aynı duyulması (doğrulanmadı — cihaz yok).
* **WP 4.8 — bağlantısız video:** eski (ses yarısı olmayan) bir video klibinin sesi önizlemede ve export'ta
  çalıyor mu; bağlı çiftte çift ses olmadığı; ses yarısı silinmiş klibin sessiz kaldığı; DETACHED/REMOVED.

## 10. Testler

`TransportClockTest` (17), `PreviewFeederCoreTest` (16), `AudioFocusCoordinatorTest` (10),
`TimelinePlaybackTest` (4), `PreviewExportParityTest` (9; WP 4.8 +3: bağlantısız video kendi sesi / çift ses
yok / REMOVED, MCRAW parity, MCRAW yükleme kuralı), `PreviewAudioEngineTest` (3, gerçek besleyici iş parçacığı +
sahteler; gerçek-zamanlı kapı), `McrawAudioSourcesTest` (1: önbellek bellek tavanı / LRU). Export tarafının mevcut testleri (`AudioExportPlannerTest`,
`TimelineMp4ExporterTest`, `MediaPanelAudioExportTest`, …) değişmeden yeşil.

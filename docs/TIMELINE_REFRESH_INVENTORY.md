# Ritimcraw — Timeline Yenileme: Faz 0 Envanteri

**Kapsam:** [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) Faz 0 — WP 0.1 (bu belge), WP 0.2 (fixture'lar), WP 0.5 (§7 mixer denetimi).
**Taban:** dal `timeline-new-refresh`, commit `32536c8f` (2 Aralık 2026). Satır numaraları bu tabana göredir; yol kökü `app/src/main/java/com/ritim/ritimcraw/` (aksi belirtilmedikçe).
**Yöntem:** yalnızca kod okuması + gerçek cihaz dosyasının anonimleştirilmiş kopyası (`app/src/test/resources/fixtures/project/`). Kod davranışı değiştirilmedi. Doğrulanmayan şey "doğrulanmadı" diye işaretlidir.
**Kural:** bu belgede yalnızca Ritimcraw vardır.

---

## 1. `project.json` yapısı

### 1.1 Tek dosya, çok sahip

Tüm kalıcı uygulama durumu **tek dosyada**: `context.filesDir/project.json` (`MainActivity.kt:66`, `ui/AppNav.kt:264`). Bugün **tek bir proje** vardır; "Projects" ekranı yalnızca boş durum + "timeline'ı aç" düğmesi (`ui/projects/ProjectsScreen.kt:1-75`, `AppNav.kt:4537`), timeline yolu `timelineOpen` bayrağıdır (`AppNav.kt:1090`, `:3109`).

Dosya, **bölüm başına bir store** ilkesiyle yazılır: her store yalnızca kendi bölümünü yeniden render eder, öbürlerini ayrıştırıp ham olarak geri yazar (§1.3).

| Bölüm (anahtar) | Sahibi (dosya) | Şekil | Bölüm sürümü | Not |
| --- | --- | --- | --- | --- |
| `version` (kök) | `ProjectFile` / `ProjectMigrations` | sayı | — | **2** (= `CURRENT_VERSION`). §1.2 |
| `grades` | `GradeStore` (`data/GradeStore.kt`) | nesne, **anahtar = sourceId** → v2 kayıt | kayıt başına `v2:2` | §3 |
| `sources` | `SourceRepository` (`data/SourceRepository.kt:278`) | dizi, `MediaSource` | yok | id = parmak izinin ilk 16 hex'i (`idFrom`, `:821`) |
| `exports` | `ExportStore` (`export/ExportStore.kt`) | dizi, `ExportJob` | yok | iş başına grade snapshot'ı + (timeline işinde) timeline snapshot'ı gömülü |
| `luts` | `LutStore` (`data/LutStore.kt`) | dizi `{id,name,interp?}` | yok | `.cube` dosyası ayrı: `files/luts/` |
| `timeline` | `TimelineStore` (`data/timeline/TimelineStore.kt`) | nesne | `version:1` | §2 |
| `audio` | `AudioStore` (`data/audio/AudioStore.kt`) | nesne `{version,links,clips,master?}` | `version:1` | klip satırları **timeline klip kimliğine** bağlı; `links` **sourceId**'ye bağlı |
| `metadata` | `MetadataStore` (`data/metadata/MetadataStore.kt`) | nesne, `version` + **sourceId** anahtarları | `version:1` | alan başına `{v,s,b?}` (değer/durum/dayanak) |
| `inputProfiles` | `ClipInputProfileStore` | nesne sourceId → profil | `version:1` | yalnızca AUTO dışı yazılır |
| `presets` | `PresetStore` | dizi `{id,name,grade}` | yok | `SECTION_ORDER`'da **yok** → "bilinmeyen bölüm" gibi encounter sırasında |
| `gyros`, `gyroFolder` | `GyroStore`, `GyroFolderStore` | dizi / skaler URI | yok | `.gcsv` kopyası `files/gyros/` |
| `theme`, `customTheme`, `renderBackend`, `autoHidePlayerBar`, `previewQuality`, `importFolder`, `proxyMode` | küçük skaler store'lar | skaler | yok | cihaz dosyasında bunlar bölüm olarak görünür |
| `systemMonitor`, `previewStats`, `scrubFrames`, `exportsDeleteFromDisk`, `library_sort_key`, `library_sort_ascending`, `library_view_mode` | skaler store'lar | skaler | yok | koddan çıkarıldı; cihaz örneğinde yok (omit-when-default) |

`AppNav.kt:256-348` bu store'ları kurar (`Stores`); `MainActivity.kt:68,113` `ThemeStore`'u ayrıca kurar.

**Sabit bölüm sırası** `ProjectJson.SECTION_ORDER = grades, sources, exports, luts, timeline, audio, metadata, inputProfiles` (`data/ProjectJson.kt:38`); bilinmeyenler encounter sırasıyla sona eklenir. Gerçek cihaz dosyasındaki sıra: `version, grades, sources, exports, luts, timeline, metadata, gyroFolder, gyros, customTheme, renderBackend, autoHidePlayerBar, previewQuality, importFolder, proxyMode, theme` (test: `ProjectFixturesTest.device_file_section_inventory`).

### 1.2 Şema sürümü ve açılış kapısı

- `ProjectMigrations.versionOf(root)`: kökteki `version` (Double) → Int; eksik/geçersiz/<1 → **1** (`data/ProjectMigrations.kt:52`).
- `MIGRATIONS = [GradeV2Migration::fromV1]` → `CURRENT_VERSION = 1 + MIGRATIONS.size = 2` (`:34-37`). Tek gerçek adım: v1 düz grade kayıtlarını v2 iç içe şekle katlamak (grades, presets, export snapshot'ları; `data/grade2/GradeV2Migration.kt`). **Timeline/audio/metadata bölümlerinin ayrı bir göç adımı yok**; kendi `version:1` alanlarını taşırlar ve parse'ları ileri-toleranslıdır (bilinmeyen alan yok sayılır, eksik alan varsayılan alır).
- `ProjectFile.open(file)` (`data/ProjectFile.kt:95`) uygulamada **tek bir yerden**, `MainActivity.onCreate`'ten (`MainActivity.kt:66`), store'lardan önce çağrılır:
  - dosya yok/ayrıştırılamıyor → `Outcome.Open` (kapı yeni hata üretmez; bozuk dosyayı her store kendi varsayılanıyla karşılar, ham bayt yerinde kalır);
  - `from == current` → `Open`, dokunmaz;
  - `from < current` → **zaman damgalı yedek** `files/backups/project-v<from>-<yyyyMMdd-HHmmss>.json` (asla silinmez/ezilmez, çakışmada `-2` eki), zincir çalışır, sonuç atomik yazılır → `Migrated(from, backup)`;
  - `from > current` → `TooNew`: **hiçbir şey yazılmaz**, süreç genelinde salt-okunur (`ProjectFile.readOnly`, `:71`).
- Her yazma `ProjectFile.writeTextIfWritable` (`:164`) üzerinden geçer = `AtomicFiles.writeText` (tmp + `fsync` + `ATOMIC_MOVE`, `data/AtomicFiles.kt`); salt-okunurken **gözlemlenebilir no-op** (false döner; çağıranların hiçbiri sonucu kullanıcıya göstermiyor — doğrulanmadı ama yazma noktalarında dönüş değeri kullanılmıyor).
- Damga politikası: `ProjectJson.stampFor` — var olan dosyada dosyanın **kendi** sürümünü damgalar (store yazımı sürümü yükseltmez/düşürmez); yeni dosya `CURRENT_VERSION` alır (`data/ProjectJson.kt:155`). Sürümü yalnızca `ProjectFile.open` ilerletir.
- Sürüm **ad alanları ikidir**: kök `version` (2) ve bölümlerin kendi `version`'ı (timeline 1, audio 1, metadata 1) ve grade kaydındaki `v2` (2). Birbirinden bağımsız.

### 1.3 Yazma modeli: her store yalnız kendi bölümünü yeniden yazıyor

`ProjectJson.withSection(existingText, section, renderedSection, version)` (`data/ProjectJson.kt:114`):

1. dosyayı `JsonParser` ile ayrıştırır (hata → `root = null`, yani **diğer bölümler düşer**; yeni dosya gibi davranır);
2. her **diğer** bölümü `renderRaw` ile (yorumlamadan) yeniden render eder;
3. kendi bölümünü hazır metin olarak koyar, sabit sırada yazar.

`withoutSection` aynı mantık, bölümü çıkararak (varsayılana dönmüş store için). `GradeStore.writeRaw` (`GradeStore.kt:447`) ayrıca **kayıt düzeyinde ham taşıma** yapar: düğüm zinciri / OpenDRT içeren kardeş kayıtlar `GradeK` ile ifade edilemediği için ham geçer.

**Kilitleme:** her store kendi örneğinde `private val lock = Any()` taşır (ör. `TimelineStore.kt:63`, `AudioStore`). **Store'lar arası ortak kilit yok**; okuma-değiştirme-yazma tüm dosyayı kapsar. Farklı iş parçacıklarında iki farklı store aynı anda yazarsa son yazan kazanır (kayıp güncelleme). İş parçacığı düzeni doğrulanmadı (ör. `ExportQueue` arka plan iş parçacığı `exports` yazar, UI `timeline`/`grades` yazar); bu **koddan çıkarılmış risk**, test edilmedi (§8, R1.1).

### 1.4 BULGU — uygulama GEÇERSİZ JSON yazıyor (kontrol karakterleri kaçışlanmıyor)

**Belirti.** Cihaz dosyası (78 KB) Python `json.loads` ile `Invalid control character at char 43027` veriyor. Anonimleştirilmiş kopyada aynı davranış: `device_project_anonymised.json` içinde **20** ham kontrol karakteri (hepsi LF) var; konumları `exports[9].report.steps[2,5,6]` ve `exports[9].report.issues[0,1]` — shader derleme hata metinleri (`... ERROR: 0:52 ...\nERROR: ...`).

**Neden (okunan kod).**
- `ProjectJson.quote` (`data/ProjectJson.kt:205`) yalnızca `"` ve `\` kaçışlar; `\n`, `\r`, `\t` ve diğer `<0x20` karakterleri **ham** yazılır. RFC 8259 §7 bunları geçersiz sayar.
- `ExportReportWire` dizi öğelerini `ProjectJson.quote` ile yazar (`export/ExportReport.kt:198`); `ExportStore.renderExports` `detail`, `outputName` vb. için de aynı fonksiyon (`ExportStore.kt:152-178`). Aynı kusurlu kaçış `GradeStore.quote` (`GradeStore.kt:832`) ve `SourceRepository.jsonString` (`SourceRepository.kt:1004`) içinde **kopya** olarak da var (üç ayrı kopya).
- **Doğru kaçışlayan tek yazıcı** `SubtitleCueWire.quote` (`data/text/SubtitleCueWire.kt:108`: `\n \r \t \b \f \uXXXX`); yorumu "ProjectJson.quote kuralları: kaçışlar, kontrol karakterleri" der — bu `ProjectJson.quote` için **doğru değil**.
- **Okuyucu hoşgörülü:** `JsonParser.parseString` (`GradeStore.kt:1089-1131`) ham karakteri olduğu gibi alır (`else -> { sb.append(c); i++ }`, `:1131`); kopya `JsonParser2.parseString` (`SourceRepository.kt:1091-1132`) da aynı; yani uygulama kendi geçersiz dosyasını sorunsuz okur → hata uygulama içinde **görünmez**.

**İkinci, daha sinsi yarısı.** Başka bir store yazarken `withSection`, diğer bölümleri `renderRaw → quote` ile yeniden render eder. Dolayısıyla **geçerli** (kaçışlı) bir dosya bile ilk ilgisiz store yazımında ham kontrol karakterlerine döner. `SubtitleCueWire`'ın doğru yazdığı `\n` (altyazı metni) bile sonraki herhangi bir bölüm yazımında ham LF olur. Her ikisi test ile sabitlendi (bilinen-sorun testleri, `ProjectFixturesTest`: `known_issue_quote_writes_raw_control_characters`, `known_issue_any_store_write_turns_a_valid_file_into_an_invalid_one`, `caption_cue_text_is_escaped_at_write_but_de_escaped_by_a_later_merge`).

**Etki.** (a) uygulama içinde veri kaybı yok (okuyucu hoşgörülü); (b) standart bir JSON okuyucuya (kotlinx/Moshi/`org.json` katı mod, Python, `jq`, CI kontrolleri) verilen dosya **okunamaz**; (c) Faz 7.1 arşivi (`.ritimproj`) ve olası dış araçlar için engel; (d) metin alanları kullanıcı girdisi içeriyorsa (TEXT klip `text`, ad alanları) tetiklenme olasılığı yalnızca shader hata metinlerinden ibaret değil: `TimelineStore.renderClips` `c.text`'i `ProjectJson.quote` ile yazar (`TimelineStore.kt:173-175`) → çok satırlı başlık klibi geçersiz JSON üretir.

**Önerilen düzeltme (YAPILMADI).** Tek `quote` işlevi: `"` `\` yanında `\n \r \t \b \f` ve diğer `<0x20` için `\u00XX` kaçışı; `GradeStore.quote`/`SourceRepository.jsonString` kopyaları bu işleve yönlendirilir. Okuyucular zaten kaçışı çözdüğü için **geriye/ileriye uyumlu** (eski sürümler yeni çıktıyı okur: `\n`, `\uXXXX` desteklenir — `JsonParser.parseString`). Mevcut ham dosyalar okunmaya devam eder; ilk yazımda kendiliğinden düzelir. Faz 1.1'den **önce**, ayrı küçük bir WP olarak (WP 1.0) yapılması önerilir; `ProjectFixturesTest`'teki iki bilinen-sorun testi o zaman tersine çevrilir. `JsonParser` hoşgörüsü korunmalı (yazılmış dosyalar için).

---

## 2. Timeline modeli (`data/timeline/TimelineModel.kt`, `TimelineStore.kt`)

### 2.1 Alanlar

**`TimelineProject`** (`TimelineModel.kt:178`)

| Alan | Tür | Varsayılan | Tel adı / not |
| --- | --- | --- | --- |
| `output` | `TimelineOutput` | 1920×1080 SDR | `output` nesnesi |
| `tracks` | `List<TimelineTrack>` | **3 şerit** `t0,t1,t2` (VIDEO/AUDIO/TEXT) | **uyarı:** ctor varsayılanı ≠ `TimelineStore.defaultProject()` (2 şerit: `"v"`, `"a"`, `TimelineStore.kt:101`) |
| `clips` | `List<TimelineClip>` | boş | `clips` dizisi |
| `projectEnd` | `Double?` | null | açık proje bitişi (kare); null ise yazılmaz |
| `backgroundDuration` | `Double?` | null | arka plan süresi (kare); null ise yazılmaz |

**`TimelineTrack`** (`:54`): `id: String`, `kind: TrackKind {VIDEO, AUDIO, TEXT}`, `index: Int`. **Başka alan yok** (ad, mute, hidden, solo, locked yok — Faz 1.2/3.1 bunları ekleyecek). `kind` KİPİ adıyla yazılır (R8 kuralı: persisted-by-name enum, `app/build.gradle.kts` yorumu).

**`TimelineOutput`** (`:69`): `width`, `height` (Int, 1920×1080), `fps: Int` (30), `orientationDeg: Int` (0), `colorSpace` ("rec709" | "display-p3" | "rec2020"), `transfer` ("srgb" | "hlg" | "pq" | "sdr-video"), `hdr: Boolean`. **fps tamsayıdır**: yazıcı `.append(o.fps)`, okuyucu `(m["fps"] as? Double)?.toInt()` → `29.97` okunursa **29** olur (test: `characterise_fps_fraction_and_unknown_fields_are_dropped_silently`). Rasyonel fps (D7) yeni tel alanı gerektirir.

**`TimelineClip`** (`:144`)

| Alan | Tür | Not |
| --- | --- | --- |
| `id` | String | opak, kalıcı (§2.2) |
| `trackId` | String | şeride **kimlikle** bağ; şerit yoksa klip yine yüklenir |
| `sourceId` | String? | MediaSource id; TEXT klipte `null` |
| `sourceRange` | `FrameRange(start,end)` Double | proje kare gridinde, yarı açık `[start,end)` |
| `timelineRange` | `FrameRange` | aynı grid; **iki aralığın süresi eşit olmak zorunda** (`init require`) |
| `colorDefinition` | `{encoding?, colorSpace?, transfer?}` | `colorEncoding` / `colorSpace` / `colorTransfer`; null ise yazılmaz |
| `text` | String | TEXT klip içeriği; boşsa yazılmaz |
| `subtitleCues` | `List<StyledCue>?` | µs; null ise yazılmaz (§2.4) |
| `linkedAudioId` | String? | video klipte, ses klibinin id'si; null ise yazılmaz |

Klip için **yok** (plan §3'te gelecek): `kind` (VIDEO/STILL/AUDIO — bugün şeridin türünden çıkarılır), `linkId`, `gradeSnapshot`, `transform`, `filmSpec`, ses alanları (ses ayarları `audio` bölümünde klip kimliğiyle birleşir).

### 2.2 Kimlik kararlılığı

Kimlikler opak ve **kalıcı**: store kimlikleri harfiyen yazar/okur, hiç yeniden üretmez (`TimelineStore.kt:58`). Mint: `TimelineIds.newId(prefix="c")` = `"$prefix-${counter36}${nanoSeed36.take(4)}"` (`TimelineModel.kt:218`) — sayaç `System.nanoTime()` tohumlu `AtomicLong`; oturumlar arası benzersiz, **cihazlar arası garanti değil**. Edit'ler kimliği korur; `split` sol parçanın kimliğini korur (model KDoc). Varsayılan şerit kimlikleri sabit harflerdir (`"v"`, `"a"`).

### 2.3 Zaman birimi

Her zaman değeri **proje fps'indeki kare numarası** (`Double`), yarı açık `[start,end)`; `sourceRange` aynı proje gridinde ifade edilir (kaynak karesi `k` → proje karesi `k·sourceFps/projectFps`), böylece iki kenardan kırpma aynı sayılar üzerinde tek işlemdir (`TimelineModel.kt:19-33`). Düzenlemeler tam kareye iner; değerler Double olduğu için tel formatında tam sayılar `0`, `133` gibi (sondaki `.0` yok), kesirliler `Double.toString` ile yazılır (`TimelineStore.num`, `:211`); **NaN/∞ → `0`** (E1 dayanıklılığı).

Ses ve altyazı **farklı birimlerde**: altyazı cue'ları **µs**, project-relative (klip taşınınca kaymaz, `TimelineModel.kt:131-142`); ses örnek gridi `AudioPlan.sampleAt(frames, rate, fps)` ile kare gridinden türetilir (ms üzerinden yuvarlama, §7). `AudioClip.sampleRateHz` ses satırında kalıcı, `fadeInMs/fadeOutMs` ms.

### 2.4 Altyazı ve `linkedAudioId`

- `subtitleCues`: klip düzeyinde, `[{startUs,endUs,text,style?}]`; **satır-toleranslı** ayrıştırma (kötü cue düşer, klip/proje düşmez; negatif başlangıç, `end<=start`, boş metin, kesirli µs, aralık dışı stil → satır atılır; `SubtitleCueWire.parse`). `style` yalnızca varsayılan değilse yazılır. `rawText`/`rawSettings` **taşınmaz** (içe aktarma bilinçli kayıplı).
- `linkedAudioId`: video klip → ses klibi. Bağ **kimlikle**; taşıma/kırpma bağı bozmaz. Eşleme tek yönlü (ses klibi video kimliğini tutmaz; `AudioPlan.boundVideoOf` tersini tarar, `AudioPlan.kt:244`). **Sarkan bağlar mümkün ve gerçek dosyada var** (§6): 3 bağdan 1'inin hedefi yok. Ses klibi `trackId` olarak AUDIO şeridinde, aynı `sourceId` ve eşit kaynak/zaman aralığıyla (`AppNav.addToTimeline`, `AppNav.kt:2228-2260`).

### 2.5 Okuma / yazma davranışı

**Yazma** (`TimelineStore.renderTimeline`, `:123`): `{"version":1,"tracks":[...],"clips":[...],"output":{...}}` + opsiyonel `projectEnd`, `backgroundDuration`; klip alanları omit-when-null/blank. Her kayıtta bölüm tümden yeniden yazılır; bilinmeyen alanlar **kaybolur**.

**Kayıt zamanı:** timeline **yalnızca geri tuşunda** kaydedilir (`TimelineScreen.kt:385` `saveAndClose = { store.save(project); onBack() }`); jest başına yazma yok (belge: "çökme penceresi" bedeli). Paylaşımla eklenen klip `AppNav.addToTimeline` ile doğrudan `stores.timeline.save` yapar (`AppNav.kt:2260`). Ses ayarı `audio.save` anında yazar (`TimelineScreen.kt:443`).

**Okuma** (`parseTimeline`, `:222`) — bozuk girdide ne olur (gerçekten **test edildi**, `ProjectFixturesTest.characterise_*`):

| Durum | Sonuç |
| --- | --- |
| `timeline` bölümü yok | varsayılan boş proje (`defaultProject`: şeritler `v`,`a`; klip yok) |
| dosya ayrıştırılamıyor (`IllegalArgumentException`) | `load()` → varsayılan boş proje, ham metin diskte kalır |
| şeritte/klipte **eksik `id`/`trackId`** | satır düşer, kalan yüklenir |
| bilinmeyen **alan** | sessizce yok sayılır (yeniden kayıtta kaybolur) |
| **bilinmeyen `TrackKind` adı** (ör. gelecekteki "STILL") | `enumOrThrow` → `IllegalArgumentException` → **bütün timeline boş varsayılana düşer** (satır-toleranslı değil) |
| süre uyuşmazlığı (`sourceDuration ≠ timelineDuration`) | yalnızca o klip düşer (kesin Double eşitliği; ulp farkı da düşürür) |
| **ters aralık** (`end<start`, iki aralık eşit negatif süre) | süre denetimini geçer, `FrameRange.init` fırlatır → **bütün klipler** boşalır |
| `fps` kesirli (29.97) | 29'a kesilir |
| şeritler boş | `defaultProject().tracks` |
| şeride bağlı olmayan klip (`trackId` bilinmiyor) | yüklenir (şerit türü araması ıskalar) |

Yüklemede hata yakalama yalnızca `IllegalArgumentException`'dır (`:75`); başka tür istisna (ör. `ClassCastException` tel şekli tuhaflığında) yakalanmaz — doğrulanmadı, bilinen bir tetikleyicisi bulunamadı.

### 2.6 İkinci seri hâle getirme: export işindeki timeline snapshot'ı

Timeline export işi, kuyruğa alınırken timeline'ı **string olarak** gömer: `ExportJob.timeline = TimelineRef(name, projectJson)` ve `projectJson = {"timeline":<renderTimeline>}` (`export/TimelineRef.kt:37-42`); `exports` satırında bu bir **kaçışlanmış JSON-içinde-JSON** dizgesidir (`ExportStore.renderTimelineRef`, `:260`). `TimelineMp4Exporter.export` bunu `TimelineStore.parseTimeline(ref.projectJson)` ile geri okur (`TimelineMp4Exporter.kt:192,283`). Yani **timeline şeması değişirse eski kuyruk satırları** (retry!) eski şekille ayrıştırılır — Faz 1.2'nin her şema değişikliği geriye dönük okunabilir kalmalı. Cihaz dosyasında timeline export geçmişi **yok** (12 işin hiçbirinde `timeline` alanı yok).

---

## 3. Grade serileştirmesi

### 3.1 Anahtar ve model

- Bölüm `grades` = **`{ "<sourceId>": <kayıt> }`** (`GradeStore.kt:273`, sınıf `:296`). **Bir kaynak = bir grade**; **klip başına değil**: aynı kaynaktan iki timeline klibi aynı grade'i paylaşır; library'de bir kaynağın rengini değiştirmek (timeline'a hiç bakmadan) o kaynağı kullanan tüm timeline klipleri etkiler (canlı).
- Kayıt şeması **v2** (`ClipGradeV2`, `data/grade2/ClipGradeV2.kt`), telde `{"v2":2, develop, legacy, nodes, output, transform}`; render `GradeV2Fiber.render` (`:535`), ayrıştırma `ClipGradeV2.parse` (`:316`). Her alan **alan başına toleranslı** (bilinmeyen/eksik → varsayılan). Aynı render/parse **üç yerde** kullanılır: `grades` kayıtları, `presets` içindeki grade, `exports[].snapshot`.
- Düz v1 `GradeK` (`GradeStore.kt:104`, `SCHEMA_VERSION=1` `:236`) hâlâ düzenleyicinin kanalı; `toClipGradeV2()`/`toGradeK()`/`toGradeKLenient()` (`ClipGradeV2.kt:731-790`) iki model arasındaki adaptörler.

### 3.2 Alanlar

- **`develop`** (`DevelopV2`): `exposureEv`, `tempK` (5600), `tint`, `asShot`, `highlightReconstruction`, `keepVignetting`, `highlightRecovery` (yalnız true ise), `highlightKneeRef` (yalnız >0), `glitterSuppress` (yalnız true), `noiseReduction`, `chromaDenoise`, `temporalNr`, `temporalStrength`, `sharpness`, `detail`; opsiyonel `rawLevels` (D1, tüm-sentinel ise yazılmaz), `exposureKeys` (F-16: **kareler dizisi, tırnaklı string olarak** gömülü).
- **`legacy`** (`LegacyControlsV2`): `highlights`, `blackPoint`, `whitePoint`, `shadows`, `midtones`, `contrast`, `saturation`, `wheelShadowX/Y`, `wheelMidX/Y`, `wheelHighX/Y`, `splitShadowHue`, `splitHighlightHue`, `splitBalance`.
- **`nodes`** (`List<GradeNodeV2>`): `enabled`, `lift/gamma/gain/offset` (tekerlek x,y,master), `contrast`, `pivot` (DI orta gri), `sat`, `hue`, `temp`, `tint`, `curveY/R/G/B` (`[x,y]` çiftleri), `logShadow/Mid/Hi`, `logLow/High`, `mix`, **`lutId`** (düğüm LUT'u), `lutMix`, `name?`. `nodes:[]` = nötr.
- **`output`** (`OutputTransformV2`): `mode` = `"legacy"` | `"opendrt"` (bilinmeyen → legacy); `legacy` = `{tonemap:Int, lutId?, lutStrength, lutInterp?}`; `opendrt` = `{look, tonescale, cwp, cwpLimit, grey, display}`. **Kayıt tek mod taşır**; göç yalnızca legacy yazar.
- **`transform`**: `cropAspect/X/Y/W/H`, `straightenDeg`, `stab?` (`{engine,mode,strength,zoomLimit,trimMs,focalMm}`; kapalıyken **hiç yazılmaz**).

### 3.3 LUT başvurusu

`lutId` = `LutStore` kütüphane girdisinin kimliği (`luts` bölümü `{id,name,interp?}`; `.cube` içeriği `files/luts/`'ta). Grade yalnız kimliği tutar; çözüm `LutStore.pathFor(id)` ile yapılır (`AppNav.kt:584`). LUT silinirse grade'deki `lutId` **sarkar** (render o durumda LUT'suz; kullanıcıya bildirim akışı doğrulanmadı) — Faz 5.1'in "eksik LUT açılışta bildirilir" maddesi bunu kapatmalı. `LutStore.remove(id)` mevcuttur (`LutStore.kt:159`).

### 3.4 v1 → v2 göçü

`GradeV2Migration.fromV1(root)` (`data/grade2/GradeV2Migration.kt:36`): `grades`, `presets`, `exports[].snapshot` kayıtlarını katlar; "girdisiz klip" için nötr kayıt üretir (`materializeInputlessClips`). Kural K2/K3: göç edilen kayıt `toGradeK()` ile v1'i **bit-bit** üretir. Kapı yalnızca kök v1 dosyayı bu adıma sokar (§1.2); `GoldenV1MigrationParityTest` + `app/src/test/resources/data/golden_v1_project.json` bunu kilitler (bu fixture'ın **timeline'ı yoktur**; yeni `timeline_v1_legacy_root_v1.json` eksik karşılaşmayı kapatır).

### 3.5 Nerede okunuyor

| Okuyucu | Ne okur | Yer |
| --- | --- | --- |
| Library klip düzenleyici | v1 görünüm + v2 zincir (`get`, `getV2`, `putPreservingChain`) | `ui/editor/ClipEditorScreen.kt` (7.4k satır) |
| Library MP4/DNG/foto export | snapshot (v1 + `snapshotV2` → `chainWire`) | `export/Mp4Exporter.kt:174-350`, `ExportJob.kt:212` |
| **Timeline export** | `stores.grades.get(sourceId)` → **yalnız `GradeK`** | `AppNav.kt:584` → `TimelineMp4Exporter.kt:475` (§4) |
| **Timeline önizleme** | **hiç** (`NeutralGrade = GradeK()`) | `TimelineScreen.kt:1102,1193,1802` (§4) |
| Presets | `grade` alanı (aynı render/parse) | `data/PresetStore.kt` |

---

## 4. Timeline export'ta renk nasıl uygulanıyor (Faz 5 göçü için kritik)

**Kod yolu (tam):**
1. `AppNav.kt:584`: `gradeFor = { sourceId -> stores.grades.get(sourceId) }` — `GradeStore.get` önce `load()[sourceId]`'yi (v1 uyumlu kayıt), yoksa `getV2(sourceId)?.toGradeKLenient()`'ı, o da yoksa `GradeK()` döner (`GradeStore.kt:300`). Yani dönen değer her zaman düz **`GradeK`**.
2. `AppNav.kt:585`: `lutPathFor = { id -> stores.luts.pathFor(id) }`.
3. `TimelineMp4Exporter.exportOnce`, her **Clip girdisi** için (`TimelineMp4Exporter.kt:475-480`):
   `val grade = gradeFor(entry.sourceId)` → `lutPath = lutPathFor(grade.lutId)` (boş `lutId` → null).
4. Her **ayrık kaynak karesi** için (`:526-528`): `session.renderFrame(handle, f, grade, lutPath, stabArg)`. `chainWire` parametresi (`Mp4Session.renderFrame`, `Mp4Exporter.kt:168-176`) **hiç verilmez** (varsayılan `null`).
5. Sonuç RGB, `rotateScaleFrame` ile **aspect-fill merkez kırpma** (`:664`), altyazı yakma, I420 dönüşümü (BT.709/BT.2020 `converterFor`), yazıcı.

**Bu satırların yaptığı ve yapmadığı:**
- **Uygulananlar:** `GradeK`'nın tüm düz alanları (develop + legacy tone/tekerlek + `tonemap` + `lutId/lutStrength/lutInterp` + denoise + temporal NR + stabilizasyon [yalnız görüntü motoru için ön-analiz bekler, `:183-203`] + `rawLevels` + `highlightKneeRef`).
- **Uygulanmayanlar** (`GradeK`'ya sığmadığı için): **düğüm zinciri** (`nodes`), **OpenDRT çıkış modu** (`output.mode="opendrt"`), **pozlama anahtar kareleri** (`develop.exposureKeys`), düğüm LUT'ları. Library'de aynı kaynağı dışa aktarırken bunlar `snapshotV2`/`chainWire` ile uygulanır (`Mp4Exporter.kt:348-350,2831`); **timeline export aynı kaynağı farklı render eder**. Bu, `toGradeKLenient`'in belgesine uygun bilinçli bir kayıptır (`ClipGradeV2.kt:737-742`) — timeline çağıranı bunu yansıtmaz.
- `transform.crop*` / `straightenDeg`: `GradeK`'da olsalar da `TimelineMp4Exporter` içinde kırpma/düzeltme çağrısı **yok**; yerel yerleştirme yalnızca `rotateScaleFrame`'dir. Yerel render'ın bu alanları tüketip tüketmediği (native `renderFrame` içinde) **doğrulanmadı**.
- **Canlı dünya:** snapshot yalnızca timeline'ı dondurur; grade, LUT yolu, fps ve kare sayısı **çalışma anında** çözülür (`ExportJob.kt:97-120` KDoc'u): kuyruğa alındıktan sonra yapılan renk düzenlemesi çıktıyı değiştirir. Library export işinde grade snapshot'ı kuyruğa alınırken dondurulur; timeline'da değil.
- Çıkış dönüşümü **iki kez** uygulanmaz çünkü timeline yolunda zaten tek `renderFrame` çağrısı vardır; ancak `OutputTransformV2.mode` yok sayıldığı için kullanıcı OpenDRT seçmiş olsa bile çıktı legacy kuyruktur.
- HDR: `output.colorSpace/transfer/hdr` yalnızca plan etiketi/dönüştürücü matrisi olarak okunur (`:48-54` KDoc'u); 10-bit/HLG zinciri timeline yolunda kapalıdır (`ExportContext(tenBitPathAvailable=false)`, `:392`).

**Önizlemede neden `NeutralGrade`:** `TimelineScreen.kt:1802`: `private val NeutralGrade = GradeK()` ve KDoc (`:213-216`, `:1797-1801`): "önizleme nötr grade'i çizer; timeline renkleri export'ta uygular; timeline'da renk önizlemesi sonraki bir aşamayı bekler". Çağrı yerleri: oynatma/duraklatma karesi `s.render(f.sourceFrame, NeutralGrade, maxDim)` (`:1102`) ve scrub pompası `s.renderCached(t.sourceFrame, NeutralGrade, tier.maxDim, renderClass=...)` (`:1193`). **Teknik engel yok:** `EditorPreviewSession.render/renderCached` zaten `grade: GradeK`, `lutPath`, `gyroPath`, `chainWire` kabul eder (`engine/EditorPreviewSession.kt:87-120`); eksik olan çağrı yerlerinde kaynağın grade'ini + LUT yolunu + zinciri vermek ve **klip başına oturum/önbellek** (oturum tek kaynağa bağlı, `sessionSourceId`, `TimelineScreen.kt:1082-1083`) maliyetini ölçmek. Yani Faz 5.3 yeni bir motor API'si değil, **bağlama + performans** işidir; ayrıca önizleme (nötr) ≠ export (renkli) farkı bugün kullanıcıya görünür.

**Faz 5 için sonuç:** "eski kaynak-bazlı export grade'ini klip snapshot'ına göç" tanımı dallanıyor: eski bir timeline klibinin görünür sonucu = **`GradeK` izdüşümü** (düğüm/OpenDRT/anahtar kare yok). Snapshot **tam v2 kaydını** alırsa mevcut timeline'ların export çıktısı **değişir**. Bkz. §8, R5.1.

---

## 5. `project.json`'u kim açıyor / yazıyor

| Kim | Ne | Yer |
| --- | --- | --- |
| `MainActivity` | kapı: `ProjectFile.open`; `ThemeStore` (tema, özel tema) | `MainActivity.kt:66,68,113` |
| `AppNav` | `Stores` kümesi: `SourceRepository, GradeStore, ExportStore, LutStore, PresetStore, PreviewQualityStore, RenderBackendStore, GyroStore, GyroFolderStore, PreviewStatsToggle, MetadataStore, TimelineStore, AudioStore, LibraryPrefsStore, ImportFolderStore, SourceStore, ScrubFramesStore, ExportsDeletePrefsStore, ProxyModeStore, ClipInputProfileStore`; ayrıca `SystemMonitorStore`, `AutoHidePlayerBarStore` | `AppNav.kt:253-348` |
| `TimelineScreen` | `store.load()` (açılışta), `store.save()` (geri tuşunda), `audio.save()` (anında) | `TimelineScreen.kt:314,386,443` |
| `AppNav.addToTimeline` | paylaşımla eklenen klip: `timeline.load()` → `save()` | `AppNav.kt:2228-2260` |
| Export motoru | `ExportQueue`/`ExportStore` iş durumunu yazar (arka plan iş parçacığı olması muhtemel — doğrulanmadı) | `export/ExportQueue.kt`, `ExportStore.kt` |
| `TimelineMp4Exporter` | **okur**: snapshot (`TimelineStore.parseTimeline`), kaynak/metadata/grade/LUT'u store'lardan canlı | `TimelineMp4Exporter.kt:192,283`, `AppNav.kt:561-600` |
| `OtioExport` | model'i okur (dışa aktarma) | `data/timeline/OtioExport.kt` |

Yazma noktası olan store dosyaları: `GradeStore`, `SourceRepository`, `ExportStore`, `LutStore`, `PresetStore`, `GyroStore`, `GyroFolderStore`, `ImportFolderStore`, `SourceStore`, `TimelineStore`, `AudioStore`, `MetadataStore`, `ClipInputProfileStore`, `ThemeStore`, `LibraryPrefsStore`, `PreviewQualityStore`, `RenderBackendStore`, `ProxyModeStore`, `ScrubFramesStore`, `ExportsDeletePrefsStore`, `SystemMonitorStore`, `AutoHidePlayerBarStore`, `PreviewStatsStore` — **23 yazıcı**, hepsi `ProjectFile.writeTextIfWritable`'a gider. **Üç ayrı hoşgörülü JSON okuyucu kopyası** vardır: `JsonParser` (`GradeStore.kt:1013`), `JsonParser2` (`SourceRepository.kt:1021`) ve yazıcı tarafında üç `quote` kopyası (§1.4).

Gerçek dosyanın dışında kalıcı yan dosyalar: `files/backups/`, `files/luts/`, `files/gyros/`, `files/exports/<jobId>/`, önizleme/proxy önbellekleri (`proxy/ProxyManifest` ayrı bir manifest).

---

## 6. Gerçek cihaz dosyasından gözlemler (anonimleştirilmiş fixture, `ProjectFixturesTest`)

| Gözlem | Değer |
| --- | --- |
| kök `version` | 2 (kapı `Open`) |
| `sources` | 23 (2 `access:"GONE"`; `MCRAW` + `ENCODED` karışık) |
| `grades` | 21 kayıt; **hepsi** `output.mode:"legacy"`, `nodes:[]` — gerçek dosyada düğüm/OpenDRT yok |
| `exports` | 12 (1 DNG, 11 MP4; 0 timeline işi); 4'ünün `sourceId`'si kütüphanede yok |
| `luts` / `gyros` | 4 / 13 |
| `metadata` | 40 kayıt (+`version`); **18'inin kaynağı kütüphanede yok** (çöp toplanmıyor) |
| `timeline` | 2 şerit (`v`,`a`), **5 klip** (3 video + 2 ses), 3 kaynak, output 1920×1080@30 SDR; `audio`/`inputProfiles`/`presets` bölümü yok |
| `linkedAudioId` | 3 bağdan **1'i sarkan** (hedef klip yok) |
| ham kontrol karakteri | 20 (LF), yalnızca `exports[9].report` içinde (§1.4) |
| dosya boyutu | ~78 KB; bir store yazımı bunun tamamını yeniden yazar |

Bu gözlemler Faz 1 göçünün **kaçınılmaz giriş durumudur**: sarkan bağ, yetim metadata/export satırı, erişilemeyen kaynak ve LUT/grade/timeline'ın yalnız tek bir "proje"ye bağlı olması.

---

## 7. Ses mixer denetimi

**Kapsam:** `data/timeline/AudioMixer.kt` (243 satır), `AudioPlan.kt` (526), testleri `AudioMixerTest`/`AudioPlanTest`. Soru: bu **saf** mixer, plan D6'nın iki tüketicisi için (gerçek zamanlı önizleme sink'i + offline export) yeterli mi?

### 7.1 Bugünkü durum

- **Hiçbir üretim tüketicisi yok.** `AudioMixer` ve `AudioPlan.mixPlan` yalnızca testlerde çağrılır (`grep`: `main/` içinde başka başvuru yok). Timeline export'ta **ses hiç yok**: `TimelineExportPlan.audioSkipped` (`TimelineExport.kt:63-65,182`) + stage log "v1 exports the video track only" (`TimelineMp4Exporter.kt:319-362`). Önizlemede yalnızca **geçerli klibin özgün sesi** `EditorAudioPlayback` ile çalar (`engine/EditorAudio.kt`: `MediaExtractor` kaynağı + `AudioTrack` sink'i, tek klip, mixer'dan bağımsız).
- Yerel çekirdekte (C++) **bağlanmamış ama hazır** parçalar var: `StreamResampler` (kesin rasyonel konum, blok-sınırından bağımsız; `Resample.h`), BS.775 downmix, look-ahead limiter/compressor (`Dynamics.cpp` — APK'ya **bağlanmamış**, §LICENSE), loudness/true-peak (`Loudness.cpp`, APK'da), `AudioReshape` (tüm klip PCM'i için remix+resample, JNI `nativeAudioReshape`). Kotlin mixer ile **aynı kuralları paylaşmıyorlar** (aşağıda G3).

### 7.2 Sözleşme (kodun gerçekte yaptığı)

| Konu | Davranış | Yer |
| --- | --- | --- |
| Girdi biçimi | `PcmSource`: örnek türü **Int16** (`Short`), kanal 1..N, hız bağımsız; erişim **rastgele** `sample(frame, channel)`; kaynak tamamen bellekte (`InterleavedPcm(ShortArray)`) | `AudioMixer.kt:53-76` |
| Çıktı biçimi | **Int16, interleaved stereo**, `AudioMixPlan.mixRateHz` (varsayılan 48000); `MixBlock` + ölçüler: peak L/R, `clippedSamples`, `sumSquares` (RMS) | `:86-109` |
| Zaman | tüm yerleşim `AudioPlan.sampleAt` = kare → **ms (Double) → yuvarlama** (`AudioTrackOps.exportStartMs/msToSamples`); uçlar bağımsız yuvarlanır, 30 fps'te 44.1/48 kHz tam bölünür, diğer fps'te aralık ±1 örnek | `AudioPlan.kt:72-79`, `AudioTrackOps.kt:262,308` |
| Kaynak penceresi | `[sourceStartSample, sourceEndSample)` ve `[0, frameCount)` dışı **sessizlik** (sarma/tekrar yok); linear'de pencere sonunda son örnek tutulur | `:145-177` |
| Eşit hız | **birebir geçiş** (`sourceStart + offset`, enterpolasyon yok); testle kilitli | `:153-157` |
| Farklı hız | konum = `sourceStart + offset·srcRate/mixRate` (**kesirli, mutlak ofsetten**), `LINEAR` (varsayılan) veya `NEAREST` | `:158-179` |
| Resampler durumu | **durumsuz**: konum yalnızca mutlak ofsetin fonksiyonu → blok sınırı, blok boyutu ve arama (seek) faz atlaması üretmez; testle kilitli (`blocks_render_the_same_samples_as_one_big_render` + yeni testler) | — |
| Kanal eşleme | mono → iki kanala kopya; stereo → kendi kanalları; **>2 kanal → yalnız ilk ikisi** (downmix yok) | `:229-234`, KDoc `:48-52` |
| Klip zinciri | `gain(dB) → pan → fade`, mute kısa devre; **sabit-güç pan** (cos/sin) — merkezde her kanal ×0.7071 | `AudioPlan.kt:149-204` |
| Fade | doğrusal, saklanan niyet klip aralığına kısılır; giriş 0→1, çıkış bitiş kenarında 0 | `:169-185` |
| Toplama/master | çift duyarlıkta toplam × master gain (mute), sonra `saturate` = **sert kırpma** [-1,1]; kırpma sayacı doymadan önceki değerle | `AudioMixer.kt:187-208`, `AudioPlan.kt:214` |
| Niceleme | `round(x·32768)` + clamp; **dither yok** | `:241` |
| Blok boyutu | tüketicinin seçimi (`blocks(plan, n)`; export için 1024 öneriliyor) | `:217` |
| Eksik kaynak | sessizlik + `missingSources`; `mixPlan` kapıları: kaynak yok / hız bilinmiyor (`RATE_UNKNOWN`, asla 48000 varsayımı yok) / `LINK_NOT_ATTACHED` | `AudioPlan.kt:285-336` |

### 7.3 İki tüketici için yeterlilik

| Gereksinim | Offline export | Gerçek zamanlı önizleme |
| --- | --- | --- |
| Örnek-tam, blok-bağımsız matematik | **Yeterli** (test kilitli) | **Yeterli** (rastgele erişim = seek/scrub bedavaya) |
| Eşit hızda bit-exact geçiş | Yeterli — **ama** varsayılan pan'da değil (G2) | aynı |
| Bellek | **Yetersiz** (G1) | **Yetersiz** (G1) |
| Hız (CPU) | uygun (çevrimdışı) | **Belirsiz/riskli** (G5) |
| Çok şerit/klip toplama | Yeterli (N klip, çift duyarlık toplam) | aynı |
| Limiter/headroom | **Eksik** (G4) | **Eksik** (G4) |
| Saat/PTS | PTS örnek indeksinden (`k·1e6/rate`) türetilebilir; mixer örnek indekslidir | Mixer saat vermez; `AudioTrack.getTimestamp` bağlaması **yok** (G8) |

### 7.4 Açıklar listesi

- **G1 — Tüm kaynak PCM bellekte.** `PcmSource` rastgele erişimli ve tam tampon (`InterleavedPcm.pcm: ShortArray`; `(frame·channels + channel).toInt()` → **2³¹ Short** üstünde taşar, ≈6 saat stereo 48 kHz). Mevcut kaynak `NativeSource.jniReadAudio` = klibin **tamamı** `ShortArray`. Uzun müzik/mp4 sesi için akışlı `PcmSource` + sınırlı decoder havuzu + halka tamponu gerekir (WP 4.1). Mixer arayüzü (`sample(frame, ch)`) akışa uyarlanabilir ama **önceden-okuma penceresi** sözleşmesi tanımsız.
- **G2 — Varsayılan klip −3.01 dB ve "pan" stereo'da denge değil.** Sabit-güç pan, stereo kaynağa mono gibi uygulanır: pan 0'da her kanal ×0.7071 (test: `characterise_stereo_source_at_default_pan_…`). Yani **varsayılan ayarlı stereo videonun sesi export'ta özgününden 3 dB kısık** çıkar; `equal_rate_passthrough_is_bit_exact` testi bu yüzden `pan = -1` kullanır. Yerel `AudioReshape` ise mono→stereo'yu **birim kazançla** kopyalar (dual-mono +3 dB). Üç farklı konvansiyon; Faz 4'te **tek** kural (stereo için balans, mono için sabit-güç, ya da yalnızca mono→stereo'da düşüş) seçilmeli.
- **G3 — Yerel DSP ile Kotlin mixer ayrık.** Durumlu rasyonel resampler, BS.775 downmix, look-ahead limiter hazır (C++) ama Kotlin mixer'a bağlı değil. Plan D6 "tek mixer" diyor: ya bu C++ parçalar JNI ile mixer'ın içine alınır ya Kotlin mixer'a yeniden yazılır; iki ayrı mixer olmamalı.
- **G4 — Limiter/headroom yok, sert kırpma, dither yok.** Çok şeritli toplam kolayca kırpılır (test: `characterise_output_is_int16_with_no_dither_and_no_limiter`); kırpma yalnızca **sayılır**. Plan 4.2 "limiter + headroom" ister. Float32 ara çıkış yok (AAC kodlayıcı için Int16 yeterli).
- **G5 — Örnek başına pahalı matematik.** `clipGains` her örnek için `10^(dB/20)` (`pow`), `cos`, `sin` ve `fadeGain` içinde iki `msToSamples` (yuvarlama) hesaplar (`AudioMixer.kt:149`); sabitler klip başına bir kez hesaplanabilir (gain, pan sabit; fade yalnız kenarlarda değişir). 48 kHz × N klip × ~5 aşkın işlev gerçek zamanda telefonda ölçülmedi.
- **G6 — Alias karşıtı filtre yok.** Aşağı örnekleme (96→48 kHz) ara örnekleri atlar; mix Nyquist'inin üstündeki içerik **katlanır** (test: `characterise_downsampling_has_no_anti_alias_filter`: ±1000 dönüşümlü 96 kHz sinyal DC'ye düşer). 44.1→48 yukarı örnekleme için doğrusal enterpolasyon kabul edilebilir (plan §6.3 dinleme kararı sahibin); 96 kHz kaynak için yeterli değil.
- **G7 — >2 kanal atılıyor**, ITU downmix matrisi yok (test: `characterise_channels_beyond_two_…`). Telefon kaynakları pratikte mono/stereo; yine de kapı (`channels > 2` → kullanıcıya bildir) yok.
- **G8 — Saat/senkron sözleşmesi tanımsız.** Mixer sürekli bir "ses saati"ne bağlı değil; önizleme için `AudioTrack.getTimestamp` + video karesi seçimi (WP 4.4), export için PTS'in örnek indeksinden (`floor(k·1e6/rate)`) türemesi henüz kodda yok. `AudioPlan.sourceSampleAtMixOffset` (ızgara-doğru kaynak konumu) var ama **mixer onu kullanmıyor**: mixer `sourceStartSample + offset·ratio` kullanır. İki formül kare gridi bölünmediğinde (örn. 29.97/24 fps ya da 44.1 kHz) ≤1 örnek farklı olabilir; hangisinin kanonik olduğu belirlenmeli.
- **G9 — Şerit düzeyi durum yok.** `mixPlan` yalnızca `TrackKind.AUDIO` şeritlerinden klip toplar; şerit mute/solo/gain (plan 3.1/4.3) ve master dışında grup seviyesi yok. Solo/mute kuralı mixer'a değil plana girmeli (klip durumu + şerit bayrağı → etkin durum).
- **G10 — Ses süresi ≠ kare süresi.** Mix aralığı ve kaynak penceresi bağımsız yuvarlanır: `mixSampleCount` ile `sourceSampleCount` ±1 örnek farklı olabilir; eşit hızda son örnek sessiz kalabilir (kaynak penceresi önce biter). Tek örnek, duyulmaz; ama "örnek-tam" iddiası için not düşülmeli.
- **G11 — Fade'ler doğrusal;** klik/çatırtı kontrolü (ve crossfade) cihaz dinleme kararında (plan §6.3 madde 1); kılavuz yok.
- **G12 — Ölçüler blok başına.** `MixBlock` zirve/RMS/kırpma blok düzeyinde; loudness (BS.1770) yerel çekirdekte var, mixer çıktısına bağlı değil.

### 7.5 Eklenen host testleri (davranış değişmeden; `AudioMixerTest`, 8 yeni)

`equal_rate_passthrough_is_bit_exact_for_any_block_size`, `cross_rate_blocks_of_any_size_equal_one_render_and_a_seek_equals_the_slice`, `many_overlapping_clips_sum_exactly_below_full_scale`, `a_clip_may_start_inside_a_block_and_end_inside_another`, ve G2/G7/G6/G4'ü sabitleyen `characterise_*` testleri. `characterise_*` adlı testler **bilinen açıkları** sabitler; Faz 4 davranışı bilerek değiştirdiğinde ters çevrilmelidir.


---

## 8. Faz 1 / 2 / 5 için riskler ve sorular

### Faz 1 (çoklu proje, kalıcılık, göç)

- **R1.0 — Önce `quote`'u düzelt.** Geçersiz JSON (§1.4) per-proje dosyalara, arşive ve harici araçlara taşınmadan kapatılmalı. Küçük, tek işlevli değişiklik; mevcut ham dosyalar okunmaya devam eder. *Soru:* ayrı WP 1.0 olarak mı, 1.1 içinde mi?
- **R1.1 — Tek yazıcı gerçekten tek mi?** Bugün 23 store, her biri kendi kilidiyle, **tüm dosyayı** okuyup yazıyor; store'lar arası kayıp güncelleme koddan mümkün (§1.3). `ProjectRepository` "tek yazıcı + birleştirme" tasarımı doğru; ama **global** `project.json` (library/grade/metadata/export geçmişi) hâlâ 20+ bağımsız store ile paylaşılacak. *Soru:* global dosyaya da ortak yazma sırası (tek `ProjectJsonWriter` kilidi) eklensin mi? Eklenmezse proje dosyası güvenli, library dosyası eskisi gibi riskli kalır.
- **R1.2 — Sürüm ad alanı kararı.** Timeline şeması bugün **kök sürüm zincirinin dışında** (`timeline.version:1`, kök 2). Plan "tek seferde sürüm artışı" diyor. Seçenekler: (a) kök `MIGRATIONS`'a 2→3 adımı (timeline'ı dönüştürür; tüm dosya `backups/` ile korunur; ama kök sürüm *global* dosyayı da kilitler: eski sürüm TooNew görür), (b) yalnızca **yeni per-proje dosya** kendi şema sürümünü taşır, global dosya kök 2'de kalır. (b) eski sürümle çakışmayı azaltır (eski uygulama yeni proje dosyalarını görmez). *Soru: hangisi?* Öneri: (b) + global `timeline` bölümü göç sonrası "eski timeline (salt-okunur kopya)" olarak bırakılır.
- **R1.3 — Okuyucu satır-toleranslı değil; ileri sürüm dosyası timeline'ı sıfırlar.** Bilinmeyen `TrackKind` adı veya ters aralık **bütün timeline**'ı boş varsayılana düşürür (§2.5, test edildi) ve sonraki geri-tuşu kaydı dosyanın üstüne **boş** projeyi yazar. Faz 3'te yeni klip/şerit türleri (STILL, vb.) eklenince, **bunu bilmeyen sürüm** projeyi siler. *Önlem:* Faz 1.2'den önce okuyucuyu "bilinmeyeni sakla + satırı atla" yapmak; ya da eski sürümlerin yeni proje dosyalarını hiç açmaması (R1.2-b).
- **R1.4 — Bilinmeyen alanlar yeniden kayıtta kayboluyor** (`futureField`, `futureSection`; test). Per-proje dosyada ileri-uyumluluk için ham taşıma gerekir.
- **R1.5 — fps tamsayı.** `fps:29.97` bugün 29 okunur. Rasyonel (D7) için yeni tel alanı (`fpsNum/fpsDen` + eski `fps` Int uyumluluk) gerekir; `TimelineOps.retime` ve `AudioPlan.sampleAt(...,projectFps:Int)`, `exportStartMs` (Int fps) rasyonele dokunur (Faz 3.0).
- **R1.6 — Sarkan/yetim veri gerçek.** Göç ve doğrulama şunlara dayanıklı olmalı: sarkan `linkedAudioId` (1/3), yetim `metadata` (18/40), yetim export satırı (4/12), `GONE` kaynak (2/23), kullanıcı silmeden kütüphaneden çıkmış kaynak. Göç bunları **sessizce düzeltmemeli**; manifest üretiminde "Bulunamadı" durumu doğal çıkar (WP 1.4).
- **R1.7 — `audio` bölümü iki farklı anahtarla bağlı.** `clips[]` **timeline klip kimliğine** (proje-yerel), `links[]` **sourceId**'ye (kütüphane-yerel; bir kaynağın orijinal sesi ATTACHED/DETACHED/REMOVED/LINKED_EDITED). Per-proje dosyaya taşınırken: klip satırları projeye girer; `links` global mi kalır, proje başına mı? *Soru:* aynı kaynakta "ses kaldırıldı" kararı tüm projeleri mi etkilemeli? (Bugün evet; tek proje.) Öneri: proje başına (REMOVED kalıcılığı QA-13 projeye ait).
- **R1.8 — Export geçmişi ve timeline işi.** `exports` global; timeline işleri `TimelineRef.projectJson` gömer (§2.6). Faz 1.3'te "retry" eski şemadaki gömülü timeline'ı okuyabilmeli (geriye uyumlu parse). Per-proje taşımada `exports` satırlarının hangi projeye ait olduğu bilgisi yok (`sourceId:"timeline"`, ad = yerelleştirilmiş başlık) — proje kimliği alanı eklemek gerekir.
- **R1.9 — Kimlikler.** `TimelineIds` cihazlar arası benzersiz değil (nanoTime tohumu); `.ritimproj` içe aktarma (Faz 7.1) çakışma çözümü gerektirir. Proje-yerel kimlik uzayı bunu çözer; kaynak kimlikleri (`fingerprint[:16]`) içerik-türevli, çakışması beklenmez.
- **R1.10 — `TooNew` sessiz.** Salt-okunur kipte tüm yazımlar sessizce no-op; kullanıcıya bildirim yolu (`rejectedNewerVersion` yalnız GradeStore için) uygulama genelinde yok. Çoklu proje için "salt-okunur proje" mesajı gerekir.
- **R1.11 — Yedekler sınırsız.** `files/backups/` yalnız göçte yazılır ve asla silinmez (K4); Faz 1.2 göçü ek yedek ekler; boyut ve temizlik politikası yok (78 KB'lık dosya için önemsiz, ama kopya projelerle çarpılır).
- **R1.12 — Test altyapısı.** Yeni `ProjectFixturesTest` her fixture'ı `ProjectFile` kapısı + `TimelineStore` + ilgili store'lardan geçirir (§6 sayıları assert edilir); Faz 1.2 göç testleri bu fixture'ları girdi olarak kullanmalı. Eksik: gerçek dosyada yalnız **tek timeline** ve **düğümsüz** grade var; çok klipli/çok şeritli ve düğümlü örnekler el yapımı fixture'larda sınırlı.

### Faz 2 (sheet, yeni kaynak türleri, medya paneli)

- **R2.1 — `SourceKind` genişlemesi eski sürümde veri bozar.** `parseSources2` bilinmeyen `kind`'ı **sessizce `MCRAW`'a** çevirir (`SourceRepository.kt:972-973`, `runCatching…getOrDefault(MCRAW)`); eski bir sürüm yeni `AUDIO`/`IMAGE` kaynağını MCRAW sanır ve bir sonraki yazımda **MCRAW olarak geri yazar**. Faz 2.2'den önce okuyucu "bilinmeyen kind → satırı koru (ham taşı) ve 'desteklenmiyor' işaretle" yapmalı ya da yeni türler yalnız yeni dosya sürümünde yazılmalı (R1.2-b ile birlikte).
- **R2.2 — Kaynak kimliği içerik-türevli.** `id = fingerprint[:16]`, parmak izi ilk ~1 MB'ın karması (`FINGERPRINT_BYTES`); aynı baytlar iki ayrı dosya olsa tek kimliğe düşer (dedupe). Relink (2.6) "Farklı dosya" durumunu bu parmak izinin yeterliliği belirler. Ses/resim için (küçük dosyalar) 1 MB penceresi tüm dosyayı kapsar — sorun değil; çok uzun ses için ilk 1 MB'ın benzersizliği **doğrulanmadı**.
- **R2.3 — Üç hoşgörülü JSON okuyucusu/yazıcı** (§5): yeni alanlar için hangisinin güncelleneceği belirsiz; WP 1.0 (tek `quote`) bunu da tek bir `JsonText` yardımcısına toplamak için doğal fırsat.
- **R2.4 — URI sürekliliği.** Kaynak `uri`'si SAF belge/ağaç URI'si; taşınan klasörde `GONE`. Relink eşlemesi için bugünkü manifest (ad, boyut, süre) alanları kısmen mevcut (`displayName`, `originalName`, `durationUs`, `fingerprint`), `boyut` yalnız `metadata.fileSize` içinde (ve yetim kayıtlar nedeniyle her kaynakta yok).

### Faz 5 (renk)

- **R5.1 — Göç tanımı: "ne görünüyorsa o" mu, "şimdi doğru olan" mı?** Bugün timeline export'u `GradeK` izdüşümü render eder (§4): düğüm zinciri, OpenDRT çıkışı, pozlama anahtar kareleri **uygulanmaz**. Faz 5.1 klip snapshot'ını `ClipGradeV2` değeri olarak tanımlıyor. Eski bir timeline klibinin snapshot'ı: (a) **tam v2 kaydı** → klibin export çıktısı eskisinden **farklı** olabilir (düğüm/OpenDRT/anahtar kare varsa; cihaz dosyasında hiçbiri yok, ama başka kullanıcıların olabilir); (b) **`GradeK` izdüşümü** → çıktı aynı kalır, ama kullanıcı library'de gördüğünü timeline'da görmez. *Soru:* göçte (b) + "Library rengini yeniden al" ile (a)'ya geçiş mi? Öneri (b): geri dönüş karşılaştırması (plan §0 "fazlar arası") yalnız (b) ile bit-bit sağlanabilir.
- **R5.2 — Canlı vs. dondurulmuş.** Bugün hem önizleme (nötr) hem export (canlı, kuyruğa alındıktan sonra bile değişir) timeline'a özel renk durumu taşımıyor. Snapshot'a geçişte (D3) kuyruktaki eski timeline export işlerinin (retry) hangi grade ile çalışacağı tanımlanmalı.
- **R5.3 — Geometri çakışması.** `GradeK/TransformV2` kırpma + düzeltme (`cropAspect/X/Y/W/H`, `straightenDeg`) ve stabilizasyon **library-kaynak** düzeyinde; Faz 3.3 `ClipTransform` (fit/fill/custom, rotation, flip, crop) yeni bir klip-düzeyi geometri ekliyor. İkisinin birleşik anlamı (library kırpması timeline'da uygulanır mı? ClipTransform onun üstüne mi biner?) tanımsız; bugünkü timeline export'u library kırpmasını **uygulamıyor görünüyor** (§4; yerel `renderFrame`'in tüketimi doğrulanmadı). *Soru:* timeline klibi eklenirken library kırpması/düzeltmesi snapshot'a **kopyalanır mı**?
- **R5.4 — Önizleme maliyeti.** Önizleme oturumu tek kaynağa bağlı (`sessionSourceId`) ve kare-önbellekli; klip başına farklı grade + klip geçişlerinde oturum yeniden açma (`TimelineScreen.kt:1082-1150`) etkileşimli renk önizlemesini (Faz 5.3) yavaşlatabilir; ölçüm yok. `GpuPreviewSession` yolunun timeline önizlemesinde kullanılıp kullanılmadığı **doğrulanmadı** (editör GPU önizlemesi `nativeClipHandle` ister).
- **R5.5 — Bölüm biçimleri yeniden kullanılabilir.** `GradeV2Fiber.render/parse` + `ExportJob.snapshotV2` zaten "grade kaydını başka kayıtta taşıma" kalıbı; klip snapshot'ı için yeni biçim gerekmez, `v2` işaretçisi sürüm olarak kullanılabilir. `develop.exposureKeys` **tırnaklı string içinde JSON** olarak taşınır (çift kaçış); §1.4 düzeltmesi bu alanı da doğru kaçışlamalı.
- **R5.6 — LUT yaşam döngüsü.** `LutStore.remove` sonrası grade'lerdeki `lutId` sarkar; klip snapshot'ları LUT'u **kimlikle** tutar (içerik değil): projeyi başka cihaza taşıyan arşiv (7.1) için LUT hash+sürüm kaydı gerekir; snapshot sürümü + "eksik LUT açılışta bildirilir" (5.1) gerçek bir tel karşılığı ister.
- **R5.7 — HDR/10-bit.** Timeline export yolu 10-bit/HLG'yi kapatmış (§4); Faz 5.3'ün "tek çıkış dönüşümü" kuralı bu kısıtla birlikte tasarlanmalı.

### Açık sorular (sahibe/süpervizöre)

1. WP 1.0 (tek `quote` düzeltmesi) ayrı mı yapılsın? (öneri: evet)
2. Per-proje dosya kendi şema sürümünü mü taşısın, yoksa kök zincire mi eklensin? (öneri: kendi sürümü + eski sürümlerin onu açmaması)
3. `audio.links` proje başına mı, global mi?
4. Eski timeline klipleri için renk göçü: `GradeK` izdüşümü mü, tam v2 mi? (öneri: izdüşüm + "Library rengini yeniden al")
5. Library kırpma/düzeltme timeline klibine kopyalanır mı?

# Klip renk snapshot'ı (WP 5.1)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` §2 **D14** (eski klipler tam v2 snapshot'a göç eder; timeline export = library görünümü), D2 (çalışma renk uzayı değişmez), D4 (işlem sırası), D16 (tek doğru JSON yazıcı), D17 (okuma toleransı), Faz 5 WP 5.1.

Kod:

| Dosya | İçerik |
| --- | --- |
| `data/grade2/ClipGradeSnapshot.kt` | `ClipGradeSnapshot` modeli, `LibraryGrade`, `revisionOf`, `LibraryMatch` + `ClipGradeLibraryCompare` (saf "library'den farklı") |
| `data/timeline/ClipGradeSnapshots.kt` | `GradeLibrary` seam'i, `ClipGradeRead`, `ClipGradeSnapshotWire` (oku/yaz), `ClipRenderGrade`, `ClipGradeSnapshots` (ekleme kopyası, göç, rapor, yeniden al, export çözümü, store sarmalayıcı) |
| `data/timeline/TimelineEdit.kt` | `RefreshGradeFromLibrary`, `RestoreClipGrades` |
| `data/timeline/TimelineWire.kt` | yeni rapor kodları `GRADE_*` |
| `data/GradeStore.kt` | `libraryGrade(sourceId)` |
| `export/TimelineMp4Exporter.kt` | klip başına snapshot render girdileri (`clipRenderInputs`) |
| `ui/AppNav.kt` | kütüphane seam'i, store sarmalayıcı, export kuyruğu dondurma, paylaşımdan ekleme |
| `ui/timeline/MediaPanelModel.kt` | `MediaPanelPlanner.plan(gradeSnapshotFor = …)` |

## 1. Model

```kotlin
data class ClipGradeSnapshot(
    val grade: ClipGradeV2,            // tam v2: develop + legacy + düğüm zinciri + OutputTransformV2 + LUT id'leri + mix + transform + pozlama şeridi
    val schemaVersion: Int = 1,        // snapshot sarmalayıcısının sürümü (snapshot.v)
    val sourceGradeRevision: String?,  // kopyalandığı library grade'inin revizyonu; null = bilinmiyor (çıplak kayıt)
    val takenAtMs: Long?,              // kopya anı (duvar saati ms); null = bilinmiyor
    val legacyRenderer: Int?,          // null = tam v2 zinciri; 1 = 5.1 öncesi düz GradeK yolu
)
```

* **Revizyon** = `GradeV2Fiber.render(grade)`'in SHA-256'sının ilk 8 baytı (`"v2:" + 16 hex`). `GradeStore`'da düzenleme sayacı yok; v2 render bayt-kararlı olduğundan **içerik hash'i revizyondur**: aynı grade → aynı revizyon, her düzenleme → yeni revizyon.
* **`LibraryGrade(grade, legacyRenderer)`** = `GradeStore.libraryGrade(sourceId)`: kaynağın library grade'i, library export'un kullandığı değerin tam v2 hâli. v2 kaydı yoksa (v1 düz kayıt ya da hiç kayıt) `get(sourceId).toClipGradeV2()` — kayıtsız kaynak **nötr** grade'dir.

### "Library'den farklı" (saf; rozet 5.5)

`ClipGradeLibraryCompare.match(snapshot, currentLibrary)`:

| Sonuç | Koşul |
| --- | --- |
| `SAME` | snapshot içeriği = güncel library grade'i |
| `LIBRARY_CHANGED` | `sourceGradeRevision` ≠ güncel revizyon; klibin kopyası değişmemiş |
| `CLIP_EDITED` | library aynı; klibin kendi kopyası düzenlenmiş (5.5 düzenleyicisi) |
| `BOTH_CHANGED` | ikisi de değişmiş |
| `DIFFERENT_UNKNOWN_ORIGIN` | revizyon kaydı yok (çıplak kayıt) ve içerik farklı |

`differsFromLibrary` = `match != SAME`. Timeline tarafı kısayolu: `ClipGradeSnapshots.libraryMatch(clip, library)` / `differsFromLibrary(clip, library)`.

## 2. Tel biçimi (wire)

Klibin `grade` alanı **v2 grade kaydının kendisi** (`GradeV2Fiber.render`, `v2` işaretçisi önde) + **tek** ek üye `snapshot`:

```json
{ "v2": 2, "develop": {…}, "legacy": {…}, "nodes": […], "output": {…}, "transform": {…},
  "snapshot": { "v": 1, "rev": "v2:3f1c…", "takenAt": 1764662400000, "legacyRenderer": 1 } }
```

* Değer her v2 okuyucusu için geçerli bir grade kaydı olarak kalır; snapshot'ı bilmeyen bir build onu opak olarak gidiş-dönüş taşır.
* Yazım D16'nın tek doğru yazıcısıyla: kayıt `GradeV2Fiber` (`ProjectJson.quote` = `JsonWire.quote`), bölüm `JsonValues`. Timeline bölümü ağacı **olduğu gibi** saklar; sayıların kaynak metni (`1.50`) korunur.
* **D17:** yeniden yazımda (yalnız "yeniden al") önceki değerin bilinmeyen üst-seviye üyeleri ve `snapshot` içindeki bilinmeyen üyeler taşınır; bu build'in yazdığı üyeler her zaman yeni değerden gelir.
* Model alanı `TimelineClip.grade: JsonValue?` olarak **kalır** (WP 3.3'ün `transform` deseni: kayıpsız ağaç + tipli kodek). Tipli okuma `ClipGradeSnapshots.read(clip)` / `ClipGradeSnapshotWire.read(value)`; böylece okunamayan bir değer hiçbir okuma/kayıtta yeniden yazılmaz ve mevcut şema testlerinin bayt beklentileri değişmez.

### Okuma sonuçları (`ClipGradeRead`)

| Sonuç | Ne zaman | Davranış |
| --- | --- | --- |
| `Absent` | alan yok / `null` | video klipte: henüz snapshot yok (aşağıdaki kopya anları); still: nötr |
| `Typed(snapshot, unsupported)` | `v2 == 2`, gruplar nesne, `nodes` dizi, `snapshot` yok ya da nesne | render edilir; `unsupported` = korunan ama render edilmeyen parçalar (bilinmeyen üst üyeler, örn. `film`; okunamayan düğüm girdileri; bilinmeyen düğüm alanları) |
| `Unreadable(raw, reason, newer)` | nesne değil / `v2` yok / `v2 > 2` / `snapshot.v > 1` / bilinmeyen `legacyRenderer` / grup tipi bozuk | **opak korunur** (bayt-eşit), rapor `GRADE_UNREADABLE`; export kaynağın library grade'ini kullanır ve stage satırı yazar. `newer` = daha yeni şema → salt okunur (yeniden al dokunmaz) |

## 3. Hangi klipler snapshot taşır

`ClipGradeSnapshots.wantsSnapshot`: kaynağı olan, `kind == VIDEO`, **video izinde** duran klip.

* A/V çiftinin ses yarısı (kind VIDEO ama ses izinde), ses klipleri, metin klipleri: **grade yok**.
* **Still (IMAGE):** grade isteğe bağlı, **varsayılan nötr** — snapshot iliştirilmez, `Absent` = nötr. Still'ler bu WP'de renklenmez (still render yolu RAW develop'tan geçmiyor; yeni renk matematiği yazılmaz). Elle konmuş bir still grade'i korunur ve 5.3'te uygulanır.

## 4. Kopya anları

Snapshot = kaynağın **o anki library grade'inin** tam v2 kopyası.

| Yol | Kopya anı |
| --- | --- |
| Medya paneli (`MediaPanelPlanner.plan(gradeSnapshotFor = …)`) | seam bağlıysa **ekleme anında**. `TimelineScreen` seam'i 5.5'te bağlar (bu WP `TimelineScreen.kt`'e dokunmadı); o zamana dek aşağıdaki kayıt-anı dondurması geçerli |
| Paylaşımdan "timeline'a ekle" (`AppNav.addToTimeline`) | ekleme anında (`ClipGradeSnapshots.snapshotValue`); ses yarısına grade konmaz |
| Timeline ekranının store'u (`ClipGradeSnapshots.store`) | **kayıtta**: oturumda eklenmiş ve henüz grade'i olmayan video klipler `save` anında dondurulur (`attachMissing`) |
| Timeline export kuyruğa alma (`onExportTimeline`) | kuyruğa alma anında `attachMissing` → kaydedilir ve `TimelineRef`'e o proje yazılır: kuyruktaki iş, kaydedilenin aynısını render eder |
| Split / duplicate | `TimelineOps` `grade`'i olduğu gibi taşır: aynı içerik, **bağımsız kopya** (değer değişmez; bir parçayı yeniden almak diğerine dokunmaz) |
| Still / ses / metin ekleme | snapshot yok (bkz. §3) |

Kural: **grade'i olmayan video klip = "library görünümü, canlı"**; ilk kalıcı yazım (kayıt ya da kuyruk) onu dondurur. Grade'i olan klibe (okunur ya da okunamaz) hiçbir otomatik yol dokunmaz.

## 5. "Library rengini yeniden al"

`ClipGradeSnapshots.refreshEdit(project, clipIds, library, nowMs)` → `TimelineEdit.RefreshGradeFromLibrary(clipIds, library: Map<sourceId, LibraryGrade>, takenAtMs)`.

* Library grade'leri **çağıranda** çözülür ve edit'te saklanır → redo aynı değerleri ve damgayı uygular.
* Tüm seçim **tek undo adımı**; ters işlem `RestoreClipGrades` klibin önceki `grade` ağacını ve `extras`'ını aynen geri koyar.
* Klibin snapshot'ı zaten o library grade'i ise (aynı değer, revizyon, renderer) değişiklik yok → no-op, geçmişe yazılmaz.
* **Daha yeni şema** grade'i: dokunulmaz (D17 salt okunur).
* **Bozuk** grade: yenisiyle değiştirilir, eski değer `extras["quarantinedGrade"]`'de saklanır (veri kaybı yok; undo onu da geri alır).
* Snapshot taşımayan klipler (ses, still, metin) yok sayılır.

## 6. Göç (D14)

`ClipGradeSnapshots.migrate(decoded, library, nowMs)` — `TimelineWire` decode'undan sonra, ekran projeyi düzenlemeden önce; uygulamada `ClipGradeSnapshots.store(lease.timeline, …)` sarmalayıcısının `load`'u çağırır.

1. Grade'i **olmayan** her video klip → kaynağın **tam v2 library grade'i** snapshot olarak atanır (düğümler + çıkış dönüşümü + LUT + pozlama şeridi). Okuma hiçbir şey yazmaz; **proje kaydedilince kalıcı** olur.
2. Kaynağın library grade'i yok → **nötr** snapshot.
3. Library kaydının çıkış modu bu build'in tanımadığı bir dize → snapshot `legacyRenderer = 1` (§7).
4. **Tek seferlik ve idempotent:** yalnız boş grade doldurulur; ikinci geçiş aynı örneği döndürür, rapora göç satırı eklemez. Library sonradan değişse de yeniden açılış klibin kopyasını değiştirmez.
5. **Korumalı bölüm** (`readOnly`: gelecek şema / okunamayan bölüm) değiştirilmez, yalnız raporlanır.
6. Rapor (proje okuma raporu `TimelineDecoded.issues`; UI 1.6/5.5 gösterir):

| Kod | Anlamı |
| --- | --- |
| `GRADE_SNAPSHOT_MIGRATED` | tek özet satırı: kaç klip snapshot aldı, kaçı legacy renderer |
| `GRADE_UNREADABLE` | klibin grade'i okunamadı; dokunulmadı; export library grade'ini kullanır |
| `GRADE_LUT_MISSING` | grade'in adını verdiği LUT dosyası yok; render'da o LUT bypass |
| `GRADE_PART_UNSUPPORTED` | korunan ama bu build'in render etmediği parçalar (bilinmeyen düğüm girdisi/alanı, `film` vb.) |

Eski düz `GradeK` dünyasından tam v2'ye geçiş kayıpsızdır: `GradeStore` v1 kaydı `toClipGradeV2()` ile (adapter kanıtı: `toGradeKLenient` ile bit-bit aynı GradeK'ya döner).

## 7. Legacy renderer

`legacyRenderer = 1` (`LEGACY_RENDERER_FLAT_GRADEK`): klip **5.1 öncesi timeline yoluyla** render edilir — düz `GradeK` (`toGradeKLenient`), **düğüm zinciri teli yok**. Bu, eski timeline export'unun bugüne kadar ürettiği davranıştır; tanınmayan bir çıkış dönüşümüne asla tahmini bir görünüm verilmez. Bilinmeyen bir legacy renderer numarası (`≠ 1`) okunamaz sayılır (§2).

## 8. Eksik LUT / bilinmeyen parça

* **Çıkış LUT'u** (`output.legacy.lutId`) dosyası yok → `lutPathFor` null döner, LUT'suz render (mevcut davranış) + stage satırı `LUT '<id>' is missing — bypassed`.
* **Düğüm LUT'u** dosyası yok → **yalnız o düğümün LUT ayağı** bypass edilir (`withoutMissingNodeLuts`: `lutId = null`), düğümün diğer ayarları uygulanır, stage satırı yazılır. (Library export'ta aynı durumda `NodeChainWire` bütün zinciri reddeder — bu uç durumda timeline bilinçli olarak daha az kayıplıdır.)
* Zincir yine de kodlanamazsa (`NodeChainWire` reddi) → zincirsiz render + stage satırı; çökme yok.
* Bilinmeyen düğüm/alan/film parçaları korunur, render edilmez, açılışta raporlanır.

## 9. Export yolu

`TimelineMp4Exporter`, her klip için **bir kez** (`clipRenderInputs`):

1. `ClipGradeSnapshots.renderGrade(clip, library)` → snapshot (yoksa/okunamazsa library grade'i canlı, stage satırıyla).
2. Library export'un **aynı** parametreleri: `gradeK = grade.toGradeKLenient()` (= `GradeStore.get`), `lutPath = lutPathFor(gradeK.lutId)`, `chainWire = ExportStore.chainWireFor(grade)` (legacy renderer'da null), pozlama şeridi `ExposureKeyframeUi.gradeAtFrame(gradeK, lane, f, pts)` (library export'la aynı saf fonksiyon, aynı kaynak-pts ekseni).
3. Mevcut native çağrı: `Mp4Session.renderFrame(handle, f, frameGrade, lutPath, stabArg, chainWire)`. **Yeni renk matematiği yok**; native/C++ değişmedi.

Görüntü sabitleme (image engine) ön-aşaması da artık klibin kendi grade'ine bakar.

**Neden `RenderGraph` POST_CLIP değil:** klip grade'i RAW develop'un parçasıdır (pozlama, beyaz dengesi, DI uzayında düğümler, çıkış dönüşümü) ve native develop çağrısının **içinde** uygulanmalıdır. POST_CLIP yuvası, çıkış dönüşümünden sonraki 8-bit görüntü-referanslı RGB üzerinde çalışır; grade'i orada uygulamak D4 sırasını ve kaliteyi bozar. POST_CLIP, ekran-uzayı klip efektleri (6.x klip film/grain) için kalır.

### D4 ve tek çıkış dönüşümü

D4: decode + giriş → **klip grade** → klip film/uzamsal → transform + kompozit → **proje grade** (5.2) → **tek** çıkış dönüşümü.

**Geçiş kuralı (5.2 için bağlayıcı):** 5.1'de proje grade'i yok; klip snapshot'ındaki `OutputTransformV2` **son çıkış dönüşümü** olarak kullanılır (develop çağrısı onu uygular) — tam olarak library'de görünen. 5.2 proje grade'ini eklerken:

* klip render'ı çıkış dönüşümünü **atlar** (sahne/DI-lineer çıkış), proje grade'i kompozit sonrası çalışır, **tek** çıkış dönüşümü projenin olur;
* öneri: proje çıkışı tanımlanmamışsa varsayılan, mevcut görünümü korumak için **klip snapshot'larının çıkışıdır** (hepsi aynıysa o; farklıysa kararı 5.2 verir ve raporlar);
* çıkış dönüşümü hiçbir yolda **iki kez** uygulanmaz (golden: "çift çıkış dönüşümü yok").

Önizleme (`NeutralGrade`) bu WP'de **değişmedi** — 5.3.

## 10. D14 davranış değişikliği

Eski timeline export'u her klibi kaynağın **canlı, düz `GradeK`'sı** ile render ediyordu: düğüm zinciri, OpenDRT çıkışı ve pozlama anahtar kareleri uygulanmıyordu (`AppNav` `gradeFor = stores.grades.get`, `renderFrame(…, chainWire = null)`). Artık:

* her klip **kendi snapshot'ını** render eder → timeline export karesi = **library export karesi** (aynı kaynak / kare / grade);
* düğüm zinciri ve OpenDRT çıkışı olan, ya da pozlama şeridi olan kaynaklarda timeline export'u **eskisinden farklı görünür** — bu **bilinçli düzeltmedir** (D14, sahibin hedefi: "library'deki renk timeline'a yansısın");
* yalnız düz slider'lı (zincirsiz, OpenDRT'siz, şeritsiz) kaynaklarda render çağrısı **eskisiyle bayt-eşit** kalır;
* library grade'i sonradan değişirse timeline klibi **değişmez** (snapshot); "Library rengini yeniden al" ile güncellenir.

Kilitleyen testler: `TimelineExportGradeParityTest` (render çağrısı parametreleri = library export parametreleri, kare kare; library sonradan değişince snapshot korunur; snapshot'sız klip artık zincirli render eder; legacy renderer zincirsiz; eksik LUT bypass; nötr library'de çağrı 5.1 öncesiyle aynı; okunamayan grade → library).

### Değişen test beklentileri

**Yok.** Mevcut export testlerinin hiçbiri değişmedi: sahte oturumlar grade'i piksele çevirmiyor ve testlerdeki library nötr (`gradeFor = { GradeK() }`); nötr grade için render çağrısı 5.1 öncesiyle aynıdır (`a_neutral_library_keeps_the_pre_5_1_render_call`). D14'ün değiştirdiği davranış yeni testlerle kilitlendi. Masaüstü golden ile piksel eşitliği: native değişmediği ve iki yol aynı native çağrıyı aynı parametrelerle yaptığı için host'ta parametre eşitliği kanıttır; cihaz/golden karşılaştırması §12'de.

## 11. Sonraki WP'ler için notlar

* **5.2 (proje grade'i):** §9 geçiş kuralı. Klip render'ında çıkış dönüşümünü atlamak için `ClipRenderGrade`'e bir "çıkışsız" mod eklenir; `chainWireFor` OpenDRT ayağını o modda dışarıda bırakmalı. Bypass anahtarları (klip/proje) `ClipGradeSnapshots.renderGrade`'in üstünde.
* **5.3 (önizleme/export rengi):** önizleme aynı `ClipGradeSnapshots.renderGrade(clip, library)` sonucunu kullanmalı (export ile tek kaynak). Still grade'i burada uygulanır. Önbellek anahtarına `ClipGradeSnapshot.revisionOf(grade)` uygundur.
* **5.5 (UI):** `TimelineScreen` `MediaPanelPlanner.plan(gradeSnapshotFor = { ClipGradeSnapshots.snapshotValue(it, library, now) })` bağlar; "library'den farklı" rozeti `ClipGradeSnapshots.libraryMatch`; "Library rengini yeniden al" `refreshEdit` → `history.apply`; rapor kodları `GRADE_*`. `GradeScope.TimelineClip` düzenleyicisi snapshot'ı `RefreshGradeFromLibrary` gibi undo'lu bir edit ile yazar (`ClipGradeSnapshotWire.encode(new, previous = clip.grade)` — bilinmeyen üyeleri korur; `sourceGradeRevision` korunur ki rozet `CLIP_EDITED` diyebilsin).
* **5.6 (kopyala/yapıştır):** yapıştırma yeni bir `ClipGradeSnapshot` yazar (`sourceGradeRevision` = kaynak klibinki ya da null); split zaten aynı snapshot'ı iki parçaya verir.
* **5.7 (birleşik undo):** `RefreshGradeFromLibrary` ve gelecekteki snapshot düzenlemeleri zaten `TimelineHistory` adımlarıdır.

## 12. Cihazda doğrulanacaklar

1. Düğüm zinciri + OpenDRT + LUT'lu bir MCRAW kaynak: library export karesi ile timeline export karesi aynı (aynı kare indeksi; görsel/golden karşılaştırma).
2. Pozlama anahtar kareli kaynak: timeline export'ta EV rampası library export'taki gibi.
3. Eski (5.1 öncesi) proje açılışı: klipler snapshot alır, rapor satırı; kaydet → yeniden aç → library grade'i değiştir → timeline export değişmez.
4. Eksik LUT dosyası: açılışta rapor, export tamamlanır, o LUT olmadan.
5. Paylaşımdan timeline'a ekleme ve medya panelinden ekleme → kapat/aç → klip grade'i dolu.
6. Encoded (Mi-Log/APV) kaynaklı timeline export'u: aynı `renderFrame` çağrısı (CPU yolu) — zincirli grade'de süre/performans gözlemi.

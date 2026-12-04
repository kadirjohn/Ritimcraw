# Ritimcraw — Timeline Şeması v2 ve "İsimsiz proje" Göçü (WP 1.2)

**Plan:** [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) D7, D14, D17, §3, Faz 1 · **Envanter:** [TIMELINE_REFRESH_INVENTORY.md](TIMELINE_REFRESH_INVENTORY.md) §2.5, §6, R1.x · **Depo:** [PROJECT_REPOSITORY.md](PROJECT_REPOSITORY.md)
**Kod:** `data/timeline/TimelineModel.kt` (model), `TimelineWire.kt` (tek okuyucu/yazıcı), `TimelineStore.kt` (global dosya yolu), `data/project2/LegacyTimelineMigration.kt` (göç).
**Kural:** bu WP kullanıcı verisini **asla** kaybettirmez. Emin olunmayan her yerde: koru, raporla.

---

## 1. Şema sürümleri (üç ayrı sayı)

| Sayı | Nerede | Değer |
| --- | --- | --- |
| kök `version` | global `files/project.json` | **2** (değişmedi; `ProjectMigrations` zinciri, `ProjectFile` kapısı) |
| `timeline.version` | timeline bölümünün içi | **1 → 2** (bu WP; tek seferde) |
| `schemaVersion` | proje başına `projects/<id>/project.json` | **1 → 2** (`ProjectSchema.CURRENT = 2`; yeni projeler 2 damgalı) |

Global dosyanın kök sürümü **yükseltilmedi** (envanter R1.2 seçenek b): eski sürüm global dosyayı `TooNew` sayıp kilitlemez. Timeline bölümünün kendi `version`'ı ise kök zincirin dışındadır; eski bir sürüm v2 bölümünü bilinmeyen alanları yok sayarak okur (ve kaydederse o alanları kaybeder — bu, eski sürümü çalıştırmanın bilinen bedeli; yeni dosya yeni sürümle yazılır).

## 2. Alan listesi (tel biçimi)

```jsonc
{ "version": 2,
  "tracks": [ { "id", "kind": "VIDEO|AUDIO|TEXT", "index",
                "name"?, "muted"?, "hidden"?, "solo"?, "locked"?,        // v2; varsayılanda yazılmaz
                ...bilinmeyen } ],
  "clips":  [ { "id", "trackId", "sourceId"|null,
                "sourceStart", "sourceEnd", "timelineStart", "timelineEnd",
                "colorEncoding"?, "colorSpace"?, "colorTransfer"?, "text"?, "subtitleCues"?, "linkedAudioId"?,
                "kind"?, "linkId"?, "grade"?, "transform"?,               // v2; varsayılanda yazılmaz
                ...bilinmeyen } ],
  "output": { "width", "height", "fps", "orientationDeg", "colorSpace", "transfer", "hdr",
              "fpsNum", "fpsDen",                                          // v2; HER ZAMAN yazılır
              ...bilinmeyen },
  "projectEnd"?, "backgroundDuration"?, ...bilinmeyen }
```

| Alan | Model | Not |
| --- | --- | --- |
| `track.name` | `String?` | görünen ad; null = arayüzün ürettiği etiket |
| `track.muted/hidden/solo/locked` | `Boolean` (false) | yalnız true iken yazılır |
| `clip.kind` | `ClipKind {VIDEO, AUDIO, IMAGE, TEXT}` (VIDEO) | **yer tutucu** — `IMAGE` WP 3.2'den beri yorumlanır (still klip, `docs/STILL_CLIPS.md`), diğerleri yorumlanmaz; tel adı `ClipKind.wire` (Kotlin adına bağlı değil). Bilinmeyen değer → klip karantinaya (§3) |
| `clip.linkId` | `String?` | bağlı A/V çifti kimliği; **yer tutucu** |
| `clip.grade` | `JsonValue?` | WP 5.1: klibin renk snapshot'ı (v2 grade kaydı + `snapshot` üyesi); kayıpsız ağaç, tipli okuma `ClipGradeSnapshots.read` — bkz. `docs/CLIP_GRADE_SNAPSHOT.md` |
| `clip.transform` | `JsonValue?` | WP 3.3: `ClipTransformWire` ile okunur/yazılır (eksik → FILL = eski export görünümü; bilinmeyen anahtar korunur) — `docs/CLIP_TRANSFORM.md`. Alan opak saklanmaya devam eder |
| `output.fpsNum/fpsDen` | `Int/Int` (0/0 = tamsayı `fps`/1) | D7 rasyonel fps; aşağıda |
| `*.extras` | `Map<String, JsonValue>` | okunan ama anlaşılmayan alanlar; aynen geri yazılır |

`grade`/`transform` değerleri sayı kaynak metniyle saklanır (`1.50`, `12345678901234567890` bozulmaz). Klip bölünürken (`TimelineOps.split`) sağ parça `kind/grade/transform/extras`'ı taşır, `linkId`'yi **taşımaz** (yeni bir çift); `duplicate` da `linkId`'yi boşaltır.

### 2.1 Rasyonel fps (D7)

* `fps: Int` **nominal kare sayacı** olarak kalır (zaman kodu etiketi, cetvel adımı; NDF). **WP 3.0'dan beri** kare↔zaman dönüşümlerinin hepsi (export PTS, ses örneği, altyazı, oynatma, retime) `rate` ile yapılır — bkz. [RATIONAL_FPS.md](RATIONAL_FPS.md). Tamsayı fps'te iki değer aynıdır, çıktı bayt-eşittir.
* `TimelineOutput.rate` (`FrameRate(num, den)`): `fpsNum/fpsDen` yalnız **`fps` ile uyumluysa** (`round(num/den) == fps`) geçerlidir; değilse `fps/1` kullanılır. Böylece `output.copy(fps = 24)` gibi yalnız Int bilen bir düzenleme eski çifti sessizce geçersiz kılar, tutarsızlık oluşmaz. Tutarlı değişiklik için `withRate(FrameRate)`.
* Okuma: `fps: 29.97` (Double) → `fps=30`, `30000/1001` (**eskiden 29'a kesiliyordu**). `fps` Int + `fpsNum/fpsDen` → uyumluysa kabul. Uyumsuzsa **tamsayı `fps` kazanır**, ham çift `output.extras["invalid:fpsNum"/"invalid:fpsDen"]` altında korunur, rapor `FPS_RATIONAL_INCONSISTENT`. Yalnız çift varsa (fps yok) çift ikisini de belirler. Geçersiz (≤0, >100000, tür hatası) → 30 + ham değer `invalid:fps`.
* Eşleme (`FrameRate.fromDecimal`): 23.976→24000/1001, 29.97→30000/1001, 47.952, 59.94→60000/1001, 119.88; tam sayılar → n/1; diğer kesirler indirgenmiş binde (12.5→25/2).
* Yazma: `fpsNum/fpsDen` her zaman, `rate`'ten (tamsayı fps için `25/1`).

### 2.2 Arka plan ve resim süresi (WP 2.4)

```jsonc
"output": { …, "background": "#000000", "stillDurationUs": 3000000 }
```

| Alan | Tip | Varsayılan (yok / yanlış tür) | Not |
| --- | --- | --- | --- |
| `output.background` | `"#RRGGBB"` dizgesi | `#000000` (siyah) | kanvasın boş alanı (FIT/CUSTOM boşluğu, boşluk kareleri); WP 2.5'ten beri önizleme (`ProjectCanvasPreview`) ve export (`CanvasCompositor`, boşluk karesi) bu rengi çizer |
| `output.stillDurationUs` | tam sayı µs, 100 000…600 000 000 | 3 000 000 (3 sn, plan §8) | resim kliplerinin varsayılan süresi (W3.2 okur) |

* **Sürüm artışı yok, model/tel değişmedi:** iki alan `TimelineOutput.extras` (D17 kanalı) içinde taşınır; tipli okuma/yazma `data/timeline/TimelineOutputFields.kt`. 1.2'den beri her sürüm onları bilinmeyen alan olarak korur ve aynen geri yazar; eski bir sürümde açılan proje bu ayarları kaybetmez.
* Yanlış türdeki değer varsayılan okunur ve kullanıcı alanı ayarlayana kadar yerinde kalır (yukarıdaki "isteğe bağlı alan yanlış türde" kuralı). WP 2.4 ile oluşturulan projeler iki alanı her zaman yazar.
* Teslim profili (709 SDR / HLG / PQ) yeni alan istemez: mevcut `colorSpace` / `transfer` / `hdr` (`DeliveryProfile`, [CREATE_PROJECT.md](CREATE_PROJECT.md) §4).
* Testler: `TimelineOutputFieldsTest` (varsayılanlar, tel üzerinden gidiş-dönüş + ikinci yazımın bayt-özdeşliği, yanlış tür korunur, hex).

## 3. Okuma toleransı (D17)

Tek okuyucu: `TimelineWire.decodeSection` (kayıpsız `JsonValue` ağacı üzerinde). **Fırlatmaz**; hasar `TimelineDecoded.issues`'a yazılır. Hiçbir şey onarılmaz, hiçbir şey silinmez.

| Durum | Davranış |
| --- | --- |
| bilinmeyen alan (bölüm/iz/klip/çıktı) | `extras`'ta korunur, geri yazılır |
| bilinmeyen `TrackKind` | `UnknownTrack(id, kind, rawJson)`; aynen geri yazılır; `UNKNOWN_TRACK_KIND`. O iz üzerindeki **klipler** karantinaya (`ON_UNKNOWN_TRACK`) |
| bilinmeyen klip `kind` | klip karantinaya (`UNKNOWN_CLIP_KIND`) |
| ters aralık (`end<start`) | karantina `REVERSED_RANGE` (eskiden **bütün klipler** boşalıyordu) |
| süre uyuşmazlığı | karantina `DURATION_MISMATCH` (eskiden sessizce düşüyordu) |
| satır nesne değil / `id` yok / `trackId` yok / zorunlu alan yanlış tür / sonsuz sayı | `Quarantined(slot, code, reason, rawJson)`; `QUARANTINED_TRACK/CLIP` |
| isteğe bağlı alan yanlış türde (`muted:"yes"`) | alan yok sayılır (varsayılan), **ham değer `extras`'ta kalır**, `FIELD_IGNORED`; kullanıcı alanı ayarlarsa yeni değer kazanır |
| hasarlı altyazı satırı | atılmaz: `clip.extras["quarantinedCues"]`; `QUARANTINED_CUE` (geçerli cue'ların kendi bilinmeyen alanları `SubtitleCueWire`'ın biçimiyle sınırlı) |
| `output` nesne değil / alanı yanlış türde | varsayılan + ham değer `invalid:<alan>` (`extras`); `OUTPUT_INVALID` |
| sarkan `linkedAudioId` | **okuma temizlemez**, `DANGLING_LINKED_AUDIO` raporlar (hedef karantinadaki klipse sarkan sayılmaz). Temizlik yalnız göçte (§4) |
| `timeline.version` > 2 | `TimelineReadOnly.FUTURE_SCHEMA`: okunur/gösterilir, **kaydedilmez** |
| `tracks`/`clips` dizi değil, bölüm nesne değil | `UNREADABLE_SECTION`: varsayılan gösterilir, **kaydedilmez** (boşla ezme yok) |
| şeritler boş | varsayılan şeritler (`v`,`a`) — eskisi gibi |
| katı ayrıştırıcının reddettiği ama eski `JsonParser`'ın kabul ettiği metin (`01`) | eski ayrıştırıcıya düşer; "boş timeline" olmaz |

Yazma (`encodeSection`): yalnız anlaşılan kısım değişir; bilinen alanlar önce yazılır, `extras` aynı anahtarı **ezmez**. Sıra deterministik; ikinci okuma-yazma bayt-özdeş (`TimelineSchemaFuzzTest`: 400 tohumlu rastgele bozma + gerçek fixture'lar, satır sayısı korunur, karantinadaki her satır girdi satırıdır).

`TimelineStore`:
* `load()` aynı; `loadResult()` raporu ve `readOnly`'yi verir; `parseTimeline(text)` (dışa aktarma kuyruğu `TimelineRef`) aynı imza, eski v1 satırları okunur.
* `save(project): Boolean` — diskteki bölüm korumalıysa (`FUTURE_SCHEMA`/`UNREADABLE_SECTION`) **yazmaz, false döner**; süreç salt-okunursa false. (Arayüz bugün dönüş değerini göstermiyor — R1.10, 1.3/1.5.)
* Dosyanın tümü ayrıştırılamıyorsa bugünkü davranış aynı: varsayılan proje, ham metin diskte; sonraki kayıt dosyayı yeniden yazar (global dosya kuralı; proje deposu bunu yapmaz).

## 4. Göç — `LegacyTimelineMigration`

Eski tek global `files/project.json` `timeline` bölümü → proje **"İsimsiz proje"** (`id = migrated-legacy-timeline`). Saf kısım `plan(...)`, ince giriş `runIfNeeded(globalFile, repo)` (**AppNav'a bağlı değil**; 1.3 bağlar).

```
runIfNeeded
 ├─ ProjectFile.readOnly / dosya yok / ayrıştırılamıyor / kök sürüm > 2 / işaret var → Skipped | AlreadyDone (hiçbir şey yazılmaz)
 ├─ plan(root)
 │    ├─ timeline yok veya varsayılan proje ile aynı  → Empty
 │    ├─ gelecek şema / bozuk kapsayıcı                → Blocked (Skipped, işaretsiz)
 │    └─ aksi → Migrate(project = sarkan bağları temizlenmiş kopya, rapor)
 ├─ Empty   → yalnız işaret (status "empty"), proje YOK
 └─ Migrate → createWithId("migrated-legacy-timeline", "İsimsiz proje", {timeline: v2})
              ├─ AlreadyExists → mevcut projeyi DOĞRULA; birebir aynıysa "adopted-existing", değilse Failed (üzerine yazılmaz)
              ├─ VERIFY: geri oku; bölüm ağacı == yazılan; çözülmüş model == plan; klip/iz satır sayısı == eski çözüm
              │    uyuşmazlık → discardUnedited (yalnız rev 1) ile kopya geri alınır → Failed, işaret YOK, eski dosya dokunulmamış
              └─ MARKER: global dosyaya migration.timelineToProject
```

* **İdempotent:** kararlı kimlik + işaret. İkinci çalışma `AlreadyDone`; kullanıcı projeyi silse (soft/hard) **yeniden yaratılmaz**. İşaret yazılmadan çökme → sonraki çalışma aynı içeriği bulur ve yalnız işaretler.
* **Doğrulanır** (yukarıda). **Eski dosya korunur:** global `timeline` (ve diğer her bölüm) yerinde; tek değişiklik `migration` bölümü (bölümler mevcut mağaza birleştirmesiyle yeniden yazıldığı için sayılar `1.0→1` gibi değer-eşdeğer normalleşebilir — her mağaza yazımında olduğu gibi).
* **İşaret** (`migration.timelineToProject`): `status` (`migrated|empty|adopted-existing`), `projectId`, `migratedAt` (ms), `sourceFileVersion`, `sourceTimelineVersion`, sayılar (`tracks, clips, quarantinedRows, unknownTracks, danglingLinksCleared, clipsWithoutLibrarySource, orphanMetadata, orphanExports`), `issueCount` ve ilk 200 `issues`.
* **Sarkan `linkedAudioId`:** temizlenir, **eski değer `clip.extras["droppedLinkedAudioId"]`'a yazılır**, rapor `DANGLING_LINK_CLEARED`. Gerçek cihaz dosyasında 3 bağdan 1'i.
* **Yetim kayıtlar** yalnız raporlanır, hiçbirine dokunulmaz: kütüphanede kaynağı olmayan klip (`CLIP_SOURCE_NOT_IN_LIBRARY`), yetim `metadata` (`ORPHAN_METADATA`, gerçek dosyada 18), yetim export satırı (`ORPHAN_EXPORT`, 4; `sourceId:"timeline"` yetim sayılmaz).
* Hata sonuçları (`Failed`) işaret yazmaz → sonraki açılış yeniden dener; eski dosya bayt-özdeş kalır. Süreç genelinde salt-okunur (global `TooNew`) → `Skipped`.
* `audio` bölümü (klip ses ayarları) 1.2'de göçe dahil değildi; **WP 1.3'ten beri (R1.7) dahil**: boş değilse kayıpsız kopyalanır ve doğrulanır — [PROJECT_BINDING.md](PROJECT_BINDING.md) §4.

Depo eklemeleri: `createWithId(id, ...)` (var olan projeyi asla ezmez; yalnız boş artık klasörü yeniden kullanır; `AlreadyExists`), `discardUnedited(id)` (yalnız revizyon 1 ve silinmemiş), `ProjectSchema.CURRENT = 2`.

## 5. Sonraki WP'ler için notlar

**1.3 (TimelineStore bağlama)** — **YAPILDI**, ayrıntı [PROJECT_BINDING.md](PROJECT_BINDING.md); aşağıdaki notlar planlama zamanındandır.
* Açılışta `LegacyTimelineMigration.runIfNeeded(File(files, "project.json"), repo)` çağır; sonuç `Migrated/AdoptedExisting/AlreadyDone/EmptyMarked/Skipped/Failed`; `Failed.reason` kullanıcıya/log'a. Çalışma sırası: **önce** göç, **sonra** `openSession`. Göç, 1.3 bağlanana dek global timeline'ın ANLIK görüntüsüdür; eski yol çalışmaya devam ettiği için 1.3 çağırdığı anda güncel veri taşınır (ondan önce çağrılmamalı).
* Editör `TimelineWire.encodeSection(project)` ile `sections["timeline"]` yazar, `decodeSection(section)` ile okur (`decodeDocument/TimelineStore` değil: proje dosyasında bölüm doğrudan nesnedir). `TimelineDecoded.readOnly != null` iken **kaydetme**; arayüzde "salt okunur" göster. `issues`'ı (özellikle karantina) kullanıcıya bir kez bildir.
* `audio` bölümü: `clips[]` klip kimliğine bağlı, proje-yerel (göçe taşınmalı); `links[]` kaynak kimliğine bağlı (R1.7, sahip kararı bekliyor). Bu WP kopyalamadı; eski dosyada duruyor.
* `exports` satırlarında proje kimliği yok (R1.8); eski kuyruk satırlarındaki gömülü v1 timeline okunur (test: `the_exporter_snapshot_wrapper_still_reads_after_the_upgrade`).
* `TimelineStore.save` artık Boolean döner; UI ilk kez "yazılamadı" gösterebilir (R1.10).

**3.x (resim/ses klibi, transform, rasyonel zaman)**
* `ClipKind`, `linkId`, `transform` yer tutucuları yorumlanmaya başlarken **yeni tür eklemek eski sürümleri bozmaz**: bilinmeyen `kind` karantinaya girer, bilinmeyen `TrackKind` `UnknownTrack` olur — ama bu yalnız **bu WP'yi içeren** sürümlerde geçerli. Yeni tür eklemeden önce bu sürümün yayıncı olduğundan emin ol.
* WP 3.0: `TimelineOps.retime`/`AudioPlan.sampleAt`/`exportStartMs` `FrameRate` aşırı yüklemeleriyle rasyonel; Int sürümler `FrameRate(fps)`'e devreder. `rate.nominal == fps` değişmezi `withRate` ile korunur.
* `TimelineOps.split` yeni klip alanlarını (kind/grade/transform/extras) sağ parçaya kopyalar, `linkId`'yi atar: A/V çiftini `linkId` ile bağlarken split'in sağ çifte **yeni** `linkId` vermesi 3.x'in işi.
* Yeni `TimelineClip` alanı eklerken: `TimelineWire` `decodeClip`/`encodeClip` + `extras` çakışmasını (`putIfAbsent`) güncelle; `TimelineSchemaFuzzTest` gözden geçir.

**5.x (renk)**
* `clip.grade` opak `JsonValue`: 5.1 göçü `ClipGradeV2` snapshot'ını buraya yazar (`docs/CLIP_GRADE_SNAPSHOT.md`); `TimelineWire` değere dokunmaz, sayı kaynak metni korunur. Sürümü grade nesnesinin kendi `v2` işaretçisi + `snapshot.v` taşır (R5.5); bölüm sürümünü artırmak gerekmez.
* Göç `grade`'i boş bırakır; WP 5.1'in D14 göçü proje açılışında (`ClipGradeSnapshots.store` → `migrate`) boş grade'leri kaynağın tam library grade'iyle doldurur. `TimelineMp4Exporter` WP 5.1'den beri klibin snapshot'ını render eder.

## 6. Test haritası

* `TimelineSchemaV2Test` (25): v1→v2 okuma (8 fixture), kayıpsız round-trip, bilinmeyen alan/iz, ters aralık, hasarlı satırlar, yanlış tür, altyazı karantinası, gelecek sürüm/bozuk kapsayıcı koruması, rasyonel fps tablosu, strict JSON.
* `TimelineSchemaFuzzTest` (2): 400 tohum + fixture'lar: okuma fırlatmaz, satır sayısı korunur, sabit nokta, bilinmeyen bölüm alanları aynen.
* `LegacyTimelineMigrationTest` (23): gerçek cihaz dosyası göçü, idempotans (2 kez, paralel), silinen proje yeniden doğmaz, boş timeline, doğrulama başarısızlığı (geri alma, işaretsiz, eski dosya aynı), disk hatası, çökme sonrası sahiplenme, başka içerikli proje ezilmez, gelecek sürüm/salt-okunur atlama, yetim raporu, `createWithId`/`discardUnedited`.
* `ProjectFixturesTest`: dört "characterise" testi **düzeltilen davranışı** sabitler (aşağıdaki liste rapora da yazıldı). `ProguardKeepRulesTest`: yazıcı dosya listesi `TimelineStore.kt` → `TimelineWire.kt` (`TrackKind.name` yazımı oraya taşındı).

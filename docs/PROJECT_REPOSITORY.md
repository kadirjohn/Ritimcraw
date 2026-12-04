# ProjectRepository (WP 1.1)

Çoklu proje kalıcılığı çekirdeği. Yalnız veri katmanı: `app/src/main/java/com/ritim/ritimcraw/data/project2/`.
Üretim kodu bunu WP 1.2 (göç), WP 1.3 (AppNav proje bağı) ve WP 1.5 (Projects ekranı) ile kullanır.

## Dosya düzeni

```
files/projects/
  index.json                 TÜRETİLMİŞ önbellek (silinse/bozulsa dizin taramasıyla yeniden kurulur)
  <id>/project.json          doğruluk kaynağı
  <id>/project.json.bak      bir önceki İYİ nesil (her yazmada, yazmadan önce)
  <id>/project.json.corrupt  bozuk birincil dosya kurtarma amacıyla park edilir (yalnız bozuk dosya üzerine yazılırken)
  <id>/project.json.tmp      yarım kalmış yazma artığı; okunmaz, sonraki yazma ezer
```

`<id>` = `ProjectId`: `[a-z0-9][a-z0-9_-]{0,63}`, üretilen: `p` + 128 bit hex. Ad ASLA klasör adına girmez.

`project.json` biçimi (şema 1; **WP 1.2'den beri `ProjectSchema.CURRENT = 2`**: kapsayıcı aynı, `timeline` bölümü [timeline şeması v2](TIMELINE_SCHEMA_V2.md)):

```json
{ "schemaVersion": 1,
  "meta": { "id": "...", "name": "...", "createdAt": 0, "modifiedAt": 0, "revision": 1,
            "thumbnail": "...?", "deletedAt": 0?, "appVersion": "...?", "<bilinmeyen>": "..." },
  "sections": { "timeline": { ... }, "<bilinmeyen bölüm>": { ... } },
  "<bilinmeyen üst düzey alan>": ... }
```

Repo `sections` içeriğini YORUMLAMAZ (opak `JsonValue`). Sayılar kaynak metniyle saklanır (`3` → `3`, `12345678901234567890` kaybolmaz): bu yüzden eski `JsonParser` (Double) yerine kayıpsız `JsonValues` kullanılır. Yazım: yalnız `JsonWire.quoteTo`. Okuma: eski sürümlerin yazdığı ham kontrol karakterlerini, BOM'u tolere eder; kesik/artık-çöp/kötü sayı/kötü kaçış dosyayı reddeder.

## API (`ProjectRepository`, hepsi `suspend`, disk `io` dispatcher'ında)

| İşlem | Davranış |
| --- | --- |
| `list()` / `listDeleted()` | canlı / soft-delete edilmiş; `modifiedAt` azalan; **Corrupt satırları da** listelenir |
| `open(id)` | `OpenedProject(document, readOnly, recoveredFromBackup)`; `NotFound`, `Corrupt` |
| `create(name, initialSections, thumbnail?)` | revizyon 1; yinelenen ad serbest (kimlik = id) |
| `createWithId(id, name, initialSections, thumbnail?)` | **(WP 1.2)** çağıranın seçtiği kimlikle `create`; o kimlikte proje dosyası (canlı/silinmiş/bozuk) varsa `AlreadyExists`, hiçbir şey ezilmez; yalnız proje dosyasız artık klasör yeniden kullanılır |
| `discardUnedited(id)` | **(WP 1.2)** yalnız revizyon 1 ve silinmemiş projenin klasörünü siler (başarısız göçün kendi kopyasını geri alma); başka her durumda false |
| `save(id, sections, expectedRevision, removeSections, schemaVersion?)` | **birleştirir** (bölüm adına göre değiştir; verilmeyen/bilinmeyen bölümler KORUNUR); rev+1; uyuşmazlık → `RevisionConflict` |
| `rename(id, ad, expectedRevision?)` | rev+1 |
| `duplicate(id, ad, sectionOverrides)` | **Kopya olarak kaydet**: yeni id, rev 1, taze tarihler, medya kopyalanmaz (yalnız referans), kaynak değişmez; editörün kaydedilmemiş durumu `sectionOverrides` ile |
| `softDelete(id)` / `restore(id)` | `deletedAt` işareti, rev+1; zaten o durumdaysa no-op |
| `purgeDeleted(olderThan = ∞)` | yalnız soft-delete edilmiş ve `deletedAt <= olderThan` olanların klasörünü siler |
| `exists(id)` | proje dosyası var mı (soft-delete/corrupt dahil) |
| `rebuildIndex()` | dizin taramasıyla `index.json`'u yeniden kurar |
| `openSession(id, scope, ...)` | debounce'lu editör oturumu (aşağıda) |

### `ProjectSession` (Kaydet sözleşmesi)

* `schedule(sections, remove)` — birleştirme: son çağrıdan **500 ms** sonra TEK yazım, en son durum kazanır (`Delayer` enjekte edilebilir).
* `flush()` / `saveNow(sections)` — bekleyeni hemen yazar, diskte olunca döner; başarısızsa fırlatır (Kaydet düğmesi bunu kullanır).
* `close()` — flush + kapat. Revizyonu oturum kendisi izler (`meta`).
* Hatada (çakışma, disk) bekleyen değişiklikler **kuyrukta kalır**, `onError`/`lastError` bildirir, sonraki `flush()` aynı hatayı tekrar fırlatır; sessiz ezme ve sessiz kayıp yok.

## Hata modeli (`ProjectError`)

`NotFound` · `AlreadyExists(id)` (WP 1.2) · `RevisionConflict(expected, actual)` · `ReadOnlyFutureSchema(schemaVersion, supported)` · `Corrupt(reason, projectFile, backupFile)` · `InvalidName(BLANK | TOO_LONG | INVALID_CHARACTERS)` · `Storage(operation, cause)` (IO, izin, kök bir dosya, UTF-8'e sığmayan karakter, id tükenmesi).

## Güvenlik sözleşmeleri

* Her yazma `AtomicFiles` (tmp + fsync + atomik rename). Sıra: yeni metin doğrulanır (geri okunur, UTF-8'de değişmez) → önceki iyi birincil `.bak` olur → birincil atomik değişir. `.bak` yazımı çökerse birincile dokunulmaz.
* Proje başına tek yazıcı (coroutine `Mutex`); farklı projeler paralel. Dizin kilidi ayrı; kilit sırası proje → dizin, `list()` proje kilidi almaz (okumalar atomik dosyalardan).
* Birincil okunamaz/geçersiz → `.bak`; ikisi de kötü → `Corrupt`: listelenir, açılamaz, **hiçbir yazma yolu dosyaya dokunmaz**, silinmez. Bozuk birincil `.bak`'a terfi ettirilmez (son iyi nesli yok eder), `.corrupt`'a park edilir.
* `meta.id` ≠ klasör adı → bozuk sayılır (elle kopyalanmış klasör iki projeyi birleştirmez).
* `schemaVersion` > desteklenen → listelenir/açılır (`readOnly`), **her yazma** (save/rename/softDelete/duplicate) `ReadOnlyFutureSchema`. Bu sürümde meta biçimi değişmiş olabilir; ayrıştırma bu durumda yumuşaktır.
* `index.json` türetilmiştir: satır başına `project.json`/`.bak` boyut+mtime damgası; `list()` damga uyuşmazlığı, yeni/kaybolan klasör, bozuk/eksik/sürümü farklı indeksi sessizce düzeltir. Yazma sonrası indeks güncellenemezse yazma BAŞARILI sayılır, indeks geçersiz kılınır. İndeks yoksa yazmalar onu oluşturmaz (ilk `list()` kurar). Kök yoksa `list()` boş döner, klasör yaratmaz.

## 1.2 / 1.3 / 1.4 için notlar

* **1.2 (şema v2 + göç) — YAPILDI, ayrıntı [TIMELINE_SCHEMA_V2.md](TIMELINE_SCHEMA_V2.md); aşağıdaki not planlama zamanındandır:** `ProjectSchema.CURRENT = 1` tek yükseltme noktasıdır; bölümler dönüştürülünce `save(..., schemaVersion = 2)` damgayı yükseltir (düşürmek/desteklenenin üstü `IllegalArgumentException`). `supportedSchemaVersion` yapıcı parametresidir. D17 bölüm-içi toleransı (satır-toleranslı timeline okuma, bilinmeyen `TrackKind` korunur) 1.2'nin işidir; repo yalnız bölümü bayt-eşdeğer taşır. Eski tek `files/project.json` → "İsimsiz proje" göçü `create` + `save` ile yapılır; kararlı göç kimliği için `ProjectIdGenerator` enjekte edilebilir (ör. sabit id) — `create` çakışmada ikinci id dener, mevcut projeyi asla ezmez: **idempotans için göç önce `exists(id)` bakmalı** (şu an `create` kimliği dışarıdan veremez; gerekirse `createWithId` eklenir).
* **1.3 (TimelineStore bağlama) — YAPILDI, ayrıntı [PROJECT_BINDING.md](PROJECT_BINDING.md) (çakışma: diskteki sürüm korunur, editör durumu "çakışma kopyası" projesine yazılır; oturuma `takePending/restorePending` eklendi). Planlama notu:** editör `openSession` alır, `timeline` bölümünü `schedule`/`saveNow` ile yazar; `Delayer.Real` + `viewModelScope`. `RevisionConflict` UI'de "başka yerde değişti" akışı gerektirir (şimdilik yalnız hata + bekleyen düzenlemeler korunur; "yeniden yükle / benim sürümümle ez" seçimi 1.3 kararı — ezmek için `save(..., expectedRevision = actual)` çağrılır).
* **1.4 (medya manifesti):** `MediaManifest` ayrı bir bölüm olarak (`sections["manifest"]`) taşınabilir; repo değişiklik gerektirmez.
* **1.5 (Projects ekranı):** `list()` satırları `meta.thumbnail` (proje klasörüne göreli ipucu) ve durum (`Available.recoveredFromBackup/readOnly`, `Corrupt`) taşır; indeks satırında `meta.extras` YOKTUR (yalnız `open()` döndürür). Geri al snackbar'ı = `restore(id)`; "Son silinenler" = `listDeleted()`, kalıcı silme = `purgeDeleted(olderThan)` (uygulama açılışında çağrılabilir).
* Soft-delete edilmiş projeye `save` serbesttir (veri kaybı olmasın); `open` silinmişi de döndürür, karar UI'nindir.
* Ad: kırpılır, boş/>100 kod noktası/yalnız yarım vekil (lone surrogate) reddedilir; çok satırlı ad, emoji, tırnak serbesttir (JSON'a `JsonWire` ile kaçışlanır).

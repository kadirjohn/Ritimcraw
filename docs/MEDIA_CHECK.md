# Medya manifesti + durum denetleyici (WP 1.4)

Yalnız veri/mantık katmanı: `app/src/main/java/com/ritim/ritimcraw/data/project2/`. Henüz hiçbir üretim kodu çağırmaz; gösterim 1.5 (Projects ekranı) / 2.4 (medya paneli) / 2.5 (relink).

| Dosya | İçerik |
| --- | --- |
| `MediaFingerprint.kt` | `MediaFingerprint`, `MediaSampling` (örneklenmiş hash), `MediaFingerprinter` (probe'dan parmak izi al) |
| `MediaManifest.kt` | `MediaManifest`, `MediaEntry` (proje bölümü `manifest`) |
| `MediaProbe.kt` | Android erişimi için soyut arayüz |
| `MediaCheck.kt` | `MediaState`, `MediaStatus`, `MediaVerdict` (kurallar), `MediaCheck` (denetleyici) |
| `RelinkMatcher.kt` | Bulunamayan kaynak için aday eşleme (saf) |
| `AndroidMediaProbe.kt` | `File` / `ContentResolver` uygulaması (host testinde çağrılmaz, derlenir) |

## Parmak izi

`MediaFingerprint`: `displayName`, `sizeBytes`, `durationMs`, `modifiedAtMs`, `sampleHash` + `hashAlgorithm`, `uri`, `extras`. Bilinmeyen sayı `-1`, bilinmeyen metin `""`; yazılırken atlanır.

**Örneklenmiş hash** (`MediaSampling`, algoritma etiketi `sha256-3x64k-v1`): SHA-256( boyut (8 bayt big-endian) ‖ pencereler ).

* boyut ≤ 3 × 64 KiB → tüm dosya tek pencere (tam, örneklemesiz);
* daha büyük → baş `[0, S)`, orta `[boyut/2 − S/2, +S)`, son `[boyut − S, +S)`, `S = 64 KiB`; pencereler çakışmaz.

En çok **192 KiB** okunur; 8 TB'lık bir dosya da bunu aşmaz (testle kilitli). Pencere dışındaki baytlar kapsanmaz (hız/güç dengesi); boyut özetin içindedir, uzunluk değişimi her zaman yakalanır. Bayt-tam kanıt gerekirse çağıran tam SHA-256 yapar (relink'te "tekil onay" yolu), bu katman değil. Eksik ya da fazla bayt dönen okuma `IOException`'dır → geçici hata, "farklı dosya" değil. Düzen/tarif değişirse `ALGORITHM` etiketi yükselir; farklı etiketli hash'ler **karşılaştırılmaz**.

`uri` cihaza özeldir: taşınabilir arşiv için `toSection(includeLocation = false)` onu yazmaz.

## Manifest

Projeye `sections["manifest"]` bölümü olarak yazılır (repo değişikliği gerekmez; bölümler adla birleşir, bilinmeyenler korunur).

```json
{ "version": 1,
  "assets": { "<sourceId>": { "fingerprint": { "name": "...", "size": 0, "durationMs": 0, "modifiedAt": 0,
                                               "hash": "...", "hashAlgo": "sha256-3x64k-v1", "uri": "..." },
                              "unusedSince": 1700000000000 } },
  "<bilinmeyen>": ... }
```

Okuma satır-toleranslıdır (D17): bozuk satır `rejected`'a düşer, **aynen geri yazılır**; bilinmeyen alan her düzeyde korunur; yanlış tipli bilinen alan "bilinmiyor" sayılır ama silinmez. Sayılar `JsonValue.Num` ile kayıpsız; yazım yalnız `JsonValues.render` → `JsonWire` (D16), çıktı katı RFC 8259.

Güncellemeler saftır (yeni manifest döner; kaydetmeyi çağıran zamanlar):

| İşlem | Davranış |
| --- | --- |
| `reconcile(used, now)` | **Kaydederken çağır.** `used` eklenir/yenilenir (kullanımda); kalanlar `unusedSince` ile işaretlenir, **silinmez** (ilk işaret saklanır; geri dönen kaynak kanıtını korur) |
| `markUnused` / `pruneUnused(olderThan)` | tek silme yolu açık `pruneUnused`'tur; `reconcile` asla silmez |
| `adoptObserved(statuses)` | yalnız **READY** gözlemlerden eksik alanları doldurur (ilk hash, süre…); bilinen değeri ezmez; **Farklı dosya** hiç benimsenmez |
| `accepting(id, fp)` | kullanıcı kararı (relink / "yine de bu dosya"): taban çizgisi değişir, kaynak kimliği ve satır ekstraları kalır |
| `requestFor(id, uri?)` | `MediaCheckRequest` üretir (uri verilmezse parmak izindeki) |

## Durumlar (`MediaState`)

| Durum | Anlamı | Kullanıcı eylemi |
| --- | --- | --- |
| `CHECKING` | henüz cevap yok | — |
| `READY` | dosya var ve (kontrol edildiği kadarıyla) bilinen dosya | — (uyarı varsa küçük not) |
| `ACCESS_REQUIRED` | SAF izni düştü / `SecurityException` | dosya/klasörü yeniden seç (aynı kayıt bağlanır) |
| `NOT_FOUND` | erişilebilir depolamada dosya yok | relink (2.5) veya kaldır |
| `DIFFERENT_FILE` | orada başka bir dosya var (boyut/hash/süre uyuşmuyor) | relink veya "yine de bu dosya" (`accepting`) |
| `TEMPORARILY_UNAVAILABLE` | harici depolama/ağ/sağlayıcı şu an cevap vermiyor, zaman aşımı | bekle/yeniden dene; **silinmiş sayma** |

Durum asla diske yazılmaz; her açılışta yeniden türetilir.

### Hata → durum eşlemesi (`MediaProbe` sözleşmesi)

* `hasPersistedPermission == false` veya herhangi bir çağrıda `SecurityException` → `ACCESS_REQUIRED`
* `exists == false` → depolama erişilebilirse (`isStorageReachable`) `NOT_FOUND`, değilse `TEMPORARILY_UNAVAILABLE` (takılı olmayan SSD, çevrimdışı bulut)
* `FileNotFoundException` → aynı ayrım
* diğer `IOException`/çalışma zamanı hatası (eksik/fazla bayt okuma dahil) ve zaman aşımı → `TEMPORARILY_UNAVAILABLE`

## "Farklı dosya" kuralları (`MediaVerdict`)

Karşılaştırma yalnız **iki tarafta da bilinen** alanlarla yapılır.

| Gözlem | Sonuç |
| --- | --- |
| taban çizgisi yok | `READY` + `NO_BASELINE` (gözlem `observed` ile döner, `adoptObserved` ile benimsenir) |
| boyut farklı | `DIFFERENT_FILE` (`SIZE`); hızlı geçişte biter, **içerik hiç okunmaz** |
| boyut aynı, örnek hash farklı | `DIFFERENT_FILE` (`HASH`) — derin geçişte; READY → DIFFERENT_FILE'a dönebilir |
| yalnız **mtime** farklı (boyut+hash aynı) | `READY` + `MODIFIED_TIME_CHANGED` |
| yalnız **ad** farklı | `READY` + `NAME_CHANGED` |
| süre farklı (tolerans `max(100 ms, %1)`) | boyut/hash karşılaştırılabiliyorsa yalnız `DURATION_DRIFT` uyarısı; **hiçbiri karşılaştırılamıyorsa** `DIFFERENT_FILE` (`DURATION`) |
| hash algoritma etiketi farklı | hash yok sayılır |
| derin kontrol zaman aşımı / boyut bilinmiyor | `READY`, `deepVerified = false` + `DEEP_CHECK_SKIPPED` |

## Denetleyici (`MediaCheck`)

```kotlin
val check = MediaCheck(AndroidMediaProbe(app))         // maxParallel = 3, quick 5 s, deep 30 s
check.check(requests).collect { snapshot: Map<SourceId, MediaStatus> -> ... }
```

* İlk anlık görüntü tüm kaynaklar `CHECKING`; sonra her durum değişiminde yeni, değişmez bir harita. UI yalnız sonuncuyu istiyorsa `.conflate()`.
* **Hızlı geçiş** (izin, var mı, boyut, mtime, ad): her kaynak. **Derin geçiş** (örnek hash + süre): yalnız hızlıda READY kalanlar, **bütün hızlı cevaplar çıktıktan sonra**. Hızlıda boyut uyuşmazsa derin okuma yapılmaz.
* En çok `maxParallel` (3) kaynak aynı anda (`Semaphore`); kaynak başına zaman aşımı izni aldıktan sonra başlar (kuyrukta beklemek sayılmaz).
* Tüm probe çağrıları `io` dispatcher'ında `runInterruptible` ile: ana iş parçacığında IO yok; toplayıcı iptal edilince (proje kapandı) takılı çağrılar kesilir, yeni kaynak başlamaz. `AndroidMediaProbe` ana iş parçacığında çağrılırsa `IllegalStateException` fırlatır.
* Probe hatası asla fırlamaz; durum olur. `requests` içinde yinelenen `sourceId` → `IllegalArgumentException`.

## Relink (`RelinkMatcher`)

Saf. `rank(missing, candidates)` en iyiden başlayarak `RelinkMatch(candidate, score 0..1, confidence, nameSimilarity, needsHash)`.

* **Eleme:** boyut farklı (ikisi de biliniyorsa) veya karşılaştırılabilir hash farklı → eşleşme **değil** (aynı ad, farklı içerik asla eşleşmez).
* **CONFIRMED:** hash aynı → skor `0,90 + 0,10 × adBenzerliği` (farklı ad, aynı içerik yine tepede).
* **LIKELY / POSSIBLE:** boyut aynı, hash yok → `0,30 + 0,30 × ad + 0,10 (süre) + 0,05 (mtime)`; ≥ 0,50 LIKELY. Boyut bilinmiyorsa en çok POSSIBLE (`0,40 × ad + 0,10`). Alt eşik 0,25.
* Sıra: skor ↓, ad benzerliği ↓, uri ↑ (deterministik).
* Ad benzerliği: büyük/küçük harf ve noktalama yok sayılır, uzantı ayrı; uzantı farkı −%10; içerme (≥ 3 karakter) en az 0,8; aksi halde Levenshtein.
* `needsHash(missing, candidates)`: hash'lenmesi gereken adaylar (boyut uyumlu, hash yok) → klasörün tamamı değil yalnız bunlar okunur, sonra yeniden `rank`.
* `plan(missing, candidates)`: toplu relink. `unique` = en iyisi CONFIRMED, ikinciden ≥ 0,05 önde ve başka kaynak tarafından talep edilmeyen; `conflicts` = aynı adayı en iyi eşleşme sayan kaynaklar (uri → kaynak kimlikleri). Çakışmayı UI göstermeli, tahmin etmemeli.

## 1.5 / 2.4 / 2.5 için notlar

* **Kaydetme (1.3):** `session.schedule(mapOf(MediaManifest.SECTION to manifest.reconcile(usedFingerprints, now).toSection()))`. Yeni içe aktarılan kaynak için `MediaFingerprinter.capture(probe, uri)` (IO'da) ile parmak izi al.
* **Açılış (1.5 / 2.4):** `manifest.requestFor(id, uriFromSourceRepository)` ile istekleri kur, `MediaCheck.check(...)`'i proje kapsamında topla (kapanınca iptal). Proje listesinde yalnız "eksik medya var" göstergesi gerekiyorsa `deep = false` yeterli. Tamamlanınca `manifest.adoptObserved(finalSnapshot)` ile eksik alanları doldur; değişiklik varsa kaydet. Durum haritası ViewModel'de tutulur, **kaydedilmez**.
* **Kaynak modeli:** `MediaSource.access` (`OK/LOST/GONE`) bu denetleyici yerine geçecek; `LOST ≈ ACCESS_REQUIRED`, `GONE ≈ NOT_FOUND`, yeni durumlar `DIFFERENT_FILE` ve `TEMPORARILY_UNAVAILABLE`. Bağlama 1.5/2.4'ün işi, bu WP mevcut koda dokunmaz. `uri`'yi manifestten değil `SourceRepository`'den almak mümkündür (`requestFor`'un `uri` parametresi).
* **Gösterim:** `TEMPORARILY_UNAVAILABLE` "bulunamadı" gibi gösterilmemeli (yeniden dene eylemi); `READY` + uyarı yalnız küçük bir not; `deepVerified = false` ve `CHECKING` için kaydırmayı/oynatmayı engelleme. Export öncesi `NOT_FOUND / DIFFERENT_FILE / ACCESS_REQUIRED` olan **kullanılan** kaynaklar listelenmeli (`MediaEntry.inUse`).
* **Relink (2.5):** klasörü bir kez listele (`MediaFingerprinter.capture(probe, uri, withHash = false, withDuration = false)`), `needsHash` ile daralt, yalnız onları hash'le, `plan` ile öner; benzersizleri toplu uygula (`manifest.accepting(id, candidate)` + kaynak URI güncellemesi), çakışmaları ve `needsHash`/POSSIBLE olanları kullanıcı onayına bırak.
* **Bilinen sınırlar:** hash pencere dışını kapsamaz; `durationMs` yalnız derin geçişte, `MediaMetadataRetriever` ile (özel `.mcraw` için bilinmiyor → karşılaştırma dışı). Paylaşılan SAF sağlayıcılarında `lastModified` bazen yoktur (-1, atlanır). Gerçek sağlayıcı davranışı (özellikle `isStorageReachable`'ın üçüncü taraf/bulut kolu) cihazda doğrulanmadı.

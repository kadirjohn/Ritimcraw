# Proje arşivi `.ritimproj` (WP 7.1)

Plan: [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) Faz 7 WP 7.1 · D13 (film paketi arşive girmez) · D16 (tek JSON yazıcı) · D17 (bilinmeyen alan korunur).

| Dosya | İçerik |
|---|---|
| `data/project2/ArchiveFormat.kt` | **Saf:** biçim sabitleri, `ArchiveLimits`, `ArchiveManifest` (JsonValue kodeki), `ArchiveZip.write/read` (doğrulayan okuyucu), `ArchiveProblem` |
| `data/project2/ArchiveProjects.kt` | **Saf:** `ArchiveRefs` (bölümlerde `sourceId`/`lutId`/`packId` taraması), `ArchiveImportPlan` (kaynak/LUT/film eşleme), `ProjectArchive.export/import`, `LutIdentity` |
| `data/project2/ArchiveLibraries.kt` | `StoreArchiveLibrary`: `SourceRepository` + `LutStore` + `FilmPackStore` köprüsü |
| `ProjectRepository.createImported` | Yeni kimlik, revizyon 1; bölümler + bilinmeyen meta/kök alanları + poster dosyası |
| `SourceRepository.addMissingPlaceholder`, `LutStore.adoptCopy/fileFor` | İçe aktarmanın kütüphane yazımları |
| `ui/projects/*` | Satır menüsü "Arşiv olarak dışa aktar" (SAF `CreateDocument`), başlıkta "İçe aktar" (SAF `OpenDocument`), sonuç snackbar'ları; `AndroidProjectArchiveHost` (akışlar, poster) |

## Biçim (zip, deflate)

```
manifest.json        biçim kimliği + sürüm, uygulama sürümü, oluşturma anı, proje kimliği/adı/şema,
                     sources[], luts[], filmPacks[], poster?
project.json         proje dosyası olduğu gibi; YALNIZ medya manifestindeki cihaz-yerel uri'ler düşürülür
poster.png|jpg       (varsa) Projects satırının posteri
luts/<id>.cube       (varsa) ≤ 2 MB özel LUT'lar
```

```jsonc
{ "format": "ritimproj", "formatVersion": 1, "app": "Ritimcraw", "appVersion": "…", "createdAt": 0,
  "project": { "id", "name", "schemaVersion" },
  "sources":  [ { "id", "name", "kind"?, "fingerprint"? /* Kitaplık kimliği, 64 hex */, "media"? /* MediaFingerprint, uri'siz */ } ],
  "luts":     [ { "id", "name", "sha256"?, "size"?, "file"? /* "luts/<id>.cube" yalnız içerdeyse */ } ],
  "filmPacks":[ { "packId", "version", "sha256", "licenses": [ad…] } ],   // D13: paket asla içeride değil
  "poster"?: "poster.png", …bilinmeyen alanlar korunur }
```

* **Medya dosyası arşive girmez**, yalnız kimlik + parmak izi + görünen ad.
* **LUT kullanıcı verisidir:** ≤ 2 MB ise dosyanın kendisi `luts/` altında; büyükse yalnız ad + SHA-256 + boyut.
* **Film paketi:** `packId` + sürüm + `.rfp` SHA-256'sı + lisans adları (kurulu değilse sürüm/hash boş).

## İçe aktarma doğrulaması (hepsi diske bir şey yazılmadan)

| Kural | Sınır / davranış |
|---|---|
| zip-slip | `..`/`.` parçası, `/` ile başlayan, `\`, `:`, kontrol karakteri, > 255 karakter → **ret** |
| giriş sayısı | ≤ 512 |
| toplam açılmış boyut | ≤ 64 MB (gerçek açılan bayt sayılır, başlıktaki boyuta güvenilmez; bilinmeyen girişler de sayılır) |
| giriş başına | manifest ≤ 1 MB, project.json ≤ 32 MB, poster ≤ 4 MB, LUT ≤ 2 MB |
| yinelenen giriş adı | ret |
| biçim sürümü | `formatVersion > 1` → ret ("daha yeni Ritimcraw") |
| `project.json` | `ProjectDocumentCodec` ile (depo kuralları) okunabilmeli; şema > desteklenen → ret |

Bilinmeyen girişler okunur-sayılır-atılır. Ret mesajları: daha yeni / güvensiz yol / çok büyük / geçersiz.

## İçe aktarma sonucu

* **Her zaman yeni proje** (yeni kimlik, revizyon 1); ad alınmışsa `ProjectsRules.numbered` ile numaralanır. Mevcut projeye asla yazılmaz.
* **Kaynaklar:** Kitaplıkta aynı kimlik (içerikten türer) → bağlı; yoksa aynı Kitaplık parmak izi → kimlik eşlemesi `project.json` içinde yeniden yazılır (`sourceId` değerleri + manifest satır anahtarları). Hiçbiri yoksa Kitaplığa **GONE yer tutucu** kaydı eklenir (uri hiç var olmayan `file:///ritimcraw-archive-missing/<id>`): proje eksik medyayla açılır, hızlı denetim `NOT_FOUND` der, satırda **"Eksik medyayı bul"** (2.6) çıkar; relink parmak iziyle doğrular.
* **LUT'lar:** Kitaplıkta aynı kimlik (içerikten türer) → eşleşme, kopya yok. Değilse arşivdeki baytlar hem `LutStore` kimlik kuralını hem manifest SHA-256'sını sağlamalı; sonra `files/luts/<id>.cube` + kayıt. Sağlamayan/olmayan → rapor "LUT eksik" (render LUT'suz görünür, mevcut davranış).
* **Film paketi** kurulu değil ya da sürüm/hash farklı → rapor notu (paket kullanıcı seçimiyle ayrıca içe aktarılır).
* Poster yeni proje klasörüne yazılır, `meta.thumbnail` onu gösterir (liste hâlâ kaynak posterini kullanır; kaynak eksikken arşiv posterini gösterme **yapılmadı**).

## Testler (sahip kuralı: az)

`ProjectArchiveTest`: (1) dışa → içe gidiş-dönüş: yeni kimlik + numaralı ad, timeline ağacı aynen (bilinmeyen alanlar dahil), uri düşmüş, LUT bayt-eşit benimsendi, eksik kaynak yer tutucu oldu, film eksik raporu, ikinci içe aktarmada LUT kopyalanmadı; (2) zip-slip / mutlak yol / giriş sayısı / zip bombası / gelecek biçim / gelecek şema / zip olmayan dosya reddi.

## Cihazda bakılacaklar (görsel doğrulanmadı)

Satır menüsünde "Arşiv olarak dışa aktar" → SAF kaydet (önerilen ad `<ad>.ritimproj`), başlıkta "İçe aktar" düğmesinin yeni proje düğmesiyle yerleşimi (dar ekran, büyük yazı), sonuç/ret snackbar'ları; Drive/İndirilenler sağlayıcılarında `.ritimproj` seçimi (MIME filtresi `*/*`); yer tutucu kaynağın Kitaplık satırı (GONE + yeniden bağla) ve küçük resim üretiminin onu sessizce atlaması; içe aktarılan projede "Eksik medyayı bul" akışı.

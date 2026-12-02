# Film per-pixel aşaması + FilmSpec (WP 6.3, 6.5)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` §2 D2, **D4**, **D5**, **D13**; Faz 6 WP 6.3/6.5. Önceki adımlar: `docs/FILM_PACK_FORMAT.md` (6.2 tablo + paket), `docs/PROJECT_GRADE.md` (5.2 proje aşaması), `docs/CLIP_GRADE_SNAPSHOT.md` (5.1).

## 1. Model (`data/grade2/FilmSpec.kt`)

`FilmSpec(packId, pairCode, strength = 1, exposure = 0, grain = 0, halation = 0, diffusion = 0)`

* `strength` 0…1: baskı ile (pozlama öncesi) girdinin **DI'de** (çalışma uzayı) karışımı; 0 = kapalı. `exposure`: EV, film shaper'ından önce lineer kazanç (2^EV).
* `grain/halation/diffusion`: 6.4'ün yer tutucuları — serileştirilir, **render edilmez** (rapor notu).
* `active` = paket + çift adı var ve `strength > 0.0001`.
* Tel: `{"v":1,"pack":…,"pair":…,"strength":…,"exposure":…,"grain":…,"halation":…,"diffusion":…}` — tüm üyeler her zaman yazılır; bilinmeyen üyeler korunur (D17); bozuk/yeni şema değer **olduğu gibi** kalır, render edilmez, raporlanır.
* **Klip filmi** = `ClipGradeSnapshot.film`, klibin `grade` değerinde `snapshot`'ın yanındaki `film` üyesi. Library grade'inin parçası değildir (revizyona girmez); "Library rengini yeniden al" klibin filmini **korur**.
* **Proje filmi** = `ProjectGrade.film` (`projectGrade.film`). Tek başına aktif bir proje filmi proje aşamasını çalıştırır (`engaged`).
* D13: modelde yalnız paket id'si + çift kodu durur; veri kullanıcının içe aktardığı paketten (`FilmPackStore`) gelir.

## 2. Sıra (D4) ve D5

```
klip develop → klip düğümleri → KLİP FİLMİ → POST_CLIP → transform/kompozit
  → proje düğümleri → PROJE FİLMİ → TEK çıkış (film varsa: yalnız ekran kodlaması)
```

* Klip filmi çalışma karesinde (16-bit DWG/DI, `nativeFilmStageWorking`) klip düğümlerinden sonra uygulanır. Filmli klip, proje grade'i olmasa da çalışma yolundan geçer (çıkışı soyulur; tek çıkış kompozitten sonra).
* **D5 — klip kazanır:** klibin aktif (ve yüklenebilen) bir filmi varsa o klipte proje filmi **atlanır**; proje grade'inin düğümleri uygulanır. Render planında klip başına bayrak: `ProjectStagePlan.skipsProjectFilm(clipFilm)` / `FilmRules.projectFilmApplies`. Export her karede tek klip kompoze ettiği için bayrak kare-kesin.
* Klip filmi yüklenemezse (paket/çift yok) klip filmsiz render edilir ve proje filmi o klibe **uygulanır** (kural "çift film yok"dur; filmsiz kalmak değil).

## 3. Çekirdek (`core/…/FilmStage.h`, `ProjectStage.h`)

Piksel başına: DWG lineer → ×2^EV → DI shaper → **tetrahedral** 49³ arama (saklanan log2 değerler) → `exp2` → DWG lineer baskı → DI'de strength karışımı. `filmLutSample` = `FilmLut3D.sample`'ın C++ ikizi (aynı sabitler, eksen kenetleme, tetrahedron seçimi; `exp2` enterpolasyondan sonra). Görüntü uzayında: 709 → DWG → aşama → 709.

## 4. Çıkış kararı (tek çıkış kuralı)

Film baskısı **ekran-referanslıdır**: film çalışan karede çıkış yalnız **ekran kodlamasıdır** — `ProjectOutput::Mode::DisplayEncode`: Rec.709 primaries, [0,1] kırpma, ters BT.1886 EOTF (x^(1/2.4)). Tonemap yok, OETF yok, OpenDRT yok (ikinci tonemap olmaz).

* Çekirdek kuralı zorlar: `applyProjectStage`'e aktif film gelirse istenen çıkış ne olursa olsun `DisplayEncode`.
* D5 ile proje filmi atlanan (klip filmli) karede Kotlin `displayEncode = true` geçirir.
* Filmli klipte klibin legacy tonemap'i ve aşama-24 çıkış LUT'u render edilmez (stage satırı) — film görünümün kuyruğunun sahibidir.
* Proje çıkışı OpenDRT iken proje filmi aktifse rapor notu: OpenDRT uygulanmaz.
* Neden 1/2.4 (Rec.709 OETF değil): baskı lineer **ekran** ışığıdır; OETF sahne ışığı içindir ve BT.1886 ekranda sistem gamması ekleyip baskıyı koyulaştırırdı.
* Bilinen sınırlar: HDR (HLG/PQ) OpenDRT seçimi filmle SDR ekran kodlamasına düşer; strength < 1'de 1'in üstündeki sahne değerleri kırpılır. Proje filmi boşluk karelerine ve still'lere de uygulanır (still ekran-referanslı → ters OETF ile çalışma uzayına → film; yaklaşık). Klip legacy tonemap'i açık bir klipte proje filmi tonemap'li girdiyi alır.

## 5. Eksik paket / çift

`FilmLutSource` (uygulamada `FilmPackStore`) → `FilmRunTables`: çift başına bir kez yükle (`nativeFilmLutLoad`, `FilmLut3D.halfBuffer` doğrudan tampon), run sonunda serbest bırak. Paket yok, doğrulanamıyor, çift yok ya da tablo tetrahedral değil → film **etkisiz** + stage satırı + rapor notu; export **asla** başarısız olmaz. Native yükleme reddederse aynı.

## 6. GPU (önizleme)

`GlesShaderSources.FILM_STAGE`: GLSL ES 3.00 geçişi (`sampler3D`, `texelFetch` ile elle tetrahedral, `exp2` sonra, DI karışımı; giriş/çıkış lineer 709, `uToDwg/uFromDwg`). Validator türü `FILM_STAGE`; `FilmStageShaderTest` shader'ın float transkripsiyonunu `FilmLut3D.sample` ile karşılaştırır (göreli < 2e-4). **Önizleme bağlantısı yok:** WP 5.3'ün önizleme yolu paralelde yazılıyor ve native split'i kullanmıyor; film önizlemesi **6.6'da bağlanacak** (bu geçiş + 3D doku yüklemesi). Bu WP'de export + masaüstü yolu tamdır.

## 7. Testler

* `core/tests/test_film_stage.cpp`: paylaşılan vektörün `sample.*`'ları (= `FilmLut3D.sample`), düğmeler (strength 0 kimlik, exposure, DI karışımı), proje aşamasında filmin `DisplayEncode`'u zorlaması.
* Masaüstü kapısı `tools/film-ref/gate.sh`: yerel tablolar varsa C++ aşaması (`film_stage_eval`) 4 çifti yerel golden'lara karşı **`gpu` katmanında** ölçer; yoksa "atlandı". Ölçüm (2 Aralık 2026, zorunlu patch'ler): 4/4 PASS, ΔE2000 ort. 0,10–0,12.
* JVM: `FilmSpecWireTest` (tel + D5), `FilmStageShaderTest` (shader sözleşmesi + transkripsiyon), `FilmStageExportTest` (export: klip filmi çalışma karesinde, D5 atlama, ekran kodlaması, eksik paket).

## 8. Cihazda bakılacaklar

1. Paket içe aktarılmış, klip filmli timeline export'u: film görünür, soluk/çift tonemap yok; filmsiz klipler önceki gibi.
2. Proje filmi + bir klipte klip filmi: o klipte yalnız klip filmi (D5), diğerlerinde proje filmi.
3. Paket silinmiş proje: export tamamlanır, rapor notu "film skipped".
4. 4K export süresi (film = kare başına ek unpack/pack + 3D arama).

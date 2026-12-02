# Film aşaması + FilmSpec (WP 6.3, 6.4, 6.5)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` §2 D2, **D4**, **D5**, **D13**; Faz 6 WP 6.3/6.5. Önceki adımlar: `docs/FILM_PACK_FORMAT.md` (6.2 tablo + paket), `docs/PROJECT_GRADE.md` (5.2 proje aşaması), `docs/CLIP_GRADE_SNAPSHOT.md` (5.1).

## 1. Model (`data/grade2/FilmSpec.kt`)

`FilmSpec(packId, pairCode, strength = 1, exposure = 0, grain, halation, diffusion, seed = null)` — uzamsal alanlar WP 6.4'te tipli (§9).

* `strength` 0…1: baskı ile (pozlama öncesi) girdinin **DI'de** (çalışma uzayı) karışımı; 0 = kapalı. `exposure`: EV, film shaper'ından önce lineer kazanç (2^EV).
* `grain/halation/diffusion`: WP 6.4 uzamsal geçişleri (§9); tümü 0 = 6.3 çıktısı bayt-eşit.
* `active` = paket + çift adı var ve `strength > 0.0001`.
* Tel: `{"v":1,"pack":…,"pair":…,"strength":…,"exposure":…,"grain":{"amount","size","chroma"},"halation":{"amount","radius","threshold"},"diffusion":{"amount","radius"},"seed"?}` — `seed` dışında tüm üyeler her zaman yazılır (6.3'ün çıplak sayısı `amount` olarak okunur); bilinmeyen üyeler korunur (D17); bozuk/yeni şema değer **olduğu gibi** kalır, render edilmez, raporlanır.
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
* Bilinen sınırlar: HDR teslimde (WP 5.9) film baskısı 203 nit referans beyazına yerleştirilir (`docs/HDR_DELIVERY.md` §2) — HDR kap, SDR aralıklı baskı; strength < 1'de 1'in üstündeki sahne değerleri kırpılır. Proje filmi boşluk karelerine ve still'lere de uygulanır (still ekran-referanslı → ters OETF ile çalışma uzayına → film; yaklaşık). Klip legacy tonemap'i açık bir klipte proje filmi tonemap'li girdiyi alır.

## 5. Eksik paket / çift

`FilmLutSource` (uygulamada `FilmPackStore`) → `FilmRunTables`: çift başına bir kez yükle (`nativeFilmLutLoad`, `FilmLut3D.halfBuffer` doğrudan tampon), run sonunda serbest bırak. Paket yok, doğrulanamıyor, çift yok ya da tablo tetrahedral değil → film **etkisiz** + stage satırı + rapor notu; export **asla** başarısız olmaz. Native yükleme reddederse aynı.

## 6. GPU (önizleme)

`GlesShaderSources.FILM_STAGE`: GLSL ES 3.00 geçişi (`sampler3D`, `texelFetch` ile elle tetrahedral, `exp2` sonra, DI karışımı; giriş/çıkış lineer 709, `uToDwg/uFromDwg`). Validator türü `FILM_STAGE`; `FilmStageShaderTest` shader'ın float transkripsiyonunu `FilmLut3D.sample` ile karşılaştırır (göreli < 2e-4). **Önizleme (WP 6.6):** timeline önizlemesi filmi 5.3'ün CPU split yolundan, export'un aynı native fonksiyonlarıyla çalıştırır (`docs/FILM_PICKER.md` §4); bu GL geçişleri hâlâ önizlemeye bağlı değil (oynatma kare düşürürse bağlanacak).

## 7. Testler

* `core/tests/test_film_stage.cpp`: paylaşılan vektörün `sample.*`'ları (= `FilmLut3D.sample`), düğmeler (strength 0 kimlik, exposure, DI karışımı), proje aşamasında filmin `DisplayEncode`'u zorlaması.
* Masaüstü kapısı `tools/film-ref/gate.sh`: yerel tablolar varsa C++ aşaması (`film_stage_eval`) 4 çifti yerel golden'lara karşı **`gpu` katmanında** ölçer; yoksa "atlandı". Ölçüm (2 Aralık 2026, zorunlu patch'ler): 4/4 PASS, ΔE2000 ort. 0,10–0,12.
* JVM: `FilmSpecWireTest` (tel + D5), `FilmStageShaderTest` (shader sözleşmesi + transkripsiyon), `FilmStageExportTest` (export: klip filmi çalışma karesinde, D5 atlama, ekran kodlaması, eksik paket).

## 8. Cihazda bakılacaklar

1. Paket içe aktarılmış, klip filmli timeline export'u: film görünür, soluk/çift tonemap yok; filmsiz klipler önceki gibi.
2. Proje filmi + bir klipte klip filmi: o klipte yalnız klip filmi (D5), diğerlerinde proje filmi.
3. Paket silinmiş proje: export tamamlanır, rapor notu "film skipped".
4. 4K export süresi (film = kare başına ek unpack/pack + 3D arama; 6.4 uzamsal geçişlerle ek ~1,7–2,7×).
5. (6.4) Halation/diffusion/grain açık export: halation yalnız parlak kenarlarda kırmızı-turuncu; grain kareler arasında değişir, aynı kare iki export'ta aynı; 1080p ve 4K export'ta grain'in tane boyu kareye oranla aynı.

## 9. Uzamsal geçişler (WP 6.4)

**Parametreler** (`FilmGrain/FilmHalation/FilmDiffusion`, C++ `FilmSpatial`):

| Geçiş | Alanlar (varsayılan) | Kenet |
| --- | --- | --- |
| grain | `amount` 0, `size` 18 µm, `chroma` 0.3 | 0…1, 2…200 µm, 0…1 |
| halation | `amount` 0, `radius` 0.25 mm (σ), `threshold` 1.0 (sahne-lineer luma, pozlama sonrası) | 0…1, 0.01…5 mm, 0.01…64 |
| diffusion | `amount` 0, `radius` 0.6 mm (σ) | 0…1, 0.01…5 mm |

**Fiziksel ölçek:** tüm boyutlar film milimetresi; görüntü **genişliği** = Super 35 kare genişliği `kFilmFrameWidthMm` = 24,89 mm. σ_px = radius × W / 24,89; grain hücresi = 24 890 / size hücre/genişlik. Böylece önizleme, klip çalışma karesi ve 4K export aynı görünür.

**Sıra (`applyFilmStage`):**
```
709 → DWG lineer → [diffusion → halation] (negatif pozlaması, sahne-lineer, LUT'tan ÖNCE)
  → ×2^EV → film LUT → strength karışımı (DI) → 709 → [grain] (baskı, log2 = yoğunluk alanı)
```
* **Diffusion** (lens filtresi, filmden önce): `x += amount·(blur(x) − x)` — enerji korunur.
* **Halation** (filmde, tabandan yansıyan ışık): maske `max(Y·2^EV − threshold, 0)/2^EV` → bulanık → `+ amount·(1, 0.3, 0.05)·maske`. Eşik film pozlamasından sonra değerlendirilir.
* **Gauss piramidi:** kutu küçültme ½ (σ < 6 px) veya ¼, ayrılabilir normalize Gauss (kenara kenet), bilineer büyütme. Halation maskesi tam çözünürlükte hesaplanıp küçültülür.
* **Grain — karar: baskıda, karışımdan sonra.** Araştırma (§I) "negatif veya baskı yoğunluğu" der; baskı seçildi çünkü (1) GPU'da FILM_STAGE çıkışına ayrı bir geçiş olarak eklenir, LUT tablolarına dokunmaz; (2) `strength` grain'i soldurmaz (grain kendi `amount`'una sahip). Gürültü log2 alanında çarpımsal (`rgb·2^(n·amp)`), orta tonlara ağırlıklı (`0.2 + 3.2·e(1−e)`, e = luma^(1/2.4)).
* **Determinizm:** `n = valueNoise(hash(filmSeed, kare, kanal), (x+½)/W·hücre, (y+½)/W·hücre)` — lowbias32 uint hash (GLSL'de bit-eşit), smoothstep değer gürültüsü. Aynı seed + kare + kare-normalize koordinat → aynı değer (pause/seek/export). Hücre pikselden küçükse genlik `min(1, hücre_px)` ile ölçeklenir → küçük render, büyük render'ın küçültülmüşüyle istatistiksel eşdeğer (ölçüm: kontrast oranı 0,85).
* **filmSeed:** `FilmSpec.seed` (u32, kaydedilmişse); yoksa sahibin kimliğinin FNV-1a 32'si (klip filmi: klip id, proje filmi: `"project"`). Kare = **proje çıkış kare indeksi** (export'ta `done`).

**D5 / zincir:** klip filmi ve proje filmi aynı `applyFilmStage`'i kullanır; klip filmi varsa proje filmi atlanır (6.3). Klip filminde geçişler klip çalışma karesinde (yerleşim tamponu boyutu — WP 6.4 düzeltmesi: 6.3 kareyi 1 satır olarak geçiriyordu), proje filminde kompozit sonrası kanvasta.

**Bilinen sınırlar:** boşluk kareleri ve still'ler bir kez işlenir → grain o girişte donuk (still: girişin ilk karesi, boşluk: kare 0). Tekrarlanan kaynak karesi (yavaş çekim) klip filminin grain'ini tekrarlar. Klip yerleşimi kırpıyorsa fiziksel ölçek kırpılmamış klip karesine göredir.

**GPU:** `GlesShaderSources.FILM_GRAIN` (FILM_STAGE çıkışından sonra) ve `FILM_BLUR` (piramit seviyesinde bir eksen); validator türleri `FILM_GRAIN`/`FILM_BLUR`. Önizleme bağlantısı **6.6**.

**Testler:** `test_film_stage` — grain determinizmi + çözünürlükten bağımsız ölçek (paylaşılan vektör), halation enerji/sınır + sıfır düğme = 6.3 bit-eşit. `FilmSpatialShaderTest` — FILM_GRAIN transkripsiyonu C++ vektörüyle aynı; kontratlar.

**Performans** (masaüstü Apple M3, `film_stage_eval --bench 3840 2160`, sentetik 49³, 1 kare, en iyi 3, 3 Aralık 2026):

| Yapılandırma | ms/kare | 6.3'e ek |
| --- | --- | --- |
| 6.3 (uzamsal yok) | 138 | — |
| + grain (chroma 0.3) | 255 | +117 |
| + halation + diffusion | 275 | +138 |
| üçü birden | 369 | +231 |

Grain'in maliyeti piksel başına 4 gürültü (luma + 3 chroma) + `pow` + 3 `exp2`; `chroma` 0 iken 1 gürültü. Telefonda 4K export'ta ölçülecek (§8).

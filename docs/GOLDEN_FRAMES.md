# Golden frame çerçevesi (Faz 0 / WP 0.3)

Amaç: Ritimcraw'ın masaüstü C++ renk çekirdeğinin **bugünkü davranışını** küçük
sabit karelerle dondurmak. Faz 5/6'da klip/proje rengi, film ve çıkış dönüşümü
değişirken bir renk kayması olursa masaüstü kapısı (`tools/build-desktop.sh`)
kırmızıya döner ve **hangi pikselin, hangi kanalın, ne kadar** kaydığını söyler.

Bu çerçeve **yeni renk matematiği içermez**: yalnız mevcut çekirdek
fonksiyonlarını (`applyNodes`, `applyToneColorStagesCpu`, `tonemapFrame`,
`applyLut`, `applyOpenDrt`, `applyOpenDrtBaked`) sabit bir kareye uygular ve
sonucu saklı referansla karşılaştırır. Android/Kotlin tarafına dokunmaz.

## Dosyalar

| Dosya | Rol |
| --- | --- |
| `core/tests/golden/golden.hpp` | Tek başlık: kaynak kare üreticileri, `compareFloatImages`, golden depolama (`verifyGoldenIn` / `checkGolden`) |
| `core/tests/golden/test_golden_frames.cpp` | Çerçeve öz-testleri + golden vakaları (her vaka kendi `TEST_CASE`'i). Test binary'si: `test_golden_frames` |
| `core/tests/golden/data/*.golden` | Saklı referanslar (her biri 49 176 bayt) |
| `tools/build-desktop.sh`, `core/CMakeLists.txt` | Kapıya kayıt (`test_golden_frames`; kapı sayısı 52 → 53) |

## Kaynak kare

`golden::makeSourceFrame()` — 64×64, lineer Rec.709, sahne-referanslı float RGB.
**Dosyada saklanmaz**, kodla üretilir (kapalı form değerler, RNG yok, çift
duyarlıkta hesaplanıp bir kez float'a yuvarlanır → FMA'dan bağımsız aynı bayt).

```
satır  0.. 7   gri rampa, lineer 0..1 (yumuşak gradyan)
satır  8..15   gri rampa, stop aralıklı 2^-10 .. 2^+3 (0.001 .. 8.0)
satır 16..63   8 × 6 yama ızgarası (8 px yamalar):
   sıra 0  doygun R G B C M Y + turuncu + mor
   sıra 1  aynı tonlar %18 griye yarı çekilmiş (orta kroma)
   sıra 2  gri adımları 0.002 … 1.0
   sıra 3  koyu toe: 0 / 0.001 / 0.02 + koyu tonlu yamalar
   sıra 4  parlak highlight: 1, 2, 4, 8 gri + sıcak/soğuk/doygun parlaklar (> 1)
   sıra 5  ten (açık/koyu), gökyüzü, yaprak, pastel, 2 hafif gamut-dışı (negatif kanal), %18 gri
```

Ayrı üreticiler de var (`makeGrayRamp`, `makeStopRamp`, `makePatchGrid`,
`makeBlank`); Faz 5/6 yeni kare ihtiyacında bunları birleştirir. Üretici
kayarsa **önce** `source_frame` vakası kırmızı olur ve asıl nedeni söyler.

## Karşılaştırma

`compareFloatImages(got, want, Tolerance)` → `CompareResult`:
`maxAbs`, `meanAbs`, `rms`, aşan örnek sayısı, NaN/Inf uyuşmazlığı, boyut
uyuşmazlığı ve en kötü örneğin **konumu (x, y, kanal) + iki değeri**. Örnek çıktı:

```
OUT OF TOLERANCE: 12288 samples, maxAbs=0.0353 meanAbs=0.00287 rms=0.00564 (tol atol=0.0002 rtol=0.0002 meanAtol=2e-05)
  <N> sample(s) over the per-sample tolerance
  worst at x=56 y=48 ch=R: got 1.19058597, want 1.18469393
```

Kural: bir örnek `|got − want| ≤ atol + rtol·|want|` ise geçer **ve** tüm
örneklerin ortalama farkı `meanAtol` altında olmalı (ortalama, tüm kareye yayılan
küçük sistematik kaymayı yakalar). NaN iki tarafta da NaN ise eşit sayılır; tek
tarafta NaN/Inf her zaman hatadır.

## Golden biçimi (`.golden`)

Küçük, git-dostu ikili dosya, little-endian:

```
0..7    "RGOLD001"
u32 w, u32 h, u32 kanal(=3), u32 fnv1a-32(payload)
payload w*h*3 adet IEEE-754 float32, satır sıralı, RGB iç içe
```

Float32 **kuantizasyonsuz** saklanır: golden çekirdeğin çıktısı bit-bit aynıdır;
tolerans dosyada değil karşılaştırmadadır. 64×64 → 49 176 bayt (< 100 KB).
Sağlama toplamı yarım yazılmış/bozuk dosyayı yakalar. Aynı görüntüyü yeniden
yazmak aynı baytları üretir (idempotent), yani gereksiz git gürültüsü olmaz.

## Normal mod / yeniden üretme modu

* **Normal mod (varsayılan): yalnız karşılaştırır.** Golden dosyası **yoksa test
  okunur bir hata ile kırmızı olur** ("golden 'x' is MISSING: <yol> … RITIM_GOLDEN_UPDATE=x");
  asla sessizce geçmez. Bozuk/kesik dosya da kırmızıdır.
* **Yeniden üretme:** ortam değişkeni `RITIM_GOLDEN_UPDATE`:
  * `RITIM_GOLDEN_UPDATE=1` → tüm golden'ları yeniden yazar,
  * `RITIM_GOLDEN_UPDATE=<ad parçası>` → adında o metin geçenleri yazar
    (ör. `RITIM_GOLDEN_UPDATE=drt_` ya da tam ad `nodes_lggo`).
* `RITIM_GOLDEN_DIR=<klasör>` golden klasörünü değiştirir (varsayılan: bu
  başlığın yanındaki `data/`; yoksa cwd'den `core/tests/golden/data`).

```
cd <repo kökü>
RITIM_GOLDEN_UPDATE=1 build/desktop/test_golden_frames   # hepsini yaz
RITIM_GOLDEN_UPDATE=drt_ build/desktop/test_golden_frames # yalnız drt_*
git diff --stat core/tests/golden/data                    # neyin kaydığını gör
```

**Disiplin:** golden'ı yeniden üretmek bir *kararı* kaydeder. Yalnız renk
değişikliği **kasıtlıysa** yap; commit mesajında nedenini ve etkilenen vakaları
yaz. Beklenmedik bir kırmızıyı "update" ile susturma — önce `worst at …` satırına bak.

## Tolerans seçimi (neden)

İki hazır tolerans (`test_golden_frames.cpp`):

| Ad | atol | rtol | meanAtol | Kullanıldığı yer |
| --- | --- | --- | --- | --- |
| `kLinearTol` | 2e-4 | 2e-4 | 2e-5 | lineer sahne değerleri (düğüm zinciri, eski aşamalar, LUT); değerler 8.0'ın üstüne çıkabildiği için göreli terim şart |
| `kDisplayTol` | 5e-4 | 0 | 5e-5 | ekran kodu 0..1 (OpenDRT, tonemap): 10-bit/HDR yolunun çözdüğü en ince adım ≈ 1/1024 ≈ 1e-3'ün **altında** |
| kaynak kare | 1e-6 | 1e-6 | 1e-7 | üretici kayması |

Ölçüm: saklı golden'lar Apple arm64'te, varsayılan `-ffp-contract` (FMA) ile
üretildi. Aynı kaynak **FMA kapalı** derlenip (`-ffp-contract=off`, x86/başka
NDK ayarının yerine geçen en kötü durum) golden'larla karşılaştırıldığında
ölçülen en büyük fark: düğüm zinciri vakalarında `maxAbs ≈ 1.1e-4` (değer ≈ 30'un
üstünde, göreli ≈ 3e-6), `meanAbs ≤ 2.7e-6`; OpenDRT/tonemap/LUT vakalarında
`maxAbs ≤ 1.6e-5` (PQ), diğerleri < 1e-6. Yani `meanAtol` ölçülen ana makine farkının ≈ 7×–2000× üstünde, örnek başı sınır
(değerin büyüklüğüyle birlikte büyür) ≥ 2× üstünde; görünür bir renk adımının
(≥ 1e-3) ise ~5–10× altında. Bilinçli küçük bir davranış değişikliği (kontrast
1.30 → 1.3005 ya da lift master 0.05 → 0.0515) bu toleransları **aşar** ve ilgili
vakayı kırar (bir mutasyon koşusuyla doğrulandı).
Her koşuda ölçülen sayılar `MESSAGE` olarak basılır (`test_golden_frames -s`);
tolerans bu çıktıdan sıkılaştırılır/gerekçelendirilir.

Başka mimariye (x86 CI) geçilirse önce golden'ları **değiştirme**; tolerans
yetmezse farkı raporla, `meanAtol`'u değil nedeni incele.

## Mevcut vakalar

| Vaka (`TEST_CASE`) | Golden adı | Çağrılan çekirdek yol | Tolerans |
| --- | --- | --- | --- |
| harness öz-testleri (4 vaka) | — | karşılaştırma, depolama, eksik/bozuk golden, update | — |
| kaynak kare pini | `source_frame` | `makeSourceFrame` | 1e-6 |
| (a) nötr node = kimlik | *(golden yok, girişe karşı)* | `applyNodes` (nötr zincir, boş zincir, DWG gidiş-dönüş) | 1e-7 / DWG turu 2e-5 |
| (b) lift/gamma/gain/offset | `nodes_lggo` | `applyNodes` | `kLinearTol` |
| (c) log tekerlekleri shadow/mid/high, varsayılan + özel range | `nodes_log_default_range`, `nodes_log_custom_range` | `applyNodes` (`logLow/logHigh`) | `kLinearTol` |
| (d) temp/tint + contrast/pivot + sat | `nodes_temp_tint_contrast_sat` | `applyNodes` | `kLinearTol` |
| (d2) 3 düğümlü zincir: sıra, `enabled=false`, `mix`, `hue` | `nodes_chain_order_enable_mix` | `applyNodes` | `kLinearTol` (+ devre dışı düğüm = düşürülmüş zincir, 1e-7) |
| (e1) eğriler (Y + R + B) | `nodes_curves` | `applyNodes` | `kLinearTol` |
| (e2) düğüm LUT'u (sRGB kodlu look, yönetilen bağlama) | `nodes_lut_srgb_look` | `applyNodes` + `compileLutBinding` | `kLinearTol` |
| (e3) eski ton/renk aşamaları 9-20 + ACES (aşama 23) | `legacy_tone_color_stages`, `legacy_stage23_aces` | `applyToneColorStagesCpu`, `tonemapFrame` | `kLinearTol`, `kDisplayTol` |
| (e4) eski aşama 24 `.cube` LUT | `legacy_lut_stage24` | `parseCubeText` + `applyLut` | `kLinearTol` |
| (f) OpenDRT SDR sRGB 2.2 / HLG 1000 / PQ 1000 / baked 65³ | `drt_sdr_srgb22`, `drt_hlg1000`, `drt_pq1000`, `drt_baked_sdr_srgb22` | `applyNodes(DwgLinear)` → `applyOpenDrt` / `applyOpenDrtBaked` | `kDisplayTol` |
| (g) WP 5.2 proje aşaması: klip → 16-bit çalışma karesi → proje düğümü → **tek** çıkış (Rec.709 / OpenDRT); çift çıkış negatif kontrolü, sıra eşitliği, still gidiş-dönüşü | `project_stage_rec709`, `project_stage_drt_sdr` | `packWorkingDi16` → `applyProjectStage` (`docs/PROJECT_GRADE.md`) | `kDisplayTol` + bayt ≤1 |

## Yeni vaka nasıl eklenir

1. `test_golden_frames.cpp`'ye yeni bir `TEST_CASE` ekle: kareyi `source()` ile al,
   **mevcut** çekirdek fonksiyonunu çağır (renk matematiği yazma),
   `golden::checkGolden("benzersiz_ad", img, kLinearTol /* ya da kDisplayTol */)`.
2. Çalıştır → "MISSING" ile kırmızı olmalı. Çıktıyı **gözden geçir** (min/max
   mantıklı mı, NaN yok mu); sonra `RITIM_GOLDEN_UPDATE=benzersiz_ad build/desktop/test_golden_frames`.
3. Normal modda tekrar çalıştır → yeşil. `git add core/tests/golden/data/benzersiz_ad.golden`.
4. Yeni kareye ihtiyaç varsa `golden.hpp`'ye yeni bir üretici ekle (kapalı form,
   çift duyarlık, RNG/dosya yok). Mevcut üreticiyi **değiştirme** — tüm golden'lar kayar.
5. Aynı `TEST_CASE` içinde birden çok golden olabilir; tek test binary'si kapıda tek sayılır.

Başka bir test binary'si gerekirse: `build-desktop.sh`'a derleme **ve** çalıştırma
satırı + `core/CMakeLists.txt`'e `add_executable`/`add_test` ekle; kapı beklentisi
(`Status: SUCCESS` sayısı) bir artar. Bu iş **52 → 53**.

## Faz 5/6'da eklenmesi planlı vakalar

Bunlar ilgili WP'lerin kabul ölçütüne girer (plan §4 Faz 5/6). Her biri, o fazın
getirdiği **çekirdek CPU referansı** ile üretilir; referans yoksa önce o referans
yazılır (aşağıdaki "boşluklar").

| Faz | Vaka | Ne yakalar |
| --- | --- | --- |
| 5.1 | **Klip rengi** snapshot: klip `ClipGradeV2` → `applyNodes`+çıkış; Library grade'inin *kopyalanmış* hâli, kaynak değişince değişmez | Library→klip kopyalama, sürüm taşıma |
| 5.1 | **Göç:** eski kaynak-bazlı export grade'i vs klip snapshot'ına göç edilmiş grade → aynı kare (golden karşılaştırma) | Göçün görsel sadakati |
| 5.2 | **Proje rengi:** klip rengi → proje düğümleri sırası (klip önce, proje sonra) | Zincir sırası |
| 5.2 | **Bypass:** klip bypass, proje bypass, ikisi birden = giriş (kimlik) kareleri; `enabled=false` düğüm ≡ düşürülmüş zincir (bugün (d2)'de) | Bypass anahtarlarının tutarlılığı |
| 5.2/5.3 | **Çift çıkış dönüşümü yok:** zincir = N klip düğümü + proje düğümleri + **tek** OpenDRT; "iki kez OpenDRT/tonemap" uygulanmış kare golden'dan **farklı** olmalı (negatif kontrol) ve gerçek zincir golden ile eşleşmeli | Çift tonemap/çift OETF |
| 5.3 | **Önizleme = export:** analitik zincir (`applyNodes`) vs 3D LUT bake (33³/65³, `bakeOpenDrtLut`/`CubeExport`) aynı karede ΔE/abs sınırı içinde | Bake yaklaşım hatası |
| 3.x/5.3 | **Rotated + fill kare:** döndürülmüş + fill/fit kadraj matrisi uygulanmış kare (çekirdekte `warpFrame`; kadraj matrisi referansı saf matris testlerinden gelir) | Kadraj + renk sırası |
| 6.1 | **Film patch'leri:** seçilen stok çiftleri için masaüstü referans çıktısı, HDR/SDR gri+doygun patch seti; mobil tablo vs referans ΔE toleransı | Film tabloları |
| 6.4 | **Grain determinizmi:** sabit `filmSeed`+kare idx+koordinat → aynı bayt; pause/seek/export'ta aynı kare | Deterministik grain |
| 6.3/6.5 | **Zincir-sırası (çift tonemap yok) + klip filmi proje filmini yener** | Film konumu |
| ek | **HDR/SDR çiftleri:** her golden için SDR+HLG/PQ (bugün OpenDRT'de var) film/proje zinciriyle genişletilir | HDR çıkış |

## Çekirdekte CPU referansı **olmayan** alanlar (golden'a alınamadı)

Faz 5/6 başlamadan önce bu referanslar ya yazılmalı ya da başka biçimde (cihaz /
Kotlin parite testi) doğrulanmalı:

* **GPU gölgelendirici geçişleri** (GLES `NODES`, pencere/crop, film): yalnız
  Android'de çalışır. Masaüstünde `test_gpu_nodes_logic` shader-sırasını CPU
  referansıyla hizalar, ama GPU pikseli doğrudan golden'lanamaz. Önizleme≡export
  kanıtı bake/analitik CPU eşitliği + cihaz aşaması.
* **Klip/proje renk modeli (Kotlin):** `ClipGradeV2`, klip snapshot'ı, proje
  grafiği, bypass anahtarları, "Library rengini yeniden al", göç — hepsi
  Kotlin/JVM. C++ yalnız **düğüm listesini** (`NodeChainWire` kaydı) tanır; Faz 5
  testleri Kotlin tarafında düğüm listesini üretip aynı C++ zincirini çağıran
  köprü/dönüşüm vakalarını (ör. wire → `applyNodes`) golden'a bağlamalı.
* **Film emülasyonu:** hiçbir CPU referansı yok (Faz 6.1 ile birlikte gelecek);
  grain/halation/diffusion/film tabloları şu an yok.
* **Kadraj/kanvas (fit/fill, rotation, flip, aspect):** çekirdekte yalnız
  `warpFrame` (homografi) ve `test_gpu_crop_map` (crop/straighten planı) var;
  timeline kanvas matrisleri Kotlin'de. "Rotated + fill kare" golden'ı için
  önce kanvas matrisi saf fonksiyon olarak (Faz 3) ve bir CPU kompozit referansı
  gerekir.
* **N2+ düğüm özellikleri** (HSL eğrileri, qualifier, window, blur/pixelate/denoise,
  yoğunluk, giriş EI): çekirdekte uygulanmadı (`ColorModel.h` "Left out on purpose").
* **RAW/Log çözme yolları** (`developCpu`, `developEncoded`): CFA/YUV kare
  gerektirir; mevcut `test_develop*`/`test_transfer` donmuş hash'leri bunları
  zaten pinler, golden çerçevesine alınmadı (kare boyutu/dosya maliyeti).
* **Diğer OpenDRT görünümleri/ton ölçekleri** ve `SdrRec1886`: yalnız varsayılan
  look (Standard) golden'da; look/ton ölçeği kombinasyonları `test_opendrt`'in
  referans vektörleriyle (core/tests/data) pinli.
* **Çıkış kodlayıcıları** (YUV/HLG/PQ sinyalleme, 10-bit): `test_yuv` ve E1d/E2
  testleri kapsar; golden kareler **kodlama öncesi** ekran kodunda durur.

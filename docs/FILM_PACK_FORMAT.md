# Film tabloları ve film paketi biçimi (`.rfp`, v1) — Faz 6 / WP 6.2

Amaç: WP 6.1'in masaüstü referansından, stok çifti başına **per-pixel film
tablosu** (3D LUT) üretmek, bunları tek dosyalık sürümlü bir **film paketine**
(`.rfp`) koymak ve uygulamada paketi güvenle **okuyup saklamak**. GPU aşaması
(6.3) bu tabloları kullanır; uzamsal geçişler (grain/halation/difüzyon) 6.4'te
ayrıdır, tablolarda **yoktur**.

## D13 (ihlal edilemez)

- Üretilen tablolar ve paketler **film verisidir**: yalnız yerelde
  (`~/.ritimcraw-dev/film-ref/tables/`, `.../packs/`), **repoya girmez, hiçbir
  APK'ya gömülmez** (debug dahil). `assets/` veya `res/raw` altında film verisi
  yoktur.
- Uygulama bir paketi **yalnız kullanıcının seçtiği dosyadan** (SAF uri)
  içe aktarır: bayt'lar uygulama özel dizinine (`files/film-packs/`) kopyalanır,
  tam doğrulanır, sonra yerine konur.
- Repoda yalnız: araçlar (`tools/film-ref/build_tables.py`, `pack.py`,
  `filmref/{shaper,lut3d,filmpack}.py`), bu biçim belgesi, yükleyici kodu
  (`app/.../film/`), testler (sentetik veri) ve **küçük, sentetik** bir biçim
  test vektörü (`tools/film-ref/testvectors/filmpack_v1.txt`, hex).
- Koruma: `FilmReferenceDataGuardTest` `.rfp` ve `.f16` uzantılarını ve
  `film-ref/tables|packs` dizinlerini repo ağacında yasaklar (assets/res/raw
  dahil her yer); `.gitignore` aynı desenleri dışlar.

## Tablo üretimi (`tools/film-ref/build_tables.py`)

```
python3 tools/film-ref/build_tables.py                  # 4 çift → tables/<FR-x>.lut3d.f16 + index.json
python3 tools/film-ref/build_tables.py --sweep 33,49,65  # yalnız ölçüm, hiçbir şey yazmaz
python3 tools/film-ref/pack.py build                     # → packs/ritimcraw.film.core-1.rfp
python3 tools/film-ref/pack.py verify ~/.ritimcraw-dev/film-ref/packs/ritimcraw.film.core-1.rfp
```

Zincir (her düğüm için):

```
düğüm kodu (DaVinci Intermediate, 0…1) ──DI çöz──▶ DWG sahne-lineer
  ──referans, per-pixel mod (generate.py ile aynı parametreler: grain/halation/
    difüzyon/oto pozlama KAPALI; giriş DWG adıyla, CAT16 referansın içinde)──▶
  DWG lineer baskı/tarama çıktısı ──log2──▶ float16 tablo (kırmızı en hızlı)
```

- **Giriş:** DWG sahne-lineer (plan D2). Referansa geçiş 6.1'deki efektif
  DWG → film XYZ matrisiyle (CAT16, referansın kendi içinde) — tablo ayrı bir
  ön-matris içermez; 6.3'te DI → tablo kodu doğrudan bağlanır.
- **Çıkış:** DWG lineer, ekran-referanslı baskı sonucu; **ikinci tonemap yok**
  (6.1 sözleşmesi). Referans çıktısı [0, 1] içindedir (çıkış gamut sıkıştırması
  açık).
- Üretilen her tablo, yazılmadan önce **doğrulanır** (aşağıda); `table`
  katmanını geçmeyen çift yazılmaz (çıkış kodu 1). `pack.py build` de
  doğrulaması geçmemiş çifti pakete koymayı reddeder.

### Shaper (giriş kodlaması)

**DaVinci Intermediate** (Blackmagic, Wide Gamut Intermediate whitepaper):
`x ≤ 0,00262409 → 10,44426855·x`, aksi `(log2(x + 0,0075) + 7) · 0,07329248`.

| | lineer | DI kodu |
| --- | --- | --- |
| siyah | 0 | 0 (ızgara düğümü) |
| −8 EV (0,18·2⁻⁸) | 0,000703 | 0,0073 (doğrusal topuk) |
| orta gri | 0,18 | 0,336 |
| +8 EV (0,18·2⁸) | 46,08 | 0,918 |
| kod 1,0 | ≈ 100 | 1,0 |

Neden: (1) D2'nin log sinyali — 6.3 GPU'su DI-kodlu DWG taşır, tablo bu
kodla doğrudan adreslenir; (2) belgelenen **−8…+8 EV** aralığı tablonun
≈ %91'ini kullanır (49³'te 0…+8 EV yarısı ≈ 28 aralık, ≈ 0,29 EV/aralık);
(3) siyah tam bir düğümdür, ofset/kırpma gerekmez. Alan dışı kodlar
(negatif DWG bileşeni, > ≈100 lineer) **kenara kenetlenir** (`clamp: edge`):
yalnız tanısal patch'ler (`dwg_outside_*`, `locus_500/520nm`) etkilenir ve
sonlu kalır.

### Değer kodlaması (çıkış eğrisi)

Tablo **log2(çıkış)** saklar (`value_encoding: log2`, taban 2⁻²⁰);
enterpolasyon **kodlanmış** değerlerde yapılır, sonra `2^v` ile çözülür (6.3
shader'ında enterpolasyondan **sonra** tek `exp2`). Gerekçe: baskı çıktısı
yoğunluğun üsteli (T = 10^−D); log alanında ton eğrisi ve nötr eksen çok daha
düzdür. Ölçüm (aynı çözünürlük, tetrahedral): lineer değerlerle 49³ yalnız
2/4 çift geçer, log2 ile 4/4.

### Enterpolasyon

**Tetrahedral** (dört düğüm; nötr eksende yalnız köşegen düğümler arasında
1-boyutlu). 6.3 bunu `texelFetch` ile elle yapar; donanım LINEAR filtresi
trilinear'dır, aynı doğruluk için daha büyük tablo ister (aşağıdaki ölçüm)
ve bazı mobil GPU'larda filtre ağırlıkları düşük hassasiyetlidir. Trilinear
biçimde desteklenir (`interpolation: trilinear`) ama ilk pakette kullanılmaz.

### Çözünürlük seçimi (ölçüm, 2 Aralık 2026)

`table` katmanı (ΔE2000 maks 1,0 / ort. 0,35, ΔE_ITP maks 2,5, atol 0,002 +
rtol 0,01; zorunlu 100 patch). Değerler 4 çiftin **en kötüsü**; tablo float16,
log2 değer, DI shaper:

| Boyut | Enterpolasyon | Geçen çift | ΔE2000 ort. | ΔE2000 maks | ΔE_ITP maks |
| --- | --- | --- | --- | --- | --- |
| 17³ | tetrahedral | 0/4 | 0,846 | 3,889 | 9,95 |
| 33³ | tetrahedral | 0/4 | 0,240 | 1,054 | 3,00 |
| 33³ | trilinear | 0/4 | 0,457 | 1,947 | 5,26 |
| 41³ | tetrahedral | 0/4 | 0,162 | 0,703 | 1,79 |
| 45³ | tetrahedral | 3/4 | 0,149 | 0,533 | 1,98 |
| 47³ | tetrahedral | 3/4 | 0,137 | 0,635 | 1,65 |
| **49³** | **tetrahedral** | **4/4** | **0,120** | **0,457** | **1,53** |
| 49³ | trilinear | 0/4 | 0,224 | 0,700 | 2,84 |
| 55³ | trilinear | 3/4 | 0,166 | 0,579 | 1,87 |
| 57³ | tetrahedral | 4/4 | 0,083 | 0,257 | 0,90 |
| 57³ | trilinear | 4/4 | 0,145 | 0,640 | 1,75 |
| 65³ | tetrahedral | 4/4 | 0,075 | 0,322 | 0,96 |

33³'te başarısızlık ΔE ortalamasından değil, orta tonlarda kanal başı mutlak
sınırdan ve koyu tonlarda ΔE_ITP'den gelir. 45³/47³'te yalnız FR-D bir patch'te
kalır (patch'lerin ızgaraya göre konumu: geçiş eşiği tam monoton değildir).

**Seçim: 49³, tetrahedral, log2 değer, DI shaper** — `table` katmanını 4/4
geçen en küçük çözünürlük. Bellek: çift başına 49³·3·2 = **705 894 bayt**
(RGB16F; GPU'da RGBA16F'e genişletilirse ≈ 0,9 MiB). 57³ daha geniş pay verir
(`--size 57`); yeni bir çift 49³'te kalırsa önce o denenir.

### Ölçülen `table` katmanı hataları (seçilen ayar, 4 çift)

CPU float değerlendirme (float16 tablo → tetrahedral → exp2 → float32),
zorunlu patch'ler:

| Çift | Sonuç | ΔE2000 ort. | ΔE2000 maks | ΔE_ITP maks | mutlak maks |
| --- | --- | --- | --- | --- | --- |
| FR-A | PASS | 0,101 | 0,288 | 1,13 | 0,0048 |
| FR-B | PASS | 0,102 | 0,356 | 1,34 | 0,0051 |
| FR-C | PASS | 0,102 | 0,353 | 1,21 | 0,0051 |
| FR-D | PASS | 0,120 | 0,457 | 1,53 | 0,0058 |

(Mutlak hata sınırı `atol + rtol·|değer|`'dir; 0,5 civarı bir değerde ≈ 0,007.)
Paket üzerinden uçtan uca (`pack.py verify`: paket → çözme → değerlendirme →
golden) aynı sayılar. Tanısal patch'ler sonludur; DWG dışı girişler kenara
kenetlendiği için referanstan uzaktır (beklenen, zorunlu değil).

**Hold-out** (rapor; kapı değil): tohumlu 2048 rastgele giriş (−8…+8 EV
parlaklık, rastgele gamut-içi kroma) doğrudan referansla: ΔE2000 ort.
0,088–0,111, p99 0,46–0,58, maks 2,3–4,8. ΔE > 1 olan noktalar %0,15–0,34;
en kötüleri **aşırı doygun (≥ %92), çok parlak (+7,6 EV) veya çok koyu**
neredeyse saf kırmızı girişlerdir (çıkış gamut sıkıştırmasının dizinde
keskinleştiği bölge). 6.3 GPU katmanı (`gpu`: maks 2,0) bu bölgeyi ayrıca
gözler.

## Paket biçimi v1

Tek dosya, little-endian:

| Ofset | Boyut | Alan |
| --- | --- | --- |
| 0 | 8 | sihirli bayt `89 52 46 50 0D 0A 1A 0A` (`\x89RFP\r\n\x1a\n`; metin modu/7-bit bozulmasını yakalar) |
| 8 | 2 | biçim **major** (u16) = 1 |
| 10 | 2 | biçim **minor** (u16) = 0 |
| 12 | 4 | manifest uzunluğu M (u32), ≤ 1 MiB |
| 16 | 8 | yük (payload) uzunluğu P (u64), ≤ 512 MiB |
| 24 | 8 | ayrılmış, **sıfır** |
| 32 | M | manifest, UTF-8 JSON |
| 32+M | P | tablolar, manifest `tables` sırasıyla **bitişik** |
| 32+M+P | 32 | **SHA-256**(bayt [0, 32+M+P)) — bütünlük |

**Sürüm kuralı:** okuyucu yalnız kendi major'ını okur (farklı/0 →
`UNSUPPORTED_VERSION`); daha yeni **minor** okunur (yalnız ek alanlar; bilinmeyen
manifest alanları yok sayılır). Yeni tablo türü/dtype/shaper/enterpolasyon =
kapalı küme dışı → `UNSUPPORTED_CONTENT` (yarım okuma yok).

**Kontrol sırası** (iki okuyucuda aynı, aynı hata adı): sihirli bayt →
major → ayrılmış alan → sınırlar → dosya uzunluğu (kısa → `TRUNCATED`, fazla →
`CORRUPT`) → SHA-256 sonu → manifest (UTF-8, JSON, kurallar) → tablo başına
açma + uzunluk + SHA-256. Tablolar ancak tüm dosya doğrulandıktan sonra çözülür.

Hata türleri (Python `filmpack.PackError.code` = Kotlin `FilmPackError.Kind`):
`NOT_A_PACK`, `UNSUPPORTED_VERSION`, `TRUNCATED`, `CORRUPT`, `BAD_MANIFEST`,
`UNSUPPORTED_CONTENT`, `TOO_LARGE` (+ Kotlin'de `IO`: dosya/izin hatası).

### Manifest (`schema: ritimcraw.filmpack.manifest/1`)

Yazıcılar **kanonik** JSON üretir: anahtarlar kod noktası sırasına göre
sıralı (her seviyede), boşluk yok, ASCII dışı karakterler ham UTF-8, yalnız
`" \ ` ve kontrol karakterleri kaçışlı, tam sayılar kesirsiz. Okuyucular her
geçerli JSON'u kabul eder.

```json
{
  "schema": "ritimcraw.filmpack.manifest/1",
  "pack": {"id": "ritimcraw.film.core", "version": "1", "created": "…Z", "generator": "…"},
  "source": {"url": "<referans URL>", "commit": "<40 hex>", "version": "…"},
  "licenses": [{"name": "…", "applies_to": "code|data", "file": "…", "sha256": "<64 hex>"}],
  "patch_set": {"sha256": "…", "count": 105},
  "pairs": [{
    "code": "FR-A",
    "display_name": {"en": "…", "tr": "…"},
    "negative_sha256": "…", "print_sha256": "…",
    "input":  {"space": "DaVinci Wide Gamut", "white": "D65", "encoding": "scene-linear"},
    "output": {"space": "DaVinci Wide Gamut", "encoding": "linear", "referred": "display"},
    "table": "FR-A.lut3d",
    "validation": {"tier": "table", "pass": true, "de2000_mean": 0.1006, "de2000_max": 0.2884, "…": "…"},
    "golden_sha256": "…"
  }],
  "tables": [{
    "id": "FR-A.lut3d", "kind": "lut3d", "size": 49, "channels": 3,
    "dtype": "float16le", "layout": "rgb_r_fastest",
    "interpolation": "tetrahedral", "value_encoding": "log2",
    "shaper": {"kind": "davinci_intermediate", "domain": [0, 1], "clamp": "edge"},
    "offset": 0, "stored_length": 705894, "raw_length": 705894,
    "compression": "none", "sha256": "<ham tablo SHA-256>"
  }]
}
```

Kurallar (v1):

- `pack.id`: `[a-z0-9][a-z0-9._-]{0,63}` (dosya adı olarak güvenli);
  `pack.version`: boş olmayan dize (≤ 32). Depoda kimlik = `pack.id`.
- `source.url` + `source.commit` zorunlu (sentetik paketlerde `synthetic:…`).
- `licenses[]`: `name` + lisans **metninin** SHA-256'sı (zorunlu); `applies_to`
  (`code`/`data`) ve `file` isteğe bağlı. Lisanslar ekranı bunları "Yüklü film paketleri" bölümünde gösterir (WP 7.4).
- `tables[]` boş olamaz; `kind=lut3d`, `dtype=float16le`,
  `layout=rgb_r_fastest` (giriş (r,g,b) → `((b·N)+g)·N+r`, düğüm i = kod
  i/(N−1)), `channels=3`, `2 ≤ size ≤ 129`,
  `raw_length = size³·3·2`, `offset`'ler 0'dan bitişik ve toplamı P;
  `compression ∈ {none, zlib}` (`none` → `stored_length = raw_length`);
  `sha256` = **açılmış** tablonun SHA-256'sı (küçük harf hex).
- `pairs[]` boş olamaz; `code` benzersiz; `table` var olan bir tabloyu
  gösterir; `display_name` boş olmayan `{yerel: ad}` (yerel paket kendi
  adlarını taşır — **repo** dosyalarında stok adı yoktur);
  `input/output.space` + `.encoding` zorunlu.

Sıkıştırma isteğe bağlıdır (`pack.py build --zlib`): ilk 4 çiftlik paket
düz 2 829 588 bayt, zlib ile 1 545 426 bayt.

### Test vektörü (çapraz uyum)

`tools/film-ref/testvectors/filmpack_v1.txt` — küçük (≈ 10 KB), metinsel, iki
2³ **sentetik** tablo (float16 uç değerleri: alt-normal 2⁻²⁴, 65504, −0, −2;
biri lineer, biri log2): `manifest_base`, tablo tanımları ve hex değerleri,
beklenen `pack` (düz) ve `pack_zlib` (Python zlib) hex'i, beş `sample.*`
(DWG giriş → beklenen çıkış; alan dışı giriş dahil).

- Python testi: dosya = yazıcının ürettiği; vektör kendi girdilerinden yeniden
  kurulur; iki paket de çözülür; örnekler tutar.
- Kotlin testi (`FilmPackVectorTest`): **bağımsız** Kotlin yazıcısı
  (`FilmPackWriter`, test desteği) `pack`'i bayt bayt üretir; okuyucu `pack` ve
  `pack_zlib`'i çözer; CPU örneklemesi (shaper + tetrahedral + log2) Python
  örnekleriyle 1e-6 göreli tutar; float16 kodlaması 65 536 bit deseninin
  tamamında gidiş-dönüş.
- Biçim değişirse: `python3 tools/film-ref/pack.py vector --write` (ve minor
  /major kararı bu belgeye yazılır).

## Uygulama içi yükleyici (`app/src/main/java/com/ritim/ritimcraw/film/`)

UI yok (6.6). Android türü yok: tamamı JVM testli.

| Sınıf | Rol |
| --- | --- |
| `FilmPackReader` | `read(File)` / `read(ByteArray)` → `FilmPackResult.Ok(FilmPack)` \| `Err(FilmPackError)`; `readManifest(File)` (yalnız başlık + manifest, listeleme için ucuz); `parseHeader`. Asla fırlatmaz; bellek yetmezse `TOO_LARGE`. |
| `FilmPackManifest` | Manifest modeli + v1 doğrulaması (`FilmStockPair`, `FilmTableDescriptor`, `License`, `Source`); `raw` bilinmeyen alanları korur; `displayNameFor(locales)`. |
| `FilmLut3D` | Çözülmüş tablo: `halfBits()`, `toFloatArray()` (kodlanmış değerler), `halfBuffer()` (doğrudan, yerel sıralı RGB16F tampon — GL'e dönüştürmeden yüklenir), `node()`, `sample(r,g,b)` (CPU referansı: shaper → enterpolasyon → çözme). `FilmShaper`, `Half16` (float16 ⇄ float). |
| `FilmPackStore` | `files/film-packs/<packId>.rfp`. `importFrom(uri)` (yalnız kullanıcı seçimi; kopya → tam doğrulama → atomik yerleştirme; aynı id → değiştirir ve eski sürümü bildirir; reddedilen dosya iz bırakmaz ve iyi paketi bozmaz), `list()` (paketler + bozuk dosyalar), `load(id)` (tam doğrulama), `delete(id)`, `deleteBroken`. |

## Test sayıları (WP 6.2 eklemeleri)

- Python (`tools/film-ref/tests`): 50 → **90** (`test_shaper_lut` 15,
  `test_filmpack` 24 — gerçek referans varsa 4 çiftin 49³ tablolarını geçici
  dizine üretip `table` katmanını şart koşan test dahil, yoksa atlanır;
  `test_naming_and_data` +1; ad taraması bu belgeye ve `film/` Kotlin
  dosyalarına genişletildi).
- Kotlin JVM (`com.ritim.ritimcraw.film`): **34** (`FilmPackReaderTest` 15,
  `FilmPackStoreTest` 9, `FilmPackVectorTest` 5, `FilmLut3DTest` 5) +
  `FilmReferenceDataGuardTest` (`.rfp`/`.f16`, `tables|packs` eklendi).

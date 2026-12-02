# Masaüstü film referansı ve golden patch'ler (Faz 6 / WP 6.1)

Amaç: Ritimcraw'ın film zinciri (6.2 tablo üretimi, 6.3 GPU per-pixel aşaması)
için **ölçülebilir bir doğruluk hedefi** kurmak. Sabit bir commit'teki açık
kaynak spektral film simülasyonu (referans) yerel geliştirme makinesine kurulur,
Ritimcraw'ın sentetik patch seti seçilen stok çiftlerinden geçirilir ve çıkan
float değerler **golden** olarak saklanır. Sonraki aşamalar kendi çıktılarını bu
golden'larla, bu belgedeki tolerans sözleşmesine göre karşılaştırır.

- **Kaynak:** <https://github.com/andreavolpato/spektrafilm> · commit `500bc429b7e93450ef228305c319dc03d8e185d1` (etiket v0.3.3)

Yukarıdaki satır referansın repodaki **tek** adresidir. Araçlar URL'yi ve
commit'i bu satırdan okur (`tools/film-ref/filmref/source.py`); başka hiçbir
dosya referansı adıyla anmaz. Commit değiştirmek = bu satırı değiştirmek +
golden'ları yeniden üretmek + sonuç özetini aşağıya yazmak.

## D13 kuralları (ihlal edilemez)

1. **Film verisi repoya girmez, hiçbir derlemeye gömülmez.** Stok profilleri,
   spektral tablolar, referansın kaynak kodu ve **ürettiği her çıktı** (golden
   float dökümleri dahil) yalnız yerel dizinde durur:
   `~/.ritimcraw-dev/film-ref/` (`RITIMCRAW_FILMREF_HOME` ile değiştirilebilir).
2. Repoda yalnız **kendi araçlarımız** vardır: kurulum/üretim/karşılaştırma
   betikleri, patch seti **tanımı** (kapalı formdan hesaplanan sentetik
   değerler), manifest şeması + örnek manifest, stok çifti **hash'leri**,
   tolerans sözleşmesi ve bu belge.
3. Stok çiftleri repoda **ad ile değil**, referansın sabit commit'teki profil
   dosyalarının SHA-256'sı ile tanımlanır (`tools/film-ref/pairs.json`). Adlar
   yerelde hash'ten çözülür ve yalnız yerel manifeste yazılır.
4. Araçlar repo içine veri yazmayı reddeder (`paths.assert_outside_repo`).
5. Koruma: `app/src/test/.../FilmReferenceDataGuardTest.kt` (her Android
   kapısında koşar) repo ağacında film verisi olmadığını doğrular; `.gitignore`
   yerel dizin desenlerini ve veri uzantılarını dışlar.

## Dizin düzeni

Repo (`tools/film-ref/`):

| Dosya | Rol |
| --- | --- |
| `setup.sh` → `setup.py` | Kurulum (idempotent): sabit commit'te klon, izole venv, sürüm sabitli paketler, yerel manifest |
| `requirements.lock.txt` | Referans çalışma zamanının tam sürüm pin'leri (GUI yığını kurulmaz) |
| `generate.py` | Patch setini stok çiftlerinden geçirir, golden + manifest yazar |
| `compare.py` | ΔE2000 / ΔE_ITP / kanal başı mutlak hata, patch başına rapor, eşik parametreli |
| `gate.sh` | Masaüstü kapısı adımı (`tools/build-desktop.sh` sonunda) |
| `patches.json` | Patch seti (DWG lineer değerler) — `filmref/patches.py` ile üretilir |
| `pairs.json` | Stok çiftleri: kod + rol + profil hash'leri |
| `contract.json` | Ortak tolerans sözleşmesi (katmanlar: `exact`, `table`, `gpu`) |
| `manifest.schema.json`, `manifest.example.json` | Yerel manifestin şeması ve örneği (veri değil, sahte değerler) |
| `filmref/` | Ortak stdlib modülleri: `colour_math`, `patches`, `manifest`, `golden`, `compare_core`, `paths`, `source` |
| `tests/` | Python `unittest` (sentetik referansla; gerçek kurulum gerekmez) |
| `build_tables.py` | **WP 6.2:** çift başına per-pixel 3D LUT üretimi + `table` katmanı doğrulaması (`docs/FILM_PACK_FORMAT.md`) |
| `pack.py` | **WP 6.2:** `.rfp` film paketi kur / incele / doğrula; biçim test vektörü |
| `filmref/{shaper,lut3d,filmpack}.py` | **WP 6.2:** DI shaper, LUT düzeni + float16 + enterpolasyon, paket biçimi v1 |
| `testvectors/filmpack_v1.txt` | **WP 6.2:** paket biçiminin sentetik, hex test vektörü (Python ↔ Kotlin) |

Yerel (`~/.ritimcraw-dev/film-ref/`, repo dışı):

```
src/                    referans klonu, HEAD = sabit commit (detached), dokunulmaz
venv/                   python3.13 sanal ortamı (+ .ritimcraw-stamp = lock hash'i)
manifest.json           kaynak URL, commit, sürüm, lisans adları + dosya hash'leri,
                        veri dosyası hash'leri, ortam, çift adları, golden hash'leri
golden/<FR-x>/output.f32  float32 LE, N×3, patches.json sırası
golden/<FR-x>/meta.json   uzaylar, boyut, hash, patch id listesi
tables/<FR-x>.lut3d.f16   WP 6.2: 49³ float16 film tablosu (build_tables.py)
tables/index.json         tablo tanımları + doğrulama sayıları
packs/<id>-<sürüm>.rfp    WP 6.2: film paketi (pack.py build) — APK'ya hiç girmez
```

## Adımlar

```
bash tools/film-ref/setup.sh                    # klon + venv + manifest (tekrar çalıştırmak güvenli)
bash tools/film-ref/setup.sh --upstream-tests   # + referansın kendi testlerinin özeti manifeste
python3 tools/film-ref/generate.py              # 4 çift → ~/.ritimcraw-dev/film-ref/golden/
python3 tools/film-ref/compare.py --verify-manifest
python3 tools/film-ref/compare.py GOLDEN_DIR/FR-A my_output.f32 --tier gpu --show all
python3 -m unittest discover -s tools/film-ref/tests -t tools/film-ref
```

`generate.py` sistem `python3` ile çağrılsa da kendini venv içinde yeniden
başlatır. `--into DIR` çıktıları başka yere yazar ve manifeste dokunmaz
(yeniden üretim öz-kontrolü bununla yapılır).

## Patch seti (`patches.json`, 105 patch)

Tümü **DaVinci Wide Gamut, sahne-lineer, D65**, orta gri 0,18 (plan D2 çalışma
alanı). Değerler kapalı formdan hesaplanır, RNG yok; `filmref/patches.py`
yeniden üretir, birim testi JSON ile kodu kilitler.

| Grup | Adet | İçerik |
| --- | --- | --- |
| `gray_ladder` | 33 | −8 … +8 EV, 0,5 EV adım (0,18·2^EV). ≤ 1,0 olanlar `sdr`, üstü `hdr` |
| `neutral_gradient` | 17 | lineer 0 … 1, 1/16 adım (siyah dahil) |
| `primaries` | 12 | Rec.709 ve BT.2020 ana + ara renkleri, 0,5 lineer sürüş |
| `dwg_edge` | 6 | DWG RGB'de `0,25·(k·e_i + (1−k)·1)`: k=0,9 **yakın** (DWG içinde), k=1,1 **dışında** (negatif bileşen). DWG mavi primary'si y<0 olduğu için xyY kurgusu yerine DWG RGB'de tanımlı |
| `spectral_locus` | 5 | 470/500/520/580/610 nm kromatiklikleri, Y=0,1 (500 ve 520 nm DWG dışında) |
| `memory` | 27 | koyu/açık/derin/orta ten, gökyüzü mavisi, yeşillik, mavimsi yeşil, turuncu, mor-mavi; her biri −2/0/+2 EV (sRGB 8-bit koddan) |
| `hdr_saturated` | 5 | Rec.709 kırmızı/yeşil/mavi/sarı ×4 ve parlak turuncu (> 1,0) |

**Zorunlu (required)** = DWG gamutu içinde (tüm bileşenler ≥ 0): 100 patch.
Negatif bileşenli 5 patch (`dwg_outside_*`, `locus_500nm`, `locus_520nm`)
**tanısaldır**: raporlanır, yalnız iki tarafta da sonlu (NaN/Inf yok) olmaları
gerekir.

## Giriş/çıkış uzayı ve dönüşüm notu

Referansın çalışma zamanı sözleşmesi (kaynağından okundu): **lineer RGB, adı
verilen primaries kümesinde → film + baskı + tarama fiziği → lineer RGB, adı
verilen primaries kümesinde**. Varsayılan giriş ProPhoto RGB'dir; transfer
fonksiyonu (CCTF) çağıranın işidir. Giriş RGB'si referans içinde
`colour.RGB_to_XYZ(..., illuminant=<filmin referans aydınlatıcısı>,
chromatic_adaptation_transform="CAT16")` ile XYZ'ye çevrilir, yani girişin
beyazı (DWG için D65) filmin referans aydınlatıcısına (günışığı negatiflerinde
D55) **CAT16** ile adapte edilir; ardından spektral yukarı örnekleme gelir.

Ritimcraw seçimi:

- **Giriş:** DWG sahne-lineer, CCTF yok, referansa adıyla
  (`"DaVinci Wide Gamut"`) verilir. Ayrı bir ön-matris uygulanmaz; matrisi
  referans kendisi kurar. Kayıt için her çiftin efektif
  **DWG → film XYZ** matrisi (CAT16 dahil) yerel manifestte
  `pairs.<FR-x>.input_dwg_to_film_xyz` alanındadır. 6.2 tablo üretimi aynı yolu
  kullanmalı; 6.3 GPU girişinde DI → DWG lineer dönüşümü (D2) bu tabloların
  girişine bağlanır.
- DWG → XYZ (D65, beyaz Y=1), primaries'ten hesaplanan ve bağımsız bir renk
  kütüphanesiyle birebir doğrulanan matris (`patches.json` → `space.dwg_to_xyz`):

  ```
  [ 0.700622392  0.148774815  0.101058720 ]
  [ 0.274118511  0.873631896 -0.147750407 ]
  [-0.098962913 -0.137895325  1.325915989 ]
  ```

- **Çıkış:** DWG lineer, CCTF yok. Referansın varsayılan çıkış gamut
  sıkıştırması (OkLCh, çıkış küpüne) açık kalır; biz kırpmayız. Çıkış bir
  **baskı/tarama** sonucudur, ekran-referanslıdır: Ritimcraw zincirinde
  sahne-lineer sayılmaz ve üstüne ikinci bir tonemap uygulanmaz (plan 6.3,
  araştırma §I).
- **Pozlama:** otomatik pozlama kapalı, `exposure_compensation_ev = 0`; 0,18
  girişi filmin nominal orta grisine düşer.
- **Mod:** referansın deterministik per-pixel modu (`lut_mode`): grain,
  halation, difüzyon, glare, lens/tarayıcı bulanıklığı, beyaz/siyah düzeltme
  ve otomatik pozlama **kapalı**. Uzamsal geçişler 6.4'te ayrıca doğrulanır.

## Stok çiftleri (kod adlarıyla)

Seçim araştırma §I'deki "ilk pakette sınırlı, doğrulanmış eşleştirmeler"
önerisine göre: farklı kullanım (sinema/fotoğraf), farklı kontrast ve farklı
boya seti örneklensin; 4 çift, 3 negatif + 4 baskı profili.

| Kod | Rol | Neden |
| --- | --- | --- |
| **FR-A** | sinema renkli negatifi (günışığı, orta hız) + standart baskı filmi | Ana hedef: sinema "film look"unun temsili; çoğu kullanıcı varsayılanı |
| **FR-B** | FR-A ile aynı negatif + yüksek kontrast / yüksek doygunluk baskı filmi | Kontrast varyantı: aynı negatifle yalnız baskı aşamasının etkisini ayırır |
| **FR-C** | fotoğraf, düşük kontrastlı portre negatifi + eşleşen renkli kâğıt (referansın varsayılan çifti) | Düşük kontrast varyantı ve ten tonları; kâğıt (print film değil) baskı kalibrasyonu |
| **FR-D** | ikinci bir üreticiden fotoğraf negatifi + kâğıt | Farklı boya seti / spektral duyarlılık: tabloların tek üreticiye fazla uymadığını yakalar |

Tüm çiftler referansın nötr baskı filtresi veritabanında kayıtlıdır (varsayılana
düşme uyarısı yok). Gerçek adlar: yerel manifest `pairs`.

## Karşılaştırma sözleşmesi (6.2 / 6.3 ve C++/Kotlin portları için)

Makine-okur hali: `tools/film-ref/contract.json`. Her port aynı kuralı uygular.

- **Giriş:** `patches.json` sırası, DWG sahne-lineer float32, 1×N×3.
- **Çıkış:** DWG lineer float32, N×3, ham little-endian (`output.f32`).
- **Ölçütler (patch başına):**
  - ΔE2000: DWG lineer → XYZ (D65, Y_beyaz=1) → CIE Lab → CIEDE2000.
  - ΔE_ITP (BT.2124): DWG → BT.2020 → ICtCp (PQ), lineer 1,0 = 100 cd/m²;
    negatif LMS işaret korunarak kodlanır.
  - Kanal başı mutlak hata: `|got − want| ≤ atol + rtol·|want|`.
- **Geçme kuralı:** her **zorunlu** patch üç sınırın hepsini sağlar **ve**
  zorunlu patch'lerin ΔE2000 ortalaması `de2000_mean` altında kalır. Tanısal
  patch'ler yalnız "tek tarafta NaN/Inf yok" koşulunu sağlar.
- **Katmanlar:**

| Katman | Kullanım | ΔE2000 maks | ΔE2000 ort. | ΔE_ITP maks | atol | rtol |
| --- | --- | --- | --- | --- | --- | --- |
| `exact` | referans ↔ kendisi (yeniden üretim, masaüstü kapısı) | 0 | 0 | 0 | 0 | 0 |
| `table` | 6.2 tabloları, CPU float32 değerlendirme | 1,0 | 0,35 | 2,5 | 0,002 | 0,01 |
| `gpu` | 6.3 GPU aşaması (RGBA16F doku, highp) | 2,0 | 0,75 | 5,0 | 0,004 | 0,02 |

Gerekçe: ΔE2000 ≈ 1 yan yana fark edilebilirlik eşiği; tablo enterpolasyonu
bunun altında kalmalı, GPU katmanı fp16 doku nicemlemesi (≈ 1e-3 göreli) ve
tablo hatasını birlikte taşır. Mutlak sınır koyu tonlarda Lab'ın gevşekliğini
kapatır; ΔE_ITP HDR patch'lerinde (> 1,0) Lab'ın tanımlı olmadığı bölgeyi
tartar. Sınırlar 6.2'de ölçülen gerçek hatayla daraltılabilir, gevşetilemez
(gevşetme = sahip kararı, belgeye yazılır).

## Masaüstü kapısı

`tools/build-desktop.sh` sonunda `tools/film-ref/gate.sh` koşar:

1. `tools/film-ref/tests` birim testleri (sistem `python3`; yoksa atlanır).
2. Yerel golden **varsa**: manifest hash bütünlüğü + tüm çiftlerin referanstan
   geçici dizine **yeniden üretilmesi** ve golden ile `exact` katmanda
   karşılaştırılması (ortam/sürüm kaymasını yakalar; 4 çift ≈ 4 sn).
3. Yerel referans **yoksa**: `film-ref: atlandı (yerel referans yok)` — başarısız
   sayılmaz (CI/başka makine güvenliği). `RITIMCRAW_FILMREF_SKIP=1` adım 2'yi
   bilinçli olarak atlar.

Kapının doctest `SUCCESS` sayısı değişmez (53); film adımı kendi satırını basar.

## Tablolar ve paket (WP 6.2)

Bu golden'lar `table` katmanının hedefidir: `build_tables.py` 4 çifti 49³
tetrahedral / log2 değer / DaVinci Intermediate shaper ile tablolar ve
hepsi geçer (ΔE2000 ort. 0,10–0,12, maks 0,29–0,46; ΔE_ITP maks 1,13–1,53).
Seçim gerekçesi, ölçüm tablosu, paket biçimi (`.rfp`) ve uygulama içi
yükleyici: `docs/FILM_PACK_FORMAT.md`.

## Lisans notu (hukuki görüş değil)

Referansın kodu **GPL-3.0**, profil/tablo verisi **CC BY-SA 4.0** olarak beyan
edilir (envanter: `docs/LICENSE_INVENTORY.md` F4, §6). Bu WP hiçbir referans
kodunu ya da verisini repoya veya APK'ya almaz: repoya yalnız Ritimcraw'ın kendi
araçları girer; referans yalnız geliştirme makinesinde, ayrı bir süreç olarak
çalıştırılır. Golden çıktılar profil verisinden türediği için aynı veri
lisansına tabi sayılır ve yerelde kalır. Dağıtım/lisans yolu kararı plan D13 /
Q4 gereği tüm fazlardan sonra sahibe tek soruyla sorulur.

## Kurulum sonucu (yerel, 2 Aralık 2026)

Sayılar özettir; veri değil. Golden'ların kendisi yalnız yerelde.

- Referans sabit commit'te kuruldu (v0.3.3), Python 3.13.13 venv,
  `requirements.lock.txt` pin'leri; 213 veri dosyası hash'lendi.
  `setup.sh` ikinci çalıştırmada değişiklik yapmadan ≈ 0,5 sn'de döner.
- Referansın kendi testleri (`--upstream-tests`, regresyon + duman):
  **9 geçti, 2 kaldı**. Kalan ikisi baskı yolunun eski regresyon anlık
  görüntüleri (gri rampa, `max_abs ≈ 9e-3`); iki ayrı bağımlılık setiyle
  (bu pin'ler ve en yeni sürümler) aynı sonuç → bu commit'te upstream anlık
  görüntülerinin güncel olmadığına işaret eder, Ritimcraw ortamından
  kaynaklanmaz. Golden'lar bu commit'in **mevcut** davranışını dondurur.
- `generate.py`: 4 çift × 105 patch, toplam ≈ 4 sn; NaN/Inf yok; çıkış aralığı
  ≈ 3e-5 … 0,74 (baskı beyazı ≈ 0,70–0,74, ekran-referanslı).
  Orta gri (0,18 giriş) → FR-A ≈ 0,171 · FR-B ≈ 0,155 · FR-C ≈ 0,174 · FR-D ≈ 0,176.
- **Öz-karşılaştırma** (yeniden üretim ↔ golden, `exact`): 4/4 çift
  **0 hata** (ΔE2000 = ΔE_ITP = mutlak hata = 0, bit düzeyinde aynı).
- Sözleşmenin ayırt ediciliği: çiftler arası fark `gpu` toleransının çok
  üstünde — FR-A↔FR-B ΔE2000 ort. 1,89 / maks 5,0; FR-A↔FR-C 4,49 / 15,5;
  FR-C↔FR-D 3,49 / 18,5. Yani `gpu` katmanında geçen bir uygulama stok
  çiftini gerçekten ayırt edecek doğruluktadır.
- Tanısal not: DWG dışı kırmızı (`dwg_outside_red`) giriş gamut sıkıştırması
  sonrası magentaya kayar; zorunlu değil, 6.2'de tablo alanı kenarında izlenir.

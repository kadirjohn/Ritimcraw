# Ritimcraw — Lisans yolu karar özeti (Q4, WP 7.4)

**Durum:** karar **verilmedi**. Plan D13 / §8 Q4 gereği sahibe tüm fazlar bittikten sonra tek soru olarak sorulacak. Bu belge o soru için tarafsız bir **mühendislik özetidir — hukuki tavsiye değildir**; lisans uyumluluğu/yükümlülük yorumu bir hukukçuya aittir.
**Kaynaklar:** `docs/LICENSE_INVENTORY.md` (APK içeriği, F1–F5), `NOTICE` (A/B/C bölümleri), `docs/FILM_PACK_FORMAT.md` (paket manifesti), `docs/FILM_REFERENCE.md` (masaüstü referans).

## Bugünkü durum (WP 7.4 sonrası)

- Ritimcraw'ın kendi kodu **Apache-2.0** (`LICENSE`). APK'da ayrıca:
  - **OpenDRT 1.1.0 C++ portu — GPL-3.0-or-later** (`core/src/OpenDrt*.cpp`; Kotlin'de `engine/OpenDrtPacks.kt` aynı tablolar). Çağıranlar: `CubeExport`, GPU develop hattı (DRT varyantı), JNI köprüsü. NOTICE A5.
  - **Renk düğüm aritmetiği portu — kaynağı GPL-3.0-only** (`core/src/ColorModel.cpp`, kardeş projeden; tüm düğüm/grade yolu buna dayanır). NOTICE A6.
  - Geri kalan her şey izin verici (Apache-2.0, MIT, BSD-3-Clause, OFL-1.1, LLVM istisnalı Apache-2.0).
- **Film:** kod/arayüz (yükleyici `film/FilmPack*`, `FilmStage.cpp`, GPU geçişleri) Ritimcraw'ın kendi kodu; **film verisi hiçbir derlemede yok**. Kullanıcının içe aktardığı paketin lisansları manifestten Lisanslar ekranında ("Yüklü film paketleri") gösterilir. Upstream film referansı: kod **GPL-3.0**, profil/LUT verisi **CC BY-SA 4.0**; repoda yalnız kendi araçlarımız + hash'ler var.

Yani soru yalnız film için değil: **APK bugün zaten iki GPL kaynaklı port taşıyor.** Hangi yol seçilirse seçilsin A5/A6 için bir karar gerekir.

## Seçenekler

### (a) Tüm uygulama GPL-3.0

| | |
| --- | --- |
| Bugünkü koda etkisi | Port kodu değişmez. Proje lisansı Apache-2.0 → GPL-3.0(-or-later); A5 (or-later) ve A6 (only) ile tutarlı olması için **GPL-3.0-only** ya da A6 sahibinden "or later" izni gerekir. Apache-2.0 bileşenler GPL-3.0 ile birleştirilebilir sayılır (FSF görüşü; doğrulanması hukukçuya). |
| Film | Upstream GPL-3.0 film kodu da port edilebilir hâle gelir; veri (CC BY-SA 4.0) yine **ayrı paket** kalır (ShareAlike veriyi taşır, kodu değil). |
| Yapılacak iş | `LICENSE` değişimi + `NOTICE` başlığı; kaynak kodun **yayınlanması** (her dağıtılan APK için karşılık gelen kaynak + derleme betikleri — NDK/CMake dahil); Lisanslar ekranında uygulamanın kendi lisansı + GPL tam metninin cihazda erişilebilir olması (bugün metinler yalnız repoda `licenses/`); katkıcıların (varsa) onayı; mağaza dağıtım koşullarının kontrolü. |
| Maliyet | Düşük mühendislik, yüksek "açık kaynak olma" sonucu (kapalı kaynak/ticari lisanslama yolu kapanır). |

### (b) Apache-2.0 çekirdek + ayrı CC BY-SA film paketi

| | |
| --- | --- |
| Bugünkü koda etkisi | **A5 ve A6 APK'dan çıkmalı ya da temiz yazılmalı.** OpenDRT: (1) kamuya açık yayınlardan bağımsız yeniden yazım (port kaynağına bakmadan, belgelenmiş clean-room), ya da (2) izin verici lisanslı başka bir görüntü dönüşümüyle değiştirme (ör. mevcut AgX/ACES yolları), ya da (3) DRT'yi yalnız **masaüstünde bake edilmiş LUT** olarak dağıtma — LUT'un kendisinin GPL türev sayılıp sayılmadığı ayrı soru (hukukçu). Düğüm aritmetiği: kardeş projenin hak sahipleriyle Apache-2.0 izni ya da yeniden yazım. `engine/OpenDrtPacks.kt` sabitleri de aynı kapsamda. |
| Film | Ritimcraw'ın kendi film kodu Apache-2.0 kalır; veri ayrı **CC BY-SA 4.0 paket** (bugünkü `.rfp` modeli): atıf + lisans metni + değişiklik bilgisi pakette (manifest `licenses[].sha256` + `file`), uygulama içinde paket lisansları zaten gösteriliyor. GPL film **kodu** APK'ya port edilmez; yalnız masaüstü bake aracı olarak kalır (FILM_REFERENCE.md modeli). |
| Yapılacak iş | OpenDRT yerine geçecek yol + golden kare yeniden onayı (`docs/GOLDEN_FRAMES.md`); ColorModel izni/yeniden yazımı + mevcut proje/grade dosyalarının görsel eşdeğerlik testi; NOTICE A5/A6 ve test vektörlerinin (B4) kaldırılması; paket içinde CC BY-SA metninin taşındığının paket oluşturucuda zorunlu kılınması. |
| Maliyet | En yüksek mühendislik (renk hattının çekirdeği değişir, görsel sonuç kayabilir); dağıtım en esnek. |

### (c) Kendi ölçülen veriyle film

| | |
| --- | --- |
| Bugünkü koda etkisi | Film tarafında upstream veri/kod bağı kalkar: paket biçimi ve yükleyici aynen kullanılır, `manifest.source` kendi ölçüm kaydını, `licenses` Ritimcraw'ın seçtiği lisansı gösterir. **A5/A6 sorununu çözmez** — onlar için (a) ya da (b)'nin çekirdek kısmı yine seçilmeli. |
| Film | Paket isteğe bağlı olarak APK'ya bile gömülebilir (veri tamamen bizim). |
| Yapılacak iş | Ölçüm düzeneği (film taraması / kalibre hedefler), profil oluşturma ve doğrulama araçları (masaüstü referansın ölçüm girişi), stok adlarının/markaların kullanım kontrolü; mevcut desktop tier eşiklerinin yeni veriye uyarlanması. |
| Maliyet | En yüksek veri maliyeti ve süre; lisans açısından en sade film yolu. |

## Sahibe sorulacak tek soru (öneri metni)

"APK bugün GPL-3.0 kaynaklı iki port içeriyor (OpenDRT, renk düğüm aritmetiği). Hangisi: **(a)** tüm uygulamayı GPL-3.0 yap ve kaynağı yayınla; **(b)** Apache-2.0'da kal — bu iki portu yeniden yaz/değiştir, film verisi ayrı CC BY-SA paket; **(c)** film için kendi ölçümün (çekirdek için yine a veya b)?"

## Karardan bağımsız, zaten yapılmış olanlar (WP 7.4)

- `NOTICE` APK içeriğine göre yeniden düzenlendi (A: APK'da / B: yalnız repoda / C: film paketleri); Lisanslar ekranı A ile birebir (`LicensesNoticeConsistencyTest`).
- Lisans metinleri `licenses/` altında (GPL-3.0, MIT, BSD-3-Clause, OFL-1.1, LLVM istisnası).
- Lisanslar ekranında yüklü film paketlerinin lisans adları + kaynak (URL @ commit) gösterilir; paket yoksa bölüm gizli.

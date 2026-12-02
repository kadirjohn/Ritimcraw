# HLG/PQ teslimi — timeline export'u (WP 5.9)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` §2 D2/D4, WP 2.4 (teslim profili), §8 (Log/RAW'da HDR otomatik açılmaz — değişmedi). Önceki adımlar: `docs/PROJECT_GRADE.md` (tek çıkış), `docs/FILM_STAGE.md` (film = ekran kodlaması).

## 1. Ne değişti

Proje teslim profili (`TimelineOutput.hdr` + `transfer`: HLG = `rec2020/hlg/true`, PQ = `rec2020/pq/true`) artık export'u belirler (`HdrDelivery.of`). 709 SDR projeler **hiçbir yeni koda girmez** — kareler 5.9 öncesiyle bayt-eşit.

HLG/PQ projede:

* **Kodlayıcı:** kullanıcının MP4 ayarları üzerine aralık + HEVC + 10-bit zorlanır (`HdrDelivery.settingsFor`); planlayıcı library export'unun aynı kapısından geçer (`HevcProbeSource.fromFacts` → HLG/HDR10 gate). Plan HEVC **Main10** (PQ: Main10HDR10), **BT.2020 / sınırlı aralık / HLG (7) ya da ST2084 (6)**. PQ'da `KEY_HDR_STATIC_INFO` = mevcut varsayılan (P3-D65 mastering, 1000/0.005 nit; MaxCLL/MaxFALL 0 = bilinmiyor).
* **Piksel yolu 10-bit:** library'nin 10-bit yolu yalnız GPU encoder-surface'tir; timeline CPU yolu için yeni, küçük bir yol: proje aşaması 16-bit sinyal RGB döndürür (`nativeProjectStageHdr`) → `Yuv10` (BT.2020 NCL, sınırlı aralık, 4:2:0) → yazıcının **P010 tampon girişi** (`COLOR_FormatYUVP010`, `requestTenBitBufferInput` + `writeVideoFrame10`; örnek << 6, Image düzlem adımlarıyla). Warm-pool (surface biçimli) bu yolda kullanılmaz.
* **Proje aşaması her zaman çalışır** (`renderPlan(force = true)`): proje grade'i olmasa da klipler çalışma karesinde render edilir, tek çıkış kompozitten sonra.

## 2. Tek çıkış HDR modunda (karar)

Çıkışın sahibi PROJECT_GRADE §2 kuralıyla seçilir (proje çıkışı; yoksa klip çıkışları — farklıysa en çok kare kaplayan). Sonra teslim profiline göre HDR eşi:

| Seçilen çıkış | HDR teslimde |
| --- | --- |
| OpenDRT | aynı OpenDRT parametreleri, ekran = `Hlg1000` / `Pq1000` (library HDR export'unun aynı tablosu) |
| legacy (Rec.709 OETF) | **BT.2408 sahne-ışığı eşi**: sahne lineer × 0,265 (SDR beyaz = HLG %75), 709→2020, [0,1] kırpma, HLG OETF. PQ: aynı sahne ışığı → BT.2100 HLG referans OOTF (1000 nit, γ 1,2) → PQ (SDR beyaz = 203 nit). SDR beyazın ~3,8 katına kadar parlaklar korunur. |
| film (proje/klip filmi, 6.3–6.5) | baskı ekran-referanslı → **203 nit referans beyazına yerleştirme**: [0,1] kırpma, 709→2020, ×203 nit → PQ; HLG için ters 1000-nit OOTF + HLG OETF. Baskı SDR'de nasıl görünüyorsa HDR kapta öyle görünür (HDR genişlemesi yok). |

Böylece FILM_STAGE §4'teki "film varken SDR'ye düşülüyor" sınırı kalktı: dosya HDR'dir, film içeriği SDR aralığında kalır.

Altyazılar: burn-in çizimi siyah ve beyaz tuvale iki kez çalıştırılır (kanal başına kapsama + renk), renk 203 nit grafik beyazına yerleştirilip HDR sinyalin üstüne harmanlanır. Sınır: renk kanal başına eşlenir (709→2020 yok) — akromatik altyazı tam, doygun renk biraz daha doygun.

## 3. Desteklemeyen cihaz (karar)

* **Kuyruğa almadan önce** (`AppNav.onExportTimeline`): `HdrDelivery.deviceCanDeliver` planlayıcıyı aynı kapıyla çözer. 10-bit HEVC HDR çıkmıyorsa diyalog: "709 SDR olarak aktar" / "İptal". Onayda kuyruğa giden **anlık görüntünün** teslimi SDR'dir (proje kendi HLG/PQ teslimini korur).
* **Export sırasında** plan HDR'yi 10-bit olarak teslim etmiyorsa (araya giren değişiklik, kodlayıcı reddi sonrası düzeltme) iş **açık mesajla başarısız** olur — asla sessiz SDR dosya ya da yanlış etiketli 8-bit dosya.

## 4. Değişmeyenler

* Önizleme SDR ekran (bu WP'de değişmedi); ayar/oluşturma sheet'indeki not güncellendi ("export bu HDR biçiminde 10-bit HEVC yazar; önizleme SDR kalır").
* Log/MCRAW kaynakta HDR otomatik açılmaz (2.4 öneri kuralı dokunulmadı).

## 5. Testler

`HdrDeliveryExportTest` (HLG projede plan HEVC Main10 + BT.2020/HLG/sınırlı + P010 biçimi, aşama HLG ile kare başına bir kez, kareler 10-bit; SDR projede HDR yolu hiç çağrılmaz; PQ + 10-bit kodlayıcısız cihaz = açık hata). `test_film_stage`: SDR beyazı → HLG 0,75 / PQ 203 nit (sahne ve ekran eşi). SDR bayt-eşitliği mevcut timeline export testleriyle korunur.

## 6. Cihazda bakılacaklar (HDR çıktı DOĞRULANMADI)

1. HLG projeli export: `mediainfo`/`ffprobe` → HEVC Main10, `yuv420p10le`, `bt2020nc / arib-std-b67 / tv`. HDR destekli oynatıcıda (Google Fotoğraflar, VLC HDR) parlaklar SDR'den parlak, ten tonları SDR export'uyla aynı seviyede.
2. PQ projeli export: `smpte2084`, mastering display metadata mevcut; HDR ekranda referans beyaz ~203 nit.
3. P010 giriş düzeni: renkler kaymamış, yeşil/mor ton yok (kodlayıcı Image düzlemleri vs. ham tampon yolu — log'da hangisi).
4. Filmli proje HLG/PQ: görünüm SDR export'uyla aynı, soluk değil.
5. Altyazılı HDR export: altyazı beyazı aşırı parlak değil (203 nit), kenarlar düzgün.
6. Desteklemeyen cihazda (ya da 10-bit HEVC'siz): diyalog çıkıyor; "709 SDR" seçilince dosya SDR, proje teslimi HLG/PQ kalıyor.
7. 4K HDR export süresi (Kotlin `Yuv10` + P010 kopyası kare başına ek iş).

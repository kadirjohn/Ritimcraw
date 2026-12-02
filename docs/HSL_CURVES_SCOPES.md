# HSL eğrileri + waveform / vektörskop (WP 5.8)

Plan §8 Q5: ek renk araçları = süpervizör seçimi. Önceki adımlar: `GRADE_EDITOR_COMPONENTS.md` (5.4), `LIGHT_MODE.md` (5.5), `PREVIEW_COLOR.md` (5.3), `GOLDEN_FRAMES.md`.

## 1. HSL eğrileri (düğüm başına)

Dört eğri: **Ton–Ton**, **Ton–Doygunluk**, **Ton–Parlaklık**, **Parlaklık–Doygunluk**. Kontrol noktaları (x, y) 0..1; **y = 0.5 nötr çizgi**. Boş eğri (varsayılan) ve tüm noktaları 0.5'te olan eğri kimliktir. Ton eksenleri **dairesel** (spline 1.0 → 0.0 sarar); Parlaklık ekseni kıskaçlı (uçlarda düz). Enterpolasyon: Catmull-Rom teğetli kübik Hermite, sonuç 0..1'e kıskaçlı.

| Katman | Dosya | Not |
| --- | --- | --- |
| Model | `data/grade2/ClipGradeV2.kt` — `HslCurveV2`, `HslCurveKind`, `GradeNodeV2.hueHue/hueSat/hueLum/lumSat` | D17: eksik anahtar = nötr. Anahtar **yalnız nokta varsa** yazılır → 5.8 öncesi kayıtlar bayt-eşit. Kütüphane/timeline snapshot'ı, kopyala/yapıştır `ClipGradeV2` üzerinden otomatik taşır. |
| Nötr kapısı | `engine/GradeV2Usage.isNeutralV2` | yalnız HSL taşıyan düğüm artık "canlı". |
| Tel | `engine/NodeChainWire.kt` ↔ `cpp/gles/NodeChainWire.h` | Aynı eğri bloğu: maske bitleri Y=1 R=2 G=4 B=8 + **HueHue=16 HueSat=32 HueLum=64 LumSat=128**; HSL kanalı ≥ 1 nokta. Nötr eğri atlanır → HSL'siz zincirin teli **bayt-eşit**; `chainHash` tel üzerinden hesaplandığı için önbellek anahtarları (GPU revizyonu, önizleme `colorKey`) HSL'i otomatik içerir. |
| Değerlendirici | `core/include/rawedit/ColorModel.h`, `core/src/ColorModel.cpp` | `HslCurve`, `hslCurveTable`, `applyHslDi`; `compileNode` 4×256 tablo + maske üretir. |

**Sıra kararı:** düğümün DI çalışma uzayında **RGB/luma eğrilerinden SONRA, düğüm LUT'u ve mix'ten ÖNCE**. Dört eğri aynı HSL-öncesi pikselden okur (ton, kroma, luma bir kez ölçülür) → kendi aralarında sıra bağımsız.

**Matematik** (gri ekseni etrafında karşıt düzlem, ortalama m = (r+g+b)/3 korunur): a = r − (g+b)/2, b = √3/2·(g−b); ton = atan2(b, a) (kırmızı 0, sarı 1/6, yeşil 1/3, camgöbeği 1/2, mavi 2/3, eflatun 5/6); kroma ρ = |(a,b)|; luma Y = Rec.709 ağırlıkları, 0..1 kıskaçlı.
- Ton–Ton: (a,b) döndürülür, (y − 0.5) × 0.5 tur → ±90°.
- Ton–Doy, Parl–Doy: (a,b) × 2y (0 = gri, 0.5 = aynen, 1 = 2×).
- Ton–Parl: m += (y − 0.5) × 0.3 × min(1, ρ / 0.1) → ±0.15 DI kodu (~±2 stop); griler (tonu tanımsız) kıpırdamaz.

**GPU:** NODES shader'ında HSL kolu **yok** (GLES shader dosyaları bu WP'de dokunulmadı — W6.4 paralel). `jni_bridge.cpp`'deki iki GPU zincir kapısı (`nativePreviewSessionSetColorModelChain`, `nativeDevelopSessionSetColorModelChain`) HSL taşıyan zinciri `gles::nodeChainNeedsCpu` ile **reddeder**; mevcut dürüst geri dönüş devreye girer (kütüphane önizlemesi o kare için CPU kolu, export CPU develop + tek satır log). Sonuç: önizleme = export, HSL'li grade'de GPU hızı yok. HSL GPU kolu ileride: atlas'a 4 satır + shader bloğu.

## 2. UI

`ColorPanel → Nodes → Curves` sayfası (`ui/editor/NodeCurvesPage.kt`; kütüphane editörü ve timeline Light **aynı** `NodesBody`). Yeni sekme yok: üstte **tek eğri türü seçici** — `Luma | RGB | T/T | T/D | T/P | P/D` (EN: `H/H H/S H/L L/S`); RGB seçiliyken yalnızca o türün R/G/B kanal satırı görünür; HSL seçiliyken altında tam ad. Tek eğri editörü: sürükleme noktayı taşır / boş yerde nokta ekler, noktaya çift dokunuş siler, boş yere çift dokunuş ve sıfırla düğmesi eğriyi sıfırlar. Ton eğrilerinde arka planda soluk gökkuşağı + altta tam renkli şerit; Parl–Doy'da siyah→beyaz şerit; yatay nötr çizgi. HSL eğrisi başına en çok 16 nokta (tel 64'e kadar kabul eder). Düzenleme `edit(node)` → mevcut düğüm geri al yolu (sürükleme tek adım). Mantık saf: `ui/editor/HslCurveOps.kt` (tablosu core'un `hslCurveTable`'ının adım adım aynası).

`GradePanelFingerprintTest` değişmedi (Curves sayfası parmak izi kapsamı dışında; test yeşil).

## 3. Scope'lar

Hesap saf Kotlin, çizim Compose Canvas; kaynak = yayımlanmış önizleme karesi (`PreviewFrame.argb`, ekran kodlu).

- **Vektörskop** (`ui/editor/Vectorscope.kt`): BT.709 Y'CbCr (Cb = (B'−Y')/1.8556, Cr = (R'−Y')/1.5748), 128×128 yoğunluk ızgarası, en çok 16 384 örnek (düzenli ızgara), `Vectorscope.Buffers` yeniden kullanılır → hesapta **kare başına tahsis yok**; çizim tek bir yeniden kullanılan 128² bitmap'e `setPixels`. Graticule: %75 R/Y/G/C/B/M hedef kutuları + ten çizgisi (123°).
- **Waveform** (luma + RGB parade): kütüphane şeridinin mevcut `WaveformScope` / `WaveformGraph`'ı (düşük örnekleme kademesi).
- **Timeline Light** (`ui/timeline/TimelineScopeOverlay.kt`): önizlemenin **sol üst** köşesinde aç/kapa düğmesi; açıkken 168 dp'lik küçük katman, içinde tek seçici `Luma | Parade | Vektör`. **Varsayılan kapalı**; açık/kapalı ve içerik `SharedPreferences`'ta (`ritimcraw_scopes`) hatırlanır. Kapalıyken iş yok; açıkken `Dispatchers.Default`'ta, en fazla 100 ms'de bir. Edit modunda ve Frame sekmesinde gösterilmez. `TimelineScreen.kt`'e yalnız bu bağlama eklendi.
- **Kütüphane editörü:** mevcut köşe scope düğmesi + şerit/mini korunur; içerik seçicisine üçüncü seçenek **Vectorscope** eklendi (Histogram | Waveform | Vectorscope; şerit yüksekliği sabit).

## 4. Testler

- Masaüstü: `test_golden_frames` → `golden (e5)` — nötr (0.5 çizgisi) HSL eğrileri **bit-eşit**; dört eğrinin canlı olduğu **tek yeni golden** `nodes_hsl_curves.golden`. Mevcut golden'ların hiçbiri değişmedi. `test_node_chain_wire` → HSL maske bitlerinin çözümü + `nodeChainNeedsCpu` + 256 maskesinin reddi.
- JVM: `HslCurvesWireTest` (nötr = kayıt ve tel bayt-eşit; canlı HSL kayıt gidiş-dönüşü + tel maskesi), `VectorscopeTest` (gri merkez, %75 kırmızı hedef, tampon temizliği).

## 5. Cihazda bakılacaklar (görsel doğrulanmadı — cihaz yok)

1. Curves sayfası: 6'lı seçici 360 dp'de sığıyor mu, etiketler okunuyor mu; gökkuşağı şeridi tonlarla hizalı mı (kırmızı solda/sağda).
2. Ton–Ton / Ton–Doy / Ton–Parl / Parl–Doy sürüklemesi önizlemede beklenen yönde mi; sürükleme tek geri al adımı mı.
3. HSL'li grade: kütüphane GPU önizlemesi CPU koluna düşünce akıcılık; export logunda tek "chain fallback" satırı; önizleme ≈ export.
4. Light köşe scope'u: aç/kapa, uygulama yeniden açılınca tercih korunuyor mu, zoom-fit düğmesiyle çakışma yok; oynatmada kare düşmesi.
5. Vektörskop: %75 renk çubuğu karesinde izler kutulara oturuyor mu; ten tonu çizgiye yakın mı.

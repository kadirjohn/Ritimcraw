# Ortak renk düzenleyici bileşenleri — `ui/editor/grade`

WP 5.4 (Faz 5, `docs/TIMELINE_REFRESH_PLAN.md`). Kütüphane klip editörünün
Light / Color / Detail / Frame panel içerikleri `ClipEditorScreen.kt` içinden
**durumsuz, yeniden kullanılabilir** Compose bileşenlerine çıkarıldı; hepsi
tek bir `GradeEditorState` üzerinden okur ve yazar. Ritimcraw'ın timeline
**Light** modu (WP 5.5) aynı bileşenleri gömecek; ayrı bir renk penceresi
yoktur.

Bu WP yalnız refactor'dır: kütüphane davranışı, görünümü ve metinleri
değişmedi. Grade modeli, serileştirme, GPU/C++ ve önizleme render çağrıları
dokunulmadı (golden kareler etkilenmez). Çalışma renk uzayı DWG/DI olarak
kalır (D2).

## Dosyalar

| Dosya | İçerik |
|---|---|
| `GradeEditorState.kt` | `GradeScope`, `GradeEditorCapabilities`, `GradeEditorState` arayüzü |
| `LibraryClipGradeEditorState.kt` | Kütüphane klibi uygulaması (ekranın mevcut düzenleme hattına ince adaptör) |
| `LightPanel.kt` | `LightPanel` — pozlama / ışıklar / siyah-beyaz nokta / gölge / orta ton / kontrast |
| `ColorPanel.kt` | `ColorPanel` (alt sekme yönlendirici), `ColorSubTabRow`, Balance ve Look gövdeleri, `LutRow` |
| `ColorWheelSection.kt` | Wheels alt sekmesi: 3 bantlı renk tekerleği + split tone |
| `DetailPanel.kt` | `DetailPanel` — gürültü azaltma (uzaysal + temporal) ve doku |
| `FramePanel.kt` | `FramePanel` (alt sekme yönlendirici), `FrameSubTabRow`, Crop ve Stabilize gövdeleri |
| `GradePanelRows.kt` | `RawToggleRow` (paneller arası ortak anahtar satırı) |

Nodes alt sekmesinin gövdesi (`NodesBody` → tekerlekler lift/gamma/gain/offset,
eğriler, kontrast/pivot/doygunluk/ton, LUT, mix, Output kartı) zaten ayrı
dosyalardaydı (`ui/editor/Node*.kt`); `ColorPanel` onu durumdan besler.

### Herkese açık bileşenler

```kotlin
@Composable fun LightPanel(state: GradeEditorState, modifier: Modifier = Modifier)
@Composable fun DetailPanel(state: GradeEditorState, modifier: Modifier = Modifier)
@Composable fun ColorPanel(
    state: GradeEditorState, subTab: Int, modifier: Modifier = Modifier,
    lutEntries, lutImportError, onImportLut, onRemoveLut, onEditLut,   // LUT kütüphanesi servisi
    cubeExportGrid, cubeExportState, cubeClipName, onCubeGridSelect, onCubeExport, // .cube dışa aktarma
    lutThumbState,                                                     // LUT küçük resim önbelleği
)
@Composable fun FramePanel(
    state: GradeEditorState, subTab: Int,
    gyroAttached, gyroSync, stabZoom, syncRefine, onSyncRefineChange, gyroName,
    containerFocalMm, gyroImportError, onAttachGyro, onRemoveGyro,      // gyro günlüğü
    cropFrameW, cropFrameH, modifier: Modifier = Modifier, onRotate,   // kadraj gerçekleri
    sourcePath, stabEngineEnabled, stabStatus, stabReadout,
    onStabAnalyze, onStabCancel, onStabReanalyze,                      // görüntü stabilizasyon motoru
)
@Composable fun ColorSubTabRow(subTab: Int, showColorTools: Boolean, onSubTabChange: (Int) -> Unit)
@Composable fun FrameSubTabRow(subTab: Int, showStabilization: Boolean, onSubTabChange: (Int) -> Unit)
```

Grade ile ilgili her şey `state`'ten gelir. Kalan parametreler grade durumu
değildir: sahibin LUT kütüphanesi, `.cube` dışa aktarma, gyro günlüğü, klibin
kadraj boyutları, döndürme (MediaSource durumu — geri al geçmişine girmez) ve
stabilizasyon analiz motoru. Alt sekme seçimi (`subTab`) bir UI seçimidir;
sahibi saklar ve sabit sekme satırına (`ColorSubTabRow` / `FrameSubTabRow`)
aynı değeri verir.

Sekme kabuğu, sabit alt sekme satırı yuvası, alt araç çubuğu ve önizleme
yüzeyi `ClipEditorScreen`'de kaldı.

## `GradeEditorState` sözleşmesi

```kotlin
interface GradeEditorState {
    val scope: GradeScope
    val capabilities: GradeEditorCapabilities
    val grade: GradeK                    // düz grade görünümü
    val nodes: List<GradeNodeV2>         // ClipGradeV2.nodes
    val output: OutputTransformV2        // ClipGradeV2.output
    val selectedNode: Int                // < 0 = Output çipi açık
    fun previewGrade(grade: GradeK)      // sürekli jestin bir karesi
    fun setDragActive(active: Boolean)   // jest kenarı; false = açık adımı kapat
    fun commitGrade(grade: GradeK)       // ayrık düzenleme
    fun resetGrade(grade: GradeK) = commitGrade(grade) // çift dokunuş sıfırlama
    fun selectNode(index: Int)
    fun editNodes(nodes: List<GradeNodeV2>)
    fun editOutput(output: OutputTransformV2)
}
```

**Geri al kayıt noktaları** (her uygulama korur):

| Yol | Kullananlar | Geri al |
|---|---|---|
| `previewGrade` | tüm kaydırıcılar, renk tekerleği sürüklemesi, kırpma dikdörtgeni, düzeltme | `setDragActive(true)` … `false` arası kareler **tek adım** |
| `setDragActive(false)` | jest sonu (dokunma = sıfır uzunlukta sürükleme) | açık adımı kapatır; sonraki jest yeni adım |
| `commitGrade` | anahtarlar (As Shot, Recovery, CFA, Temporal NR, stabilizasyon), ton eşleme / AgX, LUT seçimi, en-boy oranı, grup sıfırlama | her biri **kendi adımı**, tam kademede hemen oturur |
| `resetGrade` | kaydırıcı çift dokunuş sıfırlaması | ayrık adım (kütüphanede `commitGrade` ile aynı) |
| `editNodes` / `editOutput` | Nodes gövdesi, Output kartı | değer düzenlemeleri birleşir, yapısal düzenlemeler ayrık |

Panel bileşenleri bu yolları en başta bir kez bağlar
(`val onChange: (GradeK) -> Unit = state::previewGrade` …); gövde kodu eski
parametre adlarıyla aynen okur. Bağlar `GradeEditRoutingTest` içinde
kaynak düzeyinde sabitlenmiştir.

### Kapsamlar — `GradeScope`

| Kapsam | Uygulama | Not |
|---|---|---|
| `LibraryClip(sourceId)` | **`LibraryClipGradeEditorState`** (gerçek) | Kütüphane editörü |
| `TimelineClip(projectId, clipId)` | yalnız tip + test sahtesi | WP 5.1 doldurur |
| `Project(projectId)` | yalnız tip + test sahtesi | WP 5.2 doldurur |

### Yetenek bayrakları — `GradeEditorCapabilities`

| Bayrak | Kütüphane kararı (`EditorPreviewLogic`) | Proje |
|---|---|---|
| `rawStageToggles` | `showRawStageToggles` (MCRAW) | false |
| `colorTools` (Wheels alt sekmesi) | `showColorTools` (MCRAW) | false |
| `temporalNr` | `showTemporalNr` (MCRAW) | false |
| `stabilization` | `showStabilization` | false |
| `frameTab` (kırpma / döndürme / stabilizasyon) | true | **false** |

`forClip(path)` kütüphanenin önceki kararlarını birebir üretir (test edilir).
`forProject()` yalnız her klip türünde çalışan araçları bırakır; Frame sekmesi
yoktur. Yardımcılar: `visibleTabs`, `visibleColorSubTabs`, `visibleFrameSubTabs`.

## Kütüphane uygulaması

`ClipEditorScreen` panel bölgesinde her kompozisyonda bir
`LibraryClipGradeEditorState` kurar (durum okumaları eski çağrı noktalarıyla aynı
yeniden-kompozisyon kapsamında kalsın diye `panelRegion` içinde). Adaptör
durum tutmaz ve render etmez; her yolu eskiden satır içi lambdaların gittiği
yere iletir:

- `previewGrade` → `applyGradeEdit(g, GradeHistory.SLIDER_GESTURE)`
- `setDragActive` → `SliderTiers` sürükleme olayı; `false` iken ardından `gradeHistory.settle()`
- `commitGrade` / `resetGrade` → `applyGradeEdit(g)` (null neden)
- `selectNode` / `editNodes` / `editOutput` → ekranın düğüm seçimi, `applyNodesEdit`, `applyOutputEdit`

Kalıcılık, render pompası ve geçmiş ekranda kaldı.

## Bilinen boşluk (korunan davranış)

**Frame sekmesinde kontrol başına çift dokunuş sıfırlaması etkisizdir.**
WP 5.4 öncesinde kütüphane editörü Frame paneline `onReset` geçirmiyordu;
kırpma / düzeltme / stabilizasyon kaydırıcılarının kendi çift dokunuş
sıfırlaması varsayılan boş lambdaya düşüyordu (başparmak çift dokunuşu "tüm
kaydırıcıları sıfırla" ve grup Sıfırla düğmesi etkilenmez). Refactor
davranış-nötr olduğu için `FramePanel` bunu açıkça `val onReset = {}` olarak
korur. Düzeltmek tek satırdır (`state::resetGrade`) ve ayrı bir karar /
WP olarak bırakıldı.

## Regresyon güvenliği

- `GradePanelFingerprintTest` — panel ailesindeki her büyük harfli çağrının
  (GradeSlider, RawToggleRow, Text, Tab, Column …) normalize edilmiş argüman
  listesi + değişmeden taşınan yardımcı gövdelerin SHA-256'sı
  (`src/test/resources/grade/grade_panel_fingerprint.txt`). Etiket kaynağı,
  değer okuması, `valueRange`, adım, okuma biçimi, `onChange` eşlemesi,
  sıfırlama eşlemesi, rota, modifier zinciri ve tema tokenları sabitlenir.
  Altın dosya refactor **öncesi** ağaçtan üretildi ve orada geçti; her taşıma
  adımından sonra değişmeden geçti. Bilinçli bir panel değişikliği altını
  yeniden üretir (başarısız koşu gerçek parmak izini
  `app/build/test-fingerprints/` altına yazar).
- `GradeEditRoutingTest` — eski çağrı noktası lambdalarının geçmiş etkisinin
  birebir dökümüyle senaryolar (tek sürükleme = tek adım, ayrık yollar,
  sıfırlama, açık jest içinde anahtar); aynı senaryolar
  `LibraryClipGradeEditorState` üzerinden aynı geri al izini verir; panel
  bağları kaynakta sabitlenir.
- `GradeEditorStateTest` — yetenekler ↔ `EditorPreviewLogic`, kapsam tipleri,
  TimelineClip / Project için sahte uygulama.

## Bağlama notları

- **WP 5.1 (klip renk snapshot'ı):** `GradeEditorState`'i `TimelineClip`
  kapsamında, klibin `ClipGradeV2` snapshot'ını okuyup yazan bir
  `TimelineClipGradeEditorState` ile uygula; yetenekler
  `GradeEditorCapabilities.forClip(klibin SourcePath'i)`. Geri al tablosundaki
  nedenleri (jest kareleri birleşir, ayrıklar ayrı adım) kendi geçmişinde koru.
- **WP 5.2 (proje grade'i):** `Project` kapsamı, `forProject()` yetenekleri;
  Frame sekmesini `capabilities.visibleTabs` ile gizle. Kaynağa özgü araçları
  açmak isterse bayrakları orada genişlet.
- **WP 5.5 (Light penceresi):** sekme kabuğunu (Light/Color/Detail/Frame +
  `ColorSubTabRow` / `FrameSubTabRow`) timeline'da kur, içeriği bu
  bileşenlerle doldur, Klip / Proje seçicisi hangi `GradeEditorState`'in
  verileceğini seçer. Bileşenler `LocalSliderResetActions`'ı okur; kabuk onu
  sağlamalıdır (kütüphane editörü sağlar). Kırpma için `cropFrameW/H` klibin
  kırpılmamış etkin boyutlarıdır.

## Doğrulanmayanlar

Cihaz ve ekran görüntüsü yok: **görsel olarak doğrulanmadı — cihaz kabul
turunda.** Görsel eşdeğerlik kod düzeyinde korundu: aynı modifier zincirleri,
aynı tokenlar ve metinler (parmak izi testi). Bilinen tek yapısal fark:
`NodesBody` ve `StabilizeImageEngineBody` artık varsayılanı `Modifier` olan bir
`modifier` parametresi alır (kütüphanede kimlik).

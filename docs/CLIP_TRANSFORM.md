# Klip dönüşümü ve proje kanvası (WP 3.3) + render grafiği sözleşmesi (WP 3.5)

Amaç: her klibin kaynak karesini **proje kanvasına** (TimelineOutput'un
çift sayıya yuvarlanmış genişlik × yüksekliği) parametrik bir dönüşümle
yerleştirmek; önizleme ve export **aynı yerleşimi** kullanır. TL-P1 bulgusu
(önizleme ham kaynak karesini `ContentScale.Fit` ile gösteriyordu, export ise
merkezden kırpıyordu — çıktı kırpması önizlemede görünmüyordu) bununla kapanır.

Plan: `TIMELINE_REFRESH_PLAN.md` Faz 3 WP 3.3 / 3.5, araştırma §K
(`TIMELINE_REFRESH_RESEARCH.md`), şema yer tutucusu `TIMELINE_SCHEMA_V2.md`
(`clip.transform`).

## Dosyalar

| Dosya | Rol |
| --- | --- |
| `data/timeline/ClipTransform.kt` | Model (`ClipTransform`, `SourceOrientation` = D4, `NormRect`, `NormPoint`) + tel biçimi `ClipTransformWire` |
| `data/timeline/TransformMath.kt` | **Tek geometri fonksiyonu** `TransformMath.place` → `CanvasPlacement` (matris + kırpma dikdörtgeni); `Affine2D`, `CanvasSize`, `toCustom` |
| `data/timeline/CanvasCompositor.kt` | CPU örnekleyici (RGB888): export'un varsayılan-dışı dönüşüm yolu; GL geçişinin referans ikizi |
| `data/timeline/RenderGraph.kt` | WP 3.5 render aşamaları sözleşmesi (`RenderGraph`, `RenderStage`, `StageFrame`) |
| `engine/GlesShaderSources.kt` `CANVAS_TRANSFORM` | Aynı yerleşimin GLSL ikizi (+ `GlesShaderValidator.Kind.CANVAS_TRANSFORM` sözleşmesi) — **henüz bağlı değil** |
| `export/TimelineMp4Exporter.kt` | Klip başına yerleşim; varsayılan → eski byte-exact döndür+doldur yolu, diğerleri → `CanvasCompositor`; render grafiği çağrıları |
| `data/timeline/TimelinePreviewPlan.kt` | Önizleme planı export planının kanvas boyutunu ve çözülmüş dönüşümleri taşır |
| `ui/timeline/ProjectCanvasPreview.kt` | Önizleme: proje en-boy oranında kutu, klip aynı yerleşimle çizilir |

## Model

```
ClipTransform(
  mode              FIT | FILL | CUSTOM          (varsayılan FILL — aşağıda "Eski projeler")
  sourceOrientation SourceOrientation?           null = kaynağın metadata'sı; değer = metadata'nın YERİNE geçer
  crop              NormRect (x, y, w, h)         dik (upright) kaynağın normalize dikdörtgeni; FULL = kırpma yok
  anchor            NormPoint                     CUSTOM: kırpılmış içerikte pivot (0.5,0.5 = merkez)
  position          NormPoint                     CUSTOM: pivotun kanvas merkezinden ofseti, kanvas genişlik/yükseklik biriminde
  scale             Double                        CUSTOM: kırpılmış içeriğin FIT ölçeğine göre zoom (1.0 = fit)
  rotationDeg       Double                        serbest döndürme, ekranda saat yönü, pivot etrafında; (-180, 180]
  flipX / flipY     Boolean                       pivot etrafında ayna
)
```

`SourceOrientation(quarterTurns 0..3, mirror)`: 8 kayıpsız yön (D4 grubu).
Önce isteğe bağlı yatay ayna, sonra saat yönünde çeyrek turlar; merkezli piksel
koordinatlarında tamsayı matris `R^k · M^m` (`R = [[0,-1],[1,0]]`,
`M = [[-1,0],[0,1]]`). `then` / `inverse` kapalıdır (testle kilitli).

Değerler **her zaman** `sanitized()` üzerinden kullanılır: NaN/sonsuz → varsayılan,
kırpma [0,1] içine ve en az %1, ölçek [0.01, 100], açı (-180, 180]. Bozuk/el
ile düzenlenmiş dosya tekil matris üretemez.

## İşlem sırası ve matris sözleşmesi

Koordinatlar **sürekli piksel** koordinatlarıdır: y aşağı, piksel `i` `[i, i+1)`
aralığını kaplar, merkezi `i + 0.5`. Ölçekten bağımsızdır: aynı dönüşüm her
kanvas çözünürlüğünde aynı resmi çerçeveler (testle kilitli).

İleri eşleme (tampon pikseli → kanvas pikseli), sırayla:

1. **Kalan yön** (aşağıda "Çift yön koruması"): tampon merkezi etrafında D4
   matrisi → dik (upright) kare `uw × uh`.
2. **Kırpma:** `crop` dik karede `(cx, cy, cw, ch)` piksel dikdörtgenine açılır.
3. **Pivot başa:** `-(cx + anchor.x·cw, cy + anchor.y·ch)` (FIT/FILL'de anchor = merkez).
4. **Ayna:** `diag(flipX ? -1 : 1, flipY ? -1 : 1)`.
5. **Ölçek:** `s` (aşağıda).
6. **Döndürme:** `[[cos, -sin], [sin, cos]]` (y aşağı → ekranda saat yönü).
7. **Kanvasa:** `+((0.5 + position.x)·W, (0.5 + position.y)·H)` (FIT/FILL'de position = 0).

Sonuç `CanvasPlacement`:

- `sourceToCanvas` — yukarıdaki bileşke (`Affine2D`, 3×3 satır-öncelikli `[[a,b,c],[d,e,f],[0,0,1]]`).
  Önizleme bunu platform `Matrix`'ine verir.
- `canvasToSource` — tersi: **ters örnekleme** haritası. CPU örnekleyici ve GL
  geçişi kanvas pikselinin merkezini `(x+0.5, y+0.5)` bununla tampona eşler.
  GL'ye `Affine2D.toRowMajor3x3` ile `glUniformMatrix3fv(..., transpose=GL_TRUE, ...)`
  (WARP / `uCam2rgb` deyimi).
- `sourceClip` — kırpma dikdörtgeni **tampon** pikselinde (D4 eksen hizalı kalır).
  Dışına düşen örnek **siyah**; içeride bilinear, kırpmanın kendi piksel
  aralığına kenetli (kırpılmış pikseller kenardan sızmaz — testle kilitli).
- `remaining`, `effective`, `legacyFill` (aşağıda).

## Ölçek kuralları (FIT / FILL / CUSTOM)

Kırpılmış içerik `w × h`, kanvas `W × H`, açı θ (`c = |cos θ|`, `s = |sin θ|`):

| Mod | Ölçek | Anlamı |
| --- | --- | --- |
| FIT | `min(W / (w·c + h·s), H / (w·s + h·c))` | döndürülmüş içeriğin sınırlayıcı kutusu kanvasa sığar; boşluk siyah (letterbox/pillarbox) |
| FILL | `max((W·c + H·s) / w, (W·s + H·c) / h)` | döndürülmüş içerik kanvasın tamamını örter; taşan kırpılır |
| CUSTOM | `fit(w, h, θ=0) · scale` | kullanıcı zoom'u, döndürmeden bağımsız |

θ = 0'da FIT = `min(W/w, H/h)`, FILL = `max(W/w, H/h)` (= `RgbScale.aspectFill`'in
örtme ölçeği). Çeyrek turlarda cos/sin tam 0/1'dir (gürültüsüz min/max).

**FIT/FILL tamamen otomatiktir:** `anchor`, `position`, `scale` yok sayılır;
yerleşim her render'da o anki kanvastan hesaplanır, dolayısıyla proje kadrajı
(en-boy veya çözünürlük) değişince **yeniden hesap kendiliğinden** olur.

**CUSTOM ve en-boy değişimi (göreli korunma kuralı):**

- pivot, kanvasın **aynı göreli noktasında** kalır (`position` kanvasa normalize);
- içerik, yeni kanvasın FIT ölçeğine göre **aynı oranda** kalır (`scale` fit'e göre);
- açı, ayna, kırpma değişmez.

`TransformMath.toCustom(t, frame, W, H)`: FIT/FILL'i **aynı yerleşimi veren**
CUSTOM'a çevirir (`anchor = merkez`, `position = 0`, `scale = taban/fit`).
WP 3.4 Frame modu ilk pan/pinch'te buna geçer, resim zıplamaz (testle kilitli).

## Çift yön koruması

Kaynak yönü **yalnız bir kez** uygulanır. `TransformMath.place` bir
`SourceFrame(width, height, applied, metadata)` alır:

- `metadata` — kaynağın kendi etiketi (MCRAW ekran kodu / sensorOrientation,
  encoded `KEY_ROTATION`; ayna yok);
- `applied` — çözücünün piksellere **zaten** uyguladığı yön;
- `effective = sourceOrientation ?: metadata` (kullanıcı geçersiz kılması
  metadata'nın **yerine** geçer, **üstüne eklenmez**);
- `remaining = applied⁻¹ ∘ effective` — yalnız bu kalan kısım matrise girer.

| Yürütücü | Tampon | `applied` |
| --- | --- | --- |
| Export (`Mp4Session.renderFrame`) | kodlanmış yön (sensör yönlü) | `IDENTITY` |
| Önizleme (`EditorPreviewSession.render/renderCached`) | konteyner-dik (develop döndürür) | `metadata` |

Böylece aynı 90°-etiketli kaynak iki yoldan da aynı resmi gösterir; önizleme
tamponu ikinci kez döndürülmez (testle kilitli: `double_orientation_guard_*`,
`override_replaces_the_metadata_*`). `TimelineOutput.orientationDeg` bu WP'de de
**uygulanmaz** (v1 sınırı korunur; bütün timeline'ı döndürmek sonraki iş).

## Eski projeler görsel olarak DEĞİŞMEZ

**Karar (brif sapması, bildirilir):** brif "eksik → varsayılan FIT = bugünkü
görünüm" diyordu; kodda bugünkü **export** görünümü FIT değil
**FILL**'dir (`RotationState.rotateRgb888` + `RgbScale.aspectFill` — merkezden
kırpan örtme). "Eski projeler görsel olarak değişmez" şartı bu yüzden
varsayılanı **FILL** yapar: eksik `transform` → `ClipTransform.DEFAULT` = FILL.
(Önizlemenin eski `ContentScale.Fit` görünümü zaten TL-P1 hatasıydı; artık
export'la aynı.) Yeni eklenen klipler de şimdilik aynı varsayılanı alır; yeni
klip için FIT varsayılanı (araştırma §K) WP 3.4'ün kararıdır.

Kanıtlar (host testleri):

- `TransformMathTest.default_transform_maps_every_pixel_like_rgbscale_aspect_fill` —
  varsayılan yerleşimin her çıkış pikseli için örnek noktası, `aspectFill`'in
  formülüyle 1e-9 içinde aynı;
- `TransformMathTest.default_transform_with_a_rotated_container_matches_rotate_then_fill`,
  `rotation_tag_90_matches_rotation_state_for_all_quarter_turns` — 0/90/180/270
  etiketlerinde `rotateRgb888` permütasyonu ile aynı piksel;
- `TimelineMp4ExporterTest.legacy_project_and_explicit_default_transform_export_byte_identically` —
  alansız klip ile açık varsayılan dönüşümlü klip **aynı eski yoldan** geçer
  ve **bayt-bayt aynı** kareleri yazar; kareler `rotate(90) + aspectFill`'in
  I420'sidir;
- `ClipTransformTest.a_legacy_project_without_transform_stays_without_it` —
  eski dosya okunup yazılınca `transform` alanı **eklenmez**.

Mekanizma: `CanvasPlacement.legacyFill` (FILL + yön metadata'dan + kırpma/açı/ayna
yok + `applied = IDENTITY`) doğruysa exporter eski `RgbRotateScale` dikişini
(native ikiz, `RgbScale` yedeği) **değiştirmeden** çağırır. Genel örnekleyici de
varsayılan dönüşümde eski çiftle en çok 1 LSB farkla (%98+ tam) örtüşür
(`CanvasCompositorTest.default_transform_through_the_compositor_matches_the_legacy_pair`).

## Tel biçimi (`clip.transform`)

```json
"transform": { "v": 1, "mode": "fit" | "fill" | "custom",
               "orient": { "turns": 0..3, "mirror": false },
               "crop": [x, y, w, h], "anchor": [x, y], "pos": [x, y],
               "scale": 1.0, "rot": 0.0, "flipX": false, "flipY": false }
```

- `TimelineClip.transform` opak `JsonValue?` olarak kalır (D17: dokunulmayan
  klip bayt-bayt geri yazılır). `ClipTransformWire.decode` okur, `encode` yazar.
- Toleranslı: her anahtar isteğe bağlı; bozuk anahtar **tek başına** varsayılana
  düşer; bilinmeyen `mode` → varsayılan mod; `orient` yoksa/bozuksa → metadata.
- `encode(t, previous)` bu sürümün bilmediği anahtarları `previous`'tan **korur**;
  varsayılan + korunacak bilinmeyen yoksa `null` döner (alan yazılmaz).
- `TimelineOps.split` iki parçaya aynı `transform`'u taşır (WP 1.2'den).

## Yürütücüler: önizleme = export

| | Export | Önizleme |
| --- | --- | --- |
| Geometri | `TransformMath.place` | `TransformMath.place` (aynı fonksiyon, aynı dönüşüm kod çözümü) |
| Kanvas | `TimelineExportPlan.width/height` | `TimelinePreviewPlan.canvasWidth/Height` = export planınınki; ekran kutusu bu en-boyda |
| Varsayılan | eski `RgbRotateScale` dikişi (byte-exact) | platform canvas: `sourceToCanvas` + `clipRect(sourceClip)` + bilinear `drawBitmap` |
| Diğer | `CanvasCompositor.composeRgb888` (tek yeniden kullanılan kanvas tamponu) | aynı |
| Kanvas dışı | siyah | siyah kutu; kutunun dışı yüzey rengi |
| Altyazı | kanvasa yakılır | kanvas kutusunun içinde çizilir |

**GL notu (dürüst):** brif "önizleme ve export aynı GL fonksiyonu" diyordu;
bugün timeline önizlemesi Compose'a okunan ARGB karelerdir, timeline export'u
CPU RGB888 yoludur — ikisinde de GL kompozit aşaması yoktur. Bu yüzden ortak
kod **geometri fonksiyonu + yerleşim** (`TransformMath.place` → aynı matris,
aynı kırpma) ve export'un CPU örnekleyicisidir. GLSL ikizi
`GlesShaderSources.CANVAS_TRANSFORM` yazıldı, `GlesShaderValidator` sözleşmesi
ve `CanvasCompositorTest.gl_pass_transcription_agrees_with_the_cpu_twin` (float
çevirisi, ≤ 1 LSB) ile CPU ikizine kilitlendi; GL kompozit gelince (5.2/5.3)
bağlanacak — **cihazda derlenmedi, görsel olarak doğrulanmadı**.

**Performans:** yerleşim klip girişi başına bir kez hesaplanır (kare başına
değil); export'un kanvas tamponu export başına bir kez ayrılır; önizleme
çiziminde `Matrix`/`Paint`/değer dizisi composable başına bir kez — kare başına
piksel tamponu yok, yeniden örnekleme UI'ın GPU çiziminde. Önizleme pompası
(latest-wins, STEP tier) değişmedi: dönüşüm çizim anında uygulanır, render
isteğini etkilemez. Varsayılan-dışı dönüşümler export'ta saf Kotlin
örnekleyiciden geçer (native ikiz sonraki iş); büyük küçültmelerde yalnız
bilinear (eski yol da öyle) — mip/alan filtresi sonraki iş.

## Render aşamaları sözleşmesi (WP 3.5)

```
SOURCE (çözme + oturumun develop'u)
  → POST_CLIP       klip başına: klip grade'i (5.1), klip filmi (6.x)
  → TRANSFORM_COMPOSITE   WP 3.3: TransformMath ile proje kanvası
  → POST_COMPOSITE  proje grade'i (5.2), proje filmi (6.x)
  → OUTPUT          altyazı, encoder / ekran
```

- `RenderGraph(clipStages: (clipId) -> List<RenderStage>, compositeStages)`;
  `RenderGraph.IDENTITY` boş grafiktir — **bu WP'de iki yürütücü de bunu kullanır,
  renk davranışı değişmez** (önizlemedeki `NeutralGrade` develop'u ve export'taki
  düz `GradeK` develop'u olduğu gibi; 5.3 bunları bu sözleşmenin arkasına taşır).
- Aşama çerçeveyi **yerinde** değiştirir, boyutunu değiştirmez.
- `POST_CLIP` **çözülen her kare için bir kez** çalışır: export'un tekrarlanan
  kare yeniden kullanımı onu ikinci kez uygulamaz (testle kilitli).
- `POST_COMPOSITE` bileşik kanvas karesinde, altyazı yakmadan **önce** çalışır;
  dolgu dikişinin aynı-boyut hızlı yolu girdiyi geri verirse önce kopyalanır
  (önbellekteki çözüm kirlenmez).
- `isIdentity` aşamalar atlanır; boş grafik kare başına hiçbir şey ayırmaz.
- Çıkış dönüşümü (OpenDRT / legacy tonemap) aşama **değildir**: tek çıkış
  dönüşümü develop/OUTPUT'ta kalır (5.2: asla iki kez).
- Önizleme: `POST_CLIP` oturumun döndürdüğü ARGB karede çalışır
  (`StageFrame.Argb`). `POST_COMPOSITE` önizlemede kanvas çiziminin yeridir;
  kimlik-dışı bir kompozit aşaması GL kompoziti (veya `CanvasCompositor`'ın
  ARGB ikizini) gerektirir — 5.2'nin işi.

## Takılma noktaları

- **3.4 Frame modu:** jestler yalnız `ClipTransform`'u değiştirir
  (`toCustom` ile CUSTOM'a geçiş, `position`/`scale`/`rotationDeg`/`flipX/Y`,
  90° hızlı döndürme = `rotationDeg ± 90`, "Orijinale dön" = `DEFAULT`,
  kaynak yönü düzeltmesi = `sourceOrientation`); yazma `ClipTransformWire.encode(t, clip.transform)`.
  Taşma overlay'i `CanvasPlacement.sourceToCanvas` ile içerik köşelerini çizer.
  Snap'ler normalize alanda (`position`) hesaplanır. Yeni klip varsayılanı (FIT?) orada kararlaştırılır.
- **5.1 klip grade'i:** `RenderGraph.clipStages(clipId)`; önizleme pompası
  `Target`'a `clipId` eklemeli (bugün aynı kaynağın iki klibi aynı karede
  ayrışmaz — kimlik aşamalarla fark yaratmaz).
- **5.2 proje grade'i / 6.x film:** `RenderGraph.compositeStages`; önizlemede
  GL kompozit (`CANVAS_TRANSFORM`) bağlanır.
- **Ken Burns (sonra):** klip-yerel zamanda iki `ClipTransform` arası
  interpolasyon; model buna hazır (tüm alanlar sürekli).

## Frame modu (WP 3.4)

Seçili video/still klipte araç çubuğu → **Kadraj**: oynatma durur, playhead klibin
içine alınır (önizleme o klibi göstermeli), araç çubuğunun yerini Frame araçları alır.
Kurallar saf `ui/timeline/FrameModeMath.kt`'te; jest katmanı, kanvas overlay'i, araç
çubuğu ve değer sheet'i `FrameModeOverlay.kt`'te. Render işi yok: sonuç hep bir
`ClipTransform`, önizleme ve export aynı `TransformMath.place`'ten geçer.

- **Jest:** katman önizleme bölgesinin tamamını örter; jest başladığı yere aittir
  (Compose işaretçiyi indiği düğüme yönlendirir — timeline görmez). Tek parmak pan,
  iki parmak pinch + döndürme **iki parmak merkezi etrafında** (merkezin altındaki
  içerik noktası yerinde kalır; testle kilitli). Dokunma eşiği aşılmadan hiçbir şey
  oynamaz. İlk olayda `toCustom` (FIT/FILL → CUSTOM, zıplamasız).
- **Snap** (ham birikmiş dönüşüm üstünde, geri beslenmez → eşik aşılınca bırakır):
  açı 0/90/180/270'e (±2°), içerik sınırlayıcı kutusunun merkezi kanvas merkezine,
  kenarları kanvas kenarlarına (eksen başına en yakın aday, ±%1.5 kanvas). Yeni bir
  kılavuz **devreye girince** tek haptik tik (mevcut `TextHandleMove` zinciri).
- **Overlay:** Frame modunda kanvas kutusu kırpmaz: kanvas dışına taşan içerik
  ~%35 opak (export'un kırptığı kısım), içerik dış hattı beyaz; kanvasın bir kısmı
  boş (siyah) kalacaksa kanvas **kehribar** kenarlık; devredeki snap kılavuzları
  vurgu renginde.
- **Araçlar:** Bitti · Sığdır (FIT) · Doldur (FILL) · 90° döndür (`rotationDeg + 90`;
  FIT/FILL dönmüş içeriği kendisi yeniden sığdırır) · Yatay/Dikey çevir · **Sıfırla**
  (pan/zoom/açı → varsayılan FILL; çevirme, kırpma, yön kalır) · **Orijinale dön**
  (`DEFAULT` → alan yazılmaz) · **Değerler** (RitimSheet Compact: ölçek % fit'e göre,
  X/Y kanvasın %'si, açı °).
- **Undo:** `TimelineEdit.SetClipTransform(clipId, ClipTransformWire.encode(t, clip.transform))`.
  Sürükleme boyunca yalnız canlı önizleme (`frameLive`), bırakınca **tek** edit;
  her araç tek edit. Aynı değer → no-op. Kilitli izde reddedilir (`lockedTrackFor`).
- **Karar:** yeni klip varsayılanı **FILL kalır** (eski görünüm, export ile aynı);
  daha geniş klip için kullanıcı Sığdır'a basar veya elle kadrajlar.
- Geri tuşu / Bitti / seçimin kalkması Frame modundan çıkar.

## Cihazda doğrulanacaklar (cihaz kabul turu — bu WP'de görülmedi)

1. Önizleme kutusu proje en-boyunda; 16:9 projede 4:3 MCRAW klip **kırpılmış**
   (FILL) görünür ve export'la aynı kadrajdır (TL-P1).
2. 90°/270° etiketli encoded video ve portre MCRAW: önizleme ve export **dik**,
   **bir kez** dönmüş (çift yön yok).
3. Dikey (9:16) projede yatay klip: FILL kenarlardan kırpar; ayarlardan en-boy
   değişince kadraj kendiliğinden yeniden hesaplanır.
4. Altyazılar önizlemede kanvas içinde, export'taki yerinde.
5. Önizleme oynatma akıcılığı değişmedi (dönüşüm çizim anında; p50/p95 kare süresi).
6. FIT/CUSTOM dönüşümlü bir klibin export'u (JSON'a elle yazılmış) siyah çubuklar /
   konum doğru; CPU yolunun export hızı (1080p kare başına süre) ölçülmeli.
7. `CANVAS_TRANSFORM` cihazda derlenmedi (bağlanmadı).
8. (3.4) Frame modu jest hissi: pan/pinch/döndürme yönü ve hızı, dokunma eşiği,
   snap eşiklerinin büyüklüğü ve tik sıklığı, taşma hayaleti ve kehribar uyarı
   kenarlığı, araç çubuğu etiketleri (TR "Yatay çevir" 72dp'de kısalabilir),
   değer sheet'i klavyesi; export'un önizlemeyle aynı kadrajı yazdığı.

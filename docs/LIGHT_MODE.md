# Edit | Light modları (WP 5.5)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` Faz 5 WP 5.5. Önceki adımlar: `GRADE_EDITOR_COMPONENTS.md` (5.4), `CLIP_GRADE_SNAPSHOT.md` (5.1), `PROJECT_GRADE.md` (5.2), `PREVIEW_COLOR.md` (5.3), `CLIP_TRANSFORM.md` (3.4).

Timeline üst çubuğunun ortasında **Edit | Light** seçici. **Edit** = bugünkü timeline. **Light** = önizleme kalır, kütüphane klip editörünün renk panelleri (5.4 bileşenleri, **aynen**; kopya yok) önizlemenin altına/yanına gelir. Ayrı Color penceresi yok.

## Dosyalar

| Dosya | İçerik |
| --- | --- |
| `ui/timeline/LightMode.kt` | `TimelineMode`, saf `LightModeModel` (yerleşim, kapsam düşüşü, sekmeler), `TimelineModeSwitch`, `LightModePanel` (kabuk) |
| `ui/editor/grade/TimelineClipGradeEditorState.kt` | `GradeScope.TimelineClip` gerçek uygulaması |
| `data/timeline/ClipGradeEdit.kt` | `SetClipGrade(clipId, grade)` — tam değer yazan, birleşebilir edit |
| `ui/timeline/TimelineScreen.kt` | mod durumu, yerleşim, Frame sekmesi ↔ Frame modu, medya paneli snapshot bağlantısı |
| `ui/timeline/TimelineChrome.kt` | `TimelineTopBar(center = …)` yuvası |
| `ui/AppNav.kt` | `lutEntries` (kütüphanenin LUT listesi) |

## Panel

Üstte **Klip / Proje** kapsam seçici + hedef adı + **seçili düğüm göstergesi** (`Düğüm k / N` ya da `Çıkış`); altında **bypass** çipleri (Klip renkleri / Proje rengi — 5.2 `ProjectGradeEditorState.setBypass`, geri al adımı değil, **yalnız önizleme**, 5.3 uygular); klip kapsamında **"Library'den farklı"** rozeti + **"Library rengini yeniden al"** (`ClipGradeSnapshots.refreshEdit` → tek undo adımı). Sonra **tek** sekme satırı ve seçili sekmenin gövdesi (yalnız gövde kayar). Kalabalık kayan sekme yok: sekme başına bir araç seçici (5.4 alt sekme satırı) + bir ana kontrol grubu.

| Kapsam | Sekmeler | Not |
| --- | --- | --- |
| Klip (`forClip(kaynağın SourcePath'i)`) | Light / Color / Detail / Frame | kütüphaneyle aynı araçlar (MCRAW: Wheels, Recovery, Temporal NR) |
| Proje (`forProject()`) | yalnız Color → Nodes | Frame yok; `flatGrade=false` → düz develop kaydırıcıları (Light, Detail, Balance, Look) gizli |

**Kapsam düşüşü:** Klip kapsamı yalnız snapshot taşıyan bir klip (video izindeki video klip) seçiliyken etkin; seçim yoksa / still / ses / metin seçiliyse panel **Proje** kapsamına düşer (Klip düğmesi pasif). Still'ler renklenmez (5.1 §3).

**Frame sekmesi (karar):** timeline klip kapsamında Frame = **klip dönüşümü (WP 3.4 Frame modu)** — önizleme jesti + aynı `FrameModeToolbar`; kopya yok. Sekme açılınca oynatma durur, playhead klibe park eder, Frame modu açılır; sekmeden/moddan çıkınca kapanır. Kütüphane Frame paneli (kırpma / düzeltme / stabilizasyon) **kaynağa aittir**, timeline'da gösterilmez; klip snapshot'ındaki `transform` grubu Light'tan hiç yazılmaz.

**LUT:** Look ve düğüm LUT listeleri kütüphanenin içe aktarılmış LUT'larını gösterir. İçe aktarma / silme / yorumlama ve `.cube` dışa aktarma kütüphane klip editöründe kalır (düğme kısa bir bildirimle oraya yönlendirir).

## Kapsam / undo kuralı

Tek geçmiş: timeline düzenlemeleri, klip rengi ve proje rengi aynı `TimelineHistory`'de.

* **Klip:** `TimelineClipGradeEditorState` klibin snapshot'ını `ClipGradeSnapshotWire.encode(yeni, previous = clip.grade)` ile yazar (bilinmeyen üyeler korunur; `sourceGradeRevision` korunur → rozet `CLIP_EDITED`). Kaydırıcı kareleri `applyMerging(SetClipGrade, anahtar)` ile **tek adım**; `setDragActive(false)` adımı kapatır. Ayrık düzenlemeler (anahtarlar, seçimler, çift dokunuş sıfırlama) kendi adımı. Düğüm değer düzenlemeleri birleşir, yapısal olanlar ayrık (5.2 deseni). Her kare uygulanır → 5.3 önizleme rengi canlı izler (pompa: önce taslak, 120 ms sessizlikten sonra tam kalite).
* Snapshot'ı olmayan klip: düzenleme anında library grade'inin kopyası alınıp düzenlenir. Okunamayan grade salt okunur (bozuksa "yeniden al" onu değiştirir; daha yeni şema hiç dokunulmaz).
* Düz (GradeK) yazım `GradeStore.putPreservingChain` kuralını izler: düğüm zinciri, çıkış modu/OpenDRT, RAW Levels, pozlama şeridi ve `transform` korunur.
* **Proje:** 5.2 `ProjectGradeEditorState` aynen.
* Birleşik adım 600 ms karesiz kalınca (parmak kalkmışsa), undo/redo öncesinde ve Edit'e dönüşte kapanır.
* Renk düzenlemesi kilitli izdeki klipte de serbest (kilit yapısal düzenlemeler içindir; "yeniden al" ile aynı).

## Yerleşim (`LightModeModel.layout`)

| Ekran | Yerleşim |
| --- | --- |
| Telefon dikey | önizleme üstte, transport satırı, sabit panel altta (≈ 1 : 1.35) |
| Genişlik ≥ 840 dp ya da yükseklik ≥ 480 dp yatay | yan panel (380 dp) |
| Kısa yatay (yükseklik < 480 dp) | tam ekran panel; Frame sekmesinde önizleme gerektiği için yan panel |

Mod, kapsam, sekme ve düğüm seçimi `rememberSaveable`. Edit'e dönünce seçim ve playhead korunur. Light'ta geri tuşu Edit'e döner.

## Medya paneli

`MediaPanelPlanner.plan(gradeSnapshotFor = { ClipGradeSnapshots.snapshotValue(it, gradeLibrary, now) })` bağlandı: medya panelinden eklenen video klip library rengini **ekleme anında** alır.

## Testler

`TimelineClipGradeEditorStateTest` (3): bir sürükleme = tek undo adımı, zincir/çıkış/revizyon korunur (`CLIP_EDITED`), ayrık düzenleme ayrı adım; snapshot'sız klip library kopyasını düzenler; kapsam düşüşü + proje kapsamı yalnız Color/Nodes.

## Cihazda bakılacaklar (görsel/yerleşim doğrulanmadı)

1. Üst çubuk: 360 dp telefonda geri + `Edit | Light` + Export sığıyor mu.
2. Dikey Light: önizleme/panel oranı, başlık + bypass + rozet satırları panelde ne kadar yer kaplıyor.
3. Yatay telefon (tam ekran panel) ve tablet (yan panel).
4. Kaydırıcı sürüklemesi: önizleme canlı izliyor mu, taslak→tam kalite geçişi, tek undo.
5. Klip ↔ Proje geçişi, bypass çipleri anında yansıyor mu, export değişmiyor mu.
6. Frame sekmesi: jestler, araç çubuğu, "Done" Light sekmesine döner.
7. "Library'den farklı" rozeti library'de renk değiştirince görünüyor mu; "yeniden al" tek undo.

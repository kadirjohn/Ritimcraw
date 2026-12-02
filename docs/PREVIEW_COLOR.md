# Önizlemede renk (WP 5.3)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` §2 D2/D4/D14, Faz 5 WP 5.3. Önceki adımlar: `docs/CLIP_GRADE_SNAPSHOT.md` (5.1), `docs/PROJECT_GRADE.md` (5.2).

Hedef: **timeline önizlemesi = export rengi.** `NeutralGrade` timeline önizlemesinden kalktı.

## 1. Tek kaynak

| Dosya | İçerik |
| --- | --- |
| `export/ClipRenderInputs.kt` | `ClipRenderInputs` + `TimelineColorParams.clipInputs` (eski `TimelineMp4Exporter.clipRenderInputs` gövdesi, aynen taşındı) ve `TimelineColorParams.stagePlan` (eski export içi `ProjectGrades.renderPlan` çağrısı). Export **ve** önizleme bunları çağırır; kopya yok. |
| `ui/timeline/TimelinePreviewColor.kt` | Proje başına önizleme rengi: klip parametreleri (memo), proje aşaması teli, bypass, önbellek anahtarı; `applyStage` (ARGB ↔ çalışma uzayı köprüsü). |
| `ui/timeline/TimelineScreen.kt` | `renderColored`: pompa (duraklatılmış) ve oynatma döngüsü aynı yoldan render eder; still'e proje aşaması. |
| `ui/timeline/PreviewRequestPolicy.kt` | `Target.colorKey`. |
| `ui/AppNav.kt` | `gradeLibrary` + `lutPathFor` seam'leri (export'unkilerle aynı). |

Klip başına render isteği: `grade = ExposureKeyframeUi.gradeAtFrame(gradeK, lane, f, pts)` (export'un kare katlaması; şerit boşsa grade aynen), `lutPath`, `chainWire` — proje aşaması çalışıyorsa klibin **çıkışsız** çalışma teli (`workingChainWire`), değilse klibin kendi teli. Native/GL/C++ değişmedi; yeni renk matematiği yok — library editörünün kullandığı `EditorPreviewSession.render/renderCached(grade, lutPath, chainWire)` yolu.

## 2. Proje rengi: karar = CPU split (export'un yedek yolu), LUT bake ileriye

Proje aşaması etkinse önizleme karesi: klip render'ı (çıkışsız tel, Rec.709 kodlu) → `displayToWorking` (ters OETF) → `projectToDisplay(stageWire)` (proje düğümleri + **tek** çıkış). Bu, export'un çalışma kapısı olmayan oturumlar için zaten kullandığı yedek yoldur (`TimelineMp4Exporter.renderWorking`); native çağrılar aynı, önizleme çözünürlüğünde (`PLAYBACK_MAX_DIM` / `PAUSED_MAX_DIM`), `Dispatchers.Default`'ta.

Gerekçe: en az çaba ile doğru sonuç; aynı native fonksiyonlar → aynı renk. **Bilinen sapma:** ara kare 8-bit display-referred olduğu için 1.0 üstü vurgular klip render'ında kırpılır (export çalışma kapısıyla 16-bit DI taşır) — OpenDRT proje çıkışında aşırı parlak bölgeler önizlemede export'tan farklı sıkışabilir; ±1 kod bantlanma.

Proje aşaması teli null ise (düğüm yok + legacy çıkış, ya da proje bypass + legacy çıkış) geçiş **atlanır**: Rec.709 gidiş-dönüşü ≤1 kod (5.2 golden'ı).

**3D LUT bake (33³/65³) bu WP'de yapılmadı.** Cihaz yok, performans ölçülemedi. Tetikleyici: cihazda proje grade'li oynatma kare düşürürse (aşama süresi > kare bütçesi) bake eklenir — proje aşaması + çıkış → 33³ LUT (anahtar = `stageWire` hash'i), GL'de trilinear/tetrahedral. Canlı etkileşim zaten taslak verir: renk değişimi pompada yeni hedeftir → önce DRAG katmanı (`PLAYBACK_MAX_DIM`), 120 ms sessizlikten sonra SETTLE.

## 3. Önbellek anahtarı

`PreviewRequestPolicy.Target(sourceId, sourceFrame, colorKey)`. `colorKey` = hash(`gradeK`, `lutPath`, klip teli içeriği, pozlama şeridi, proje aşaması teli içeriği; bypass durumu). Teller düğüm sırası/sürümü/ayarları ve çıkışı içerir; LUT dosya yolu LUT kimliğidir; çalışma uzayı sabit (DWG/DI, D2); bake modu yok (bake gelince anahtara girer). Renk değişince hedef değişir → eski renkli kare "güncel" sayılmaz. `renderCached`'ın MCRAW CFA önbelleği yalnız decode'u saklar; grade her çağrıda yeniden uygulanır.

## 4. Bypass (5.2 `ProjectGradeBypass`, yalnız önizleme)

* `clips`: nötr develop (`GradeK()`), LUT yok, tel yok (5.3 öncesi önizleme görünümü).
* `project`: aşama düğümsüz — yalnız **tek çıkış** (`outputOnlyWire`: OpenDRT ise çıkış teli, legacy ise geçiş yok).
* Export bypass'ı hiç okumaz (`ProjectGrades.renderPlan`). Durum projeyle gelir; `remember(plan, project)` yeniden hesaplar. UI düğmesi 5.5.

## 5. Still

Export'un kuralı: still'e **klip grade'i uygulanmaz** (still RAW develop'tan geçmez; 5.1 §3), **proje aşaması uygulanır**. Önizleme aynı: decode edilmiş bitmap (ARGB_8888) bir kez `applyStage`'den geçer (still × aşama anahtarı başına, arka planda); gelene kadar ham still görünür. Elle konmuş still grade'i her iki yolda da render edilmez — still renk yolu gelince (5.5+) ikisine birden eklenmeli.

## 6. Bilinen farklar / kapsam dışı

* Boşluk ve kanvas dışı (letterbox) alanlar önizlemede düz siyah; export'ta proje aşamasından geçmiş siyah (lift görünür).
* Görüntü sabitleme (image/gyro) timeline önizlemesinde yok (5.3 öncesiyle aynı).
* GL `CANVAS_TRANSFORM` / GPU kompoziti hâlâ bağlı değil (`docs/CLIP_TRANSFORM.md`).

## 7. Testler

`TimelinePreviewColorTest` (2): önizleme render isteği = export'un native çağrıları (kare kare grade+şerit, LUT, tel; proje grade'li durumda çıkışsız tel + aynı aşama teli); bypass yalnız önizlemeyi değiştirir ve renk değişimi yeni `colorKey` verir.

## 8. Cihazda bakılacaklar (doğrulanmadı)

1. Düğüm + OpenDRT + LUT + pozlama şeritli klip: duraklatılmış önizleme karesi ≈ export karesi.
2. Proje düğümü + OpenDRT çıkışı: önizleme ≈ export (vurgu sapması §2), çift tonemap yok.
3. Proje grade'li oynatma akıcılığı (kare düşmesi → LUT bake kararı) ve `RitimcrawPreviewColor` log'u.
4. Bypass anahtarları (5.5 düğmesi gelince): klip/proje kapat-aç anında yansır, export değişmez.
5. Still + proje grade'i: still renklenir.
6. Encoded (Mi-Log/APV) klip: zincirli grade ile önizleme süresi.

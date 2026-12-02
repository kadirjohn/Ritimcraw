# Proje grade'i + tek çıkış dönüşümü (WP 5.2)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` §2 D2 (çalışma uzayı DWG/DI), **D4** (işlem sırası), D16/D17, Faz 5 WP 5.2. Önceki adım: `docs/CLIP_GRADE_SNAPSHOT.md` §9 geçiş kuralı.

## 1. Tasarım kararı: (a) native ayrım

Bugünkü export'ta her klip tek JNI çağrısında develop → warp → klip düğümleri → **kendi çıkış dönüşümü** (Rec.709 OETF ya da OpenDRT) → 8-bit üretir; kompozitle çıkış arasında bir şey çalışamaz. Seçilen yol **(a)**:

1. **Klip:** `nativeExportFrameWorkingParcel` — aynı develop/warp/klip zinciri, **çıkış dönüşümü yok**; kare **16-bit çalışma karesi** olarak döner (DWG, DI kodlu; `rawedit/ProjectStage.h`: kod = (DI+0.25)/2·65535, adım 3e-5 DI ≈ lineerin %0.03'ü). Klip zincir teli çıkış modu `legacy`'ye çekilerek kodlanır (`ProjectGrades.withoutOutput`), yani klibin OpenDRT'si atlanır.
2. **Kompozit:** `CanvasCompositor.composeWorking16` (RGB888 sürümünün aynı haritası/bilineer'i, 16-bit; arka plan = DWG siyahı).
3. **Proje aşaması:** `nativeProjectStage` → `rawedit::applyProjectStage`: proje düğümleri (`applyNodes`, klip yoluyla aynı değerlendirici, DI'de) → **tek** çıkış dönüşümü (aynı `linearToRec709` / aynı fırınlanmış OpenDRT tablosu) → export kuyruğunun aynı clamp+yuvarlama ile RGB888.
4. Sonra altyazı burn-in + I420 (değişmedi).

**Gerekçe:** çıkış dönüşümü yapısal olarak bir kez (proje aşamasında) uygulanır; düğüm matematiği tek yerde (core). (b)'nin 8-bit DI ara karesi bantlanırdı; float kare 4K'da 100 MB, 16-bit 50 MB. C++ değişikliği küçük: yeni `ProjectStage.cpp` + `exportFrameBody`'ye `working` bayrağı (varsayılan yol satır satır aynı).

**Proje grade'i yokken (ya da etkisizken) eski yol AYNEN çalışır** — proje aşaması hiç çağrılmaz, kareler bayt-eşit. "Etkin" (`ProjectGrade.engaged`) = nötr olmayan bir düğüm **ya da** açık bir proje çıkışı.

## 2. Tek çıkış kuralı

* Proje aşaması etkinse çıkışın tek sahibi projedir: `ProjectGrade.output` doluysa o; **boşsa (null = miras)** klip snapshot'larının çıkışı: hepsi aynıysa o; farklıysa (ör. bir klip OpenDRT, diğeri legacy) **en çok kareyi kaplayan** (eşitlikte ilk), stage satırı + rapor notu; klip yoksa legacy. Klipler o durumda kendi çıkışlarını değil projeninkini alır.
* Legacy çıkışta klibin tonemap/aşama-24 LUT'u develop içinde (düğümlerden **önce**) çalıştığı için klibin görünümünün parçası olarak kalır; atlanan yalnız OETF'tir. Proje düzeyi legacy çıkışın tonemap/LUT alanları render edilmez (not yazılır) — proje look LUT'u bir proje düğümüne konur.
* Golden (`test_golden_frames` (g)): boş proje grade'iyle ayrık yol = klibin doğrudan render'ı (≤1 kod; Rec.709 ve OpenDRT); **çift çıkış** uygulanmış kare >8 kod uzak (negatif kontrol); klip zinciri + proje zinciri ayrık = tek zincir [klip, proje] (≤1 kod); `project_stage_rec709`, `project_stage_drt_sdr` golden'ları; still görüntü kodu gidiş-dönüşü gri için birebir.

## 3. Diğer kareler

* **Boşluk (gap):** proje aşamasından geçmiş siyah kanvas (bir kez hesaplanır) — lift vb. boşluklarda da görünür. Hata kareleri (açılamayan kaynak, başarısız render) düz siyah kalır.
* **Still:** ekran-referanslı kabul edilir (Rec.709 kodu) → ters OETF → çalışma uzayı → proje aşaması.
* **RenderGraph:** POST_CLIP / POST_COMPOSITE bu yolda `StageFrame.Working16` alır (D4: klip/proje filmi çıkıştan önce). Proje filmi (6.5) proje düğümleri ile çıkış arasına girecekse `applyProjectStage` iki çağrıya bölünür (çekirdekte `applyNodes` ve çıkış zaten ayrı adımlar).
* Çalışma kapısı olmayan bir oturum (`Mp4Session.renderFrameWorking` varsayılanı null) ekran render'ına düşer ve ters OETF ile çalışma uzayına alınır (stage satırı).

## 4. Model ve serileştirme

`data/timeline/ProjectGrade.kt`: `ProjectGrade(nodes: List<GradeNodeV2>, output: OutputTransformV2? /* null = miras */, bypass: ProjectGradeBypass(clips, project))`. Timeline bölümünde `projectGrade` üyesi, `TimelineProject.projectGrade: JsonValue?` olarak kayıpsız ağaç (klip `grade` deseni):

```json
"projectGrade": { "v": 1, "nodes": [ <v2 düğüm kaydı> ], "output"?: <v2 çıkış kaydı>, "bypass"?: {"clips":false,"project":true} }
```

Düğüm/çıkış kayıtları `GradeV2Fiber`'in kendisi. Tümü varsayılan → üye **yazılmaz** (eski projeler bayt-eşit). Bilinmeyen üyeler korunur (D17); okunamayan/yeni şema değer olduğu gibi kalır, render edilmez, düzenlenemez (`TimelineIssueCode.PROJECT_GRADE_UNREADABLE`, stage satırı).

## 5. Bypass

`bypass.clips` (tüm klip renkleri kapalı) / `bypass.project`. **Yalnız önizleme** (5.3 uygular); **export her zaman bypass'sız**. Projeyle kaydedilir, ama undo adımı değildir (`TimelineHistory.applyUnrecorded` + `SetProjectGradeBypass`; görünüm düzenlemeleriyle değişmeli).

## 6. Undo ve editör (`GradeScope.Project`)

* `TimelineEdit.SetProjectGrade(look)` — düğüm+çıkışı değiştirir, bypass'ı korur; ters işlem önceki görünüm. Timeline geçmişiyle birleşik.
* `TimelineHistory.applyMerging(edit, key)` / `closeMerge()` — sürükleme kareleri tek adım (genel; 5.5 klip editörü de kullanabilir).
* `ui/editor/grade/ProjectGradeEditorState` (`GradeEditorState`): `editNodes`/`editOutput` değer düzenlemeleri birleşir, yapısallar ayrık; `inheritOutput()`, `setBypass()`, `settle()` (sahip 600 ms duraklama / undo öncesi çağırır), `readOnly`, `outputInherited`. `forProject()` yetenekleri + yeni `flatGrade=false`: düz develop kaydırıcıları proje kapsamında yok sayılır (develop klip başınadır).

## 7. Sonraki WP'ler için API

* **5.3 (önizleme):** aynı sıra: klip çalışma karesi → kompozit → `ProjectGrades.renderPlan(project, clipOutputs, lutExists)` → `ProjectStageSession.projectToDisplay(working, w, h, plan.chainWire)`; bypass: `clips` = klip zinciri teli null + nötr develop, `project` = plan düğümsüz (`ProjectStagePlan.nodes` boş tel; çıkış aynı kalır). GPU'da aynı tel `NodeChainWire` biçiminde.
* **5.5 (Light modu):** `ProjectGradeEditorState(projectId, history, onProject, inheritedOutput = { ProjectGrades.inheritedOutput(...).first })`; `capabilities.visibleTabs` Frame'i gizler, `flatGrade=false` Light kaydırıcılarını gizler.
* **6.5 (proje filmi):** yapıldı — `docs/FILM_STAGE.md` (proje düğümleri → proje filmi → tek çıkış; `applyProjectStage` film parametresi).

## 8. Cihazda doğrulanacaklar

1. Proje grade'siz bir timeline export'u: önceki build ile aynı dosya/kare (bayt-eşit beklenir).
2. OpenDRT'li klip + proje düğümü: proje grade'i nötrken ayrık yol ≈ eski görünüm (≤1 kod), düğüm eklenince tek tonemap (çift tonemap/soluk görünüm yok).
3. Karışık çıkışlı timeline (OpenDRT + legacy klip): rapor notu, tüm kare tek çıkışla.
4. Still + boşluklu timeline: still ve boşluk proje rengini alır.
5. 4K export süresi/bellek (16-bit çalışma karesi + Kotlin kompozit).

# Renk kopyala/yapıştır + tek geri al geçmişi (WP 5.6, 5.7)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` Faz 5 WP 5.6 / 5.7. Önceki adımlar: `CLIP_GRADE_SNAPSHOT.md` (5.1), `LIGHT_MODE.md` (5.5), `AUDIO_CLIP_OPTIONS.md` (`EditJournal`).

## Dosyalar

| Dosya | İçerik |
| --- | --- |
| `data/timeline/ClipGradePaste.kt` | `GradePasteScope`, `GradeCopy`, `AudioCopy`, saf planlayıcı `ClipGradePaste` (copyOf / edit / pastedGrade / pasteAudio / allTargets / mergeFlat) |
| `ui/editor/GradeClipboard.kt` | tek yuva artık tam `GradeCopy` taşır; `paste()` (GradeK) kütüphane için aynen, `content()` timeline için |
| `ui/editor/ClipEditorScreen.kt` | kütüphane "Kopyala" tam v2'yi (düğüm zinciri + çıkış) kopyalar; yapıştırma ve `GradeHistory` değişmedi |
| `ui/timeline/ColorCopySheet.kt` | RitimSheet: kopyala, yapıştır, tüm video kliplere uygula, belirli düğümler, kapsam kutuları |
| `ui/timeline/TimelineToolbar*.kt` | Edit araç çubuğunda **Renk** aracı (renk snapshot'ı taşıyan video klip seçiliyken) |
| `ui/timeline/LightMode.kt` | Light panel başlığında renk düğmesi (klip kapsamı) |
| `ui/timeline/AudioClipOptions.kt` | `EditJournal.Entry.TimelineAndAudio`, `amendLastWithAudio`, kapasite = `TimelineHistory.MAX_STEPS` |
| `ui/timeline/TimelineScreen.kt` | kopyala/yapıştır bağlantısı, journal boşlukları |

## 5.6 Kopyala / yapıştır

Kopya = klibin snapshot'ı (yoksa kaynağın library grade'i) + modellenmemiş üyeler (`film` vb.) + klibin Frame dönüşümü + bağlı ses satırı. Okunamayan grade kopyalanmaz / üzerine yapıştırılmaz.

| Kapsam | İçerik | Varsayılan |
| --- | --- | --- |
| Renk | pozlama + WB, düz kaydırıcılar (eğriler dahil), düğüm zinciri (LUT'lar), çıkış (LUT / OpenDRT / tonemap), `film` ve gelecekteki grade grupları | **açık** |
| Detay | NR, renk gürültüsü, temporal NR, keskinlik, detay | kapalı |
| Kırpma/stab | grade'in `transform` grubu (kırpma, düzeltme, stabilizasyon) | kapalı |
| Kadraj | timeline klibinin Frame dönüşümü (WP 3.4); kilitli izde atlanır | kapalı |
| Ses | seviye, pan, geçişler (bağlı ses yarısının satırı; AUD-06 oranı bilinmiyorsa satır açılmaz) | kapalı |

Hiç taşınmayanlar (klibe özgü): RAW Levels, pozlama anahtar şeridi, highlight knee referansı. Hedefin `sourceGradeRevision`'ı korunur → rozet `CLIP_EDITED`.

* **Yapıştır** = seçili klip; **Tüm video kliplere uygula** = renk snapshot'ı taşıyan tüm klipler. Her ikisi **tek** `TimelineEdit.Batch` = tek undo (ses kapsamı aynı adıma katlanır).
* **Belirli düğümleri yapıştır** = seçilen kaynak düğümleri hedef zincirin **sonuna eklenir** (kaynak sırası, `MAX_NODES` = 8 sınırı); başka hiçbir şey değişmez. *Karar:* değiştirme yerine ekleme — hedefteki işi silmez.
* **Çoklu seçim (karar):** timeline'da çoklu klip seçimi henüz yok; "seçili kliplere" = tek seçim, ayrıca "tüm video kliplere". Planlayıcı hedef listesi alır, çoklu seçim gelince doğrudan bağlanır.
* **Kütüphane ↔ timeline:** tek yuva. Kütüphanede kopyalanan tam v2 timeline'da düğümleriyle yapıştırılır; timeline kopyası kütüphanede düz (GradeK) yapıştırılır — kütüphane yapıştırması önceden de düzdü. Eski düz kopya (`copy(GradeK)`) timeline'da hedefin zincirini/çıkış modunu korur.
* Renk kilitli izde de serbesttir (5.5 kuralı); yalnız Kadraj ve Ses kilitli izde atlanır.
* **Split:** parçalar aynı snapshot'ı taşır (5.1 `TimelineOps.split`); yapıştırılmış klip için `ClipGradePasteTest` sabitler, sonradan bir parçaya yapıştırma diğerine dokunmaz.

## 5.7 Tek geri al geçmişi

Ekranda tek sıra: `EditJournal` (hangi depoya gitti) + `TimelineHistory` (proje adımları). Undo/redo düğmeleri taşıma satırında; Edit ve Light aynı satırı ve aynı `undo()`/`redo()`'yu kullanır. Kütüphane klip editörü kendi `GradeHistory`'sini korur.

| Düzenleme | Journal'a giriyor mu | Not |
| --- | --- | --- |
| Timeline düzenlemeleri (ekle, taşı, trim, split, sil, çoğalt, iz menüsü, ayarlar, altyazı) | ✓ | `applyEdit` |
| Light klip rengi (kaydırıcı, düğüm, çıkış, sıfırlama) | ✓ | sürükleme tek adım (`applyMerging`), ayrık düzenleme ayrı adım; `recordedSteps` → `onHistoryProject` |
| Light proje rengi | ✓ | aynı desen |
| Proje rengi bypass çipleri | ✗ (bilinçli) | yalnız önizleme görünümü, export'u değiştirmez |
| "Library rengini yeniden al" | ✓ | `applyEdit` |
| Frame modu (jest bırakma, araçlar, değer sheet'i) / Light Frame sekmesi | ✓ | `commitFrame` → `applyEdit`, jest başına tek adım |
| Ses parametre sheet'i (seviye/pan/geçiş) | ✓ | kayar bırakınca tek adım |
| Ses izi taşıma | ✓ | `MoveClip` |
| Kaynağı değiştir — ses satırı | ✓ **(yeni)** | önceden satır yazımı undo dışıydı; artık değiştirme adımına katlanır (`TimelineAndAudio`) |
| Split — sağ parçanın ses satırı | ✓ **(yeni)** | split adımına katlanır; reddedilen split satır yazmaz |
| Renk yapıştır (+ Ses kapsamı) | ✓ **(yeni)** | tek adım |

Diğer düzeltme: `EditJournal` kapasitesi 200 → `TimelineHistory.MAX_STEPS` (100); önceden journal, geçmişin düşürdüğü adımlara işaret eden ölü "Timeline" girdileri tutabiliyordu.

## Testler

`ClipGradePasteTest` (3): tüm kliplere yapıştırma tek undo + varsayılan yalnız renk (kapsamlar açılınca detay/kırpma/kadraj taşınır); yapıştırılmış klip split → iki parça aynı snapshot, bağımsız; belirli düğümler ekleme + düz kütüphane kopyası zinciri korur.

## Cihazda bakılacaklar (görsel doğrulanmadı)

1. Edit araç çubuğunda **Renk** aracı (simge, sığma, kaydırma).
2. Light başlığında renk düğmesi 360 dp'de sığıyor mu.
3. Sheet: kapsam kutuları, düğüm listesi sayfası, "Renk kopyalandı" bildirimi.
4. Kütüphanede kopyala → timeline'da yapıştır (düğümler dahil); timeline'da kopyala → kütüphanede yapıştır.
5. Tüm kliplere uygula → tek undo hepsini geri alıyor mu; ses kapsamıyla seviye/pan da geri geliyor mu.
6. Kaynağı değiştir / split sonrası undo-redo ses satırlarını doğru geri getiriyor mu.

# Ritimcraw — Timeline'da eksik medya + ekran içi otomatik kayıt (WP 1.6)

**Plan:** [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) Faz 1 WP 1.6 · **Durumlar:** [MEDIA_CHECK.md](MEDIA_CHECK.md) · **Kayıt:** [PROJECT_BINDING.md](PROJECT_BINDING.md) §3.1 · **Relink:** [RELINK.md](RELINK.md)
**Kod:** `ui/timeline/OfflineMedia.kt` (saf: `ClipOffline`, `OfflineMedia`, `TimelineAutosave`), `ui/timeline/OfflineMediaUi.kt` (banner, sheet'ler, önizleme kartı, tarama), `TimelineScreen.kt`, `TimelineSurface.kt`, `AppNav.kt` (tek satır: `mediaUnreachable`).

## 1. Ekran içi otomatik kayıt

* Kural: ekranın **commit edilmiş** her timeline adımı (`applyEdit`, geri al/yinele, renk yapıştır, kadraj commit'i, Light adımı) `project` değiştirir → `LaunchedEffect(project)` → `TimelineAutosave.commit` → `store.save` → `ProjectSession.schedule` (500 ms birleştirme, son durum kazanır).
* Sürükleme ara kareleri kaydedilmez: Edit sürüklemeleri ayrı `dragPreview`'dadır (`project` değişmez); Light sürüklemesi `dragging = true` iken atlanır, parmak kalkınca (`setDragActive(false)`) son durum kaydedilir.
* Ses satırları zaten her yazımda `AudioStore` → aynı oturuma gider (değişmedi).
* Geri tuşu (`store.save` + ekran çıkışı flush), arka plan (`ON_STOP` flush) ve export başlangıcı (save + flush) aynen kalır.
* Salt okunur proje: `store.save` false döner → otomatik kayıt bu ekran için durur (banner her düzenlemede yeniden açılmaz; mevcut R1.10 banner'ı açılışta zaten görünür).
* Kayıt ana iş parçacığında yalnız bellekte kodlama + planlamadır; disk yazımı oturumun IO'sunda.

## 2. Çevrimdışı klip

| MediaCheck | Görünüm | Önizleme |
| --- | --- | --- |
| `NOT_FOUND` / `ACCESS_REQUIRED` / `DIFFERENT_FILE` (`ClipOffline.OFFLINE`) | soluk + kırmızımsı çapraz çizgi + uyarı ikonu; süre/yer/kurgu aynı, seçilir ve düzenlenir | siyah kart "Medya çevrimdışı" (export da o aralığı siyah verir) |
| `TEMPORARILY_UNAVAILABLE` (`ClipOffline.UNREACHABLE`) | yalnız bilgi ikonu, çizgi yok; **"eksik" denmez** | kare (varsa) kalır + küçük "Medyaya şu an ulaşılamıyor" etiketi |
| `CHECKING` / `READY` | normal | normal |

Kaynak: kiralamanın `mediaStatus`'u (açılışta 1.3'ün başlattığı kontrol; relink sonrası yeniden koşar).

## 3. Banner'lar (üst çubuğun altında)

* **"N medya eksik — Bul"**: N = projede kullanılan çevrimdışı kaynak sayısı; "Bul" RelinkSheet'i (2.6) bu kaynaklarla açar; uygulanınca `lease.acceptRelinked` → kontrol yeniden koşar → banner kendiliğinden azalır. "Kapat" bu ekran için gizler.
* **"Bazı öğeler okunamadı — korundu"**: açılış okuma raporunda karantina satırı varsa; "Ayrıntı" sheet'i nedenleri listeler (satırlar aynen geri yazılır, [TIMELINE_SCHEMA_V2.md](TIMELINE_SCHEMA_V2.md)).

## 4. Export öncesi

Export'a basınca `OfflineMedia.missingSources` (çevrimdışı kaynaklar, zaman sırasına göre, birer kez; ulaşılamayan dahil değil). Boşsa export doğrudan başlar; değilse sheet: "Şu kaynaklar eksik: …" → **Yine de dışa aktar (siyah)** / **Bul** (relink) / **İptal**.

## 5. Testler (sahip kuralı: az)

`OfflineMediaTest` (2): otomatik kayıt kuralı (commit kaydedilir, aynı durum/sürükleme karesi kaydedilmez, ret sonrası durur); export listesi kararı (birer kez, zaman sırası, ulaşılamayan/kullanılmayan yok, boşsa doğrudan) + görünüm eşlemesi. Birleştirme (500 ms) `TimelineProjectBindingTest`'te zaten kilitli.

## 6. Cihazda bakılacaklar (görsel doğrulanmadı)

Çizgili klip açık/koyu temada okunur mu, seçili hâli; ikon boyutu; önizleme kartı + yumuşak etiket; banner'ların üst çubukla yerleşimi (büyük yazı, yatay); export sheet'i; "Bul" → relink → banner'ın kaybolması. Otomatik kayıt: düzenle → uygulamayı ekran açıkken öldür (`adb shell am kill` / zorla durdur) → aç: düzenleme duruyor mu; Light kaydırıcısında uzun sürükleme sırasında yazım yok, bırakınca bir yazım. Salt okunur projede düzenleme sonrası banner tekrar tekrar açılmıyor mu.

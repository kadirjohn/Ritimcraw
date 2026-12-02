# Ritimcraw — Şeritler (WP 3.1)

**Plan:** [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) Faz 3 WP 3.1, §8 Q2 · **Şema:** [TIMELINE_SCHEMA_V2.md](TIMELINE_SCHEMA_V2.md) (`name/muted/hidden/solo/locked`)
**Kod:** `data/timeline/TimelineTracks.kt` (kurallar), `TimelineEdit.kt` (işlemler), `ui/timeline/TrackHeader.kt` (başlık sütunu + menü), `TimelineSurface.kt` / `TimelineScreen.kt` (yerleşim, kilit geri bildirimi).

## 1. İşlemler (`TimelineEdit`, hepsi undo'lu, tek adım)

| İşlem | Kural |
| --- | --- |
| `AddTrack(track)` | Kimlik çağırandan (`TimelineTracks.newTrack`); sınır dolu / kimlik var → no-op. Undo: boş şeridi kaldırır. |
| `DeleteTrack(id)` | Şerit **klipleriyle** silinir. Kilitli şerit ve **son video şeridi** silinemez. Undo: silme öncesi proje aynen (şerit + klipler + sıra). Sarkan `linkedAudioId` okuyucuların mevcut toleransına bırakılır (tek klip silmeyle aynı). |
| `SetTrackFlags(id, muted?, hidden?, solo?, locked?)` | null = değişmez. Undo eski dört bayrağı geri koyar. |
| `RenameTrack(id, name)` | Kırpılır, en çok 32 karakter; boş = üretilen etiket (`V1`, `A2`). |
| `ReorderTrack(id, position)` | Yalnız **kendi türü** içinde sıralar; türün kullandığı `index` yuvaları yeniden dağıtılır, diğer türler yerinde kalır. |

## 2. Sınırlar (karar)

* Ses **8**, video **1**, text **1**. Video 1'de kalır: dışa aktarma/önizleme planı tüm VIDEO şeritlerini **tek katman** olarak yürür (çakışmada önceki klip kazanır, kompozit yok) — ikinci video şeridi yalnız klip gizlerdi. Çok katmanlı kompozit gelince sınır açılır.
* Sınırı zaten aşan (elle düzenlenmiş) proje olduğu gibi gösterilir; yalnız ekleme reddedilir.

## 3. Varsayılan 3 ses şeridi ve sanal satırlar (karar)

* **Proje oluşturmada** 3 gerçek ses şeridi yazılır: `CreateProjectForm.plan` ve ilk açılıştaki varsayılan proje (`TimelineProjectBinding`) → `TimelineTracks.withDefaultAudioTracks`. `TimelineWire.defaultProject()` **değişmedi** (göçün "boş proje" karşılaştırması ona bağlı).
* **Eski / göç edilmiş projeler açılışta yeniden yazılmaz.** Başlık sütunu eksik satırları **sanal** gösterir (`audioRows`: gerçekler + `A{n}` sanal satırlar, 3'e kadar). Sanal satır **modeli yazmaz**; bir başlık işlemi (göz/hoparlör, ad, solo, kilit) veya "+ Ses şeridi ekle" onu gerçek şerit yapar — `materialize` edit'leri işlemle aynı `Batch`'te, tek undo adımı. Medya paneli kuralı değişmedi (yalnız gerçek şeritlere yerleşir, şerit yaratmaz).

## 4. Başlık sütunu ve dikey kaydırma

* Sütun = yüzeyin şerit sütunuyla birebir aynı yerleşim: cetvel boşluğu, **sabit video satırı(ları)**, ses bölümü (en çok 3 satır yüksekliği, yer yoksa küçülür), altta 48 dp "+" satırı.
* **Video şeridi sabit** (karar): kaydırılan yalnız ses bölümü. Başlık sütunu ve şerit satırları **aynı `ScrollState`**'i kullanır; kaydırma girdisini yalnız başlık sütunu alır (sahip: "soldaki ses panelini kaydırarak"), şerit yüzeyi `verticalScroll(enabled = false)` ile izler — yatay scrub/trim/move/pinch jestleri değişmedi. İsabet testi kaydırmayı hesaba katar (`TimelineTracks.rowIndexAt`).
* Gösterge `1–3 / 5` (`visibleWindow`: satırın yarısı görünüyorsa görünür sayılır) "+" satırında, 3'ten fazla satır varken.
* Satır: kısa etiket veya ad, solo rozeti `S`, kilit simgesi; sağda 48 dp **göz** (video → `hidden`) / **hoparlör** (ses → `muted`) `IconToggleButton` (açık/kapalı durumu toggle semantiği, contentDescription "A2 sesi"). Gizli/sessiz şeridin şeridi soluk çizilir.
* Etikete dokunma veya uzun basma → **RitimSheet Compact** menü: Yeniden adlandır (alt sayfa, kirli koruması), Solo (yalnız ses), Kilitle, Yukarı/Aşağı taşı, Şeridi sil.
* Kompakt şerit modu aynı kurallarla çalışır (satır yüksekliği animasyonlu, bölüm yüksekliği ondan türer).
* Klip yokken (boş proje) şerit alanı hiç gösterilmez — önceki davranış.

## 5. Kilit

`TimelineTracks.lockedTrackFor(project, edit)`: klip ekle/çift ekle/still/sil/taşı (kaynak ve hedef şerit)/çoğalt/trim/split (bağlı ses yarısı dahil), `Batch` içindekiler ve `DeleteTrack` reddedilir. Klip özellikleri (renk, altyazı, renk tanımı) ve şerit bayrakları serbest. `TimelineScreen.applyEdit` tek kapı: reddedilince kısa Toast "A2 kilitli"; taşı/trim jesti kilitli klipte hiç başlamaz. Undo/redo kilide takılmaz.

## 6. Render tüketimi

* **hidden:** `TimelineExportPlan.build` gizli VIDEO şeridini yürümez → o aralık **siyah** (tek katman, altında bir şey yok); uzunluk değişmez. Önizleme planı aynı fonksiyonu kullandığı için önizleme = export.
* **muted/solo:** `TimelineAudioMix.trackStates` bayrakları zaten okuyordu (WP 4.4; dokunulmadı). Bayrak değişince proje değişir → `PreviewMixInput` yeni → `prepare`; oynatma sırasında plan değiştiği için döngü yeniden anahtarlanır ve sesi yeni karışımla yeniden doldurur (kısa bir yeniden-dolum; kesintisiz `setTracks` yolu sonraki iş).

## 7. Testler

`TimelineTracksTest` (sahip kuralı: yalnız kritik 3): DeleteTrack undo klipleri aynen geri getirir + son video/kilitli şerit silinmez; gizli video şeridi plandan düşer (siyah, uzunluk aynı); kilit klip edit'lerini reddeder, bayrakları değil.

## 8. Cihazda doğrulanacaklar (görsel doğrulanmadı)

1. Başlık sütunu ile şerit satırlarının dikey hizası (normal + kompakt), 4+ ses şeridinde sütunu kaydırınca satırların birlikte kayması, `1–3 / 5` göstergesi.
2. Göz/hoparlör 48 dp hedefleri, TalkBack: "Ses şeritleri, N" listesi, satır durumu ("sessiz, kilitli"), toggle durumu.
3. Oynatma sırasında hoparlör/solo → sesin hemen değişmesi (yeniden dolum kesintisi duyulur mu); gizle → önizleme siyah, export siyah.
4. Kilitli şeritte taşı/trim/split/sil → Toast, klip yerinde.
5. Menü: yeniden adlandır, taşı, sil + undo; sanal A2/A3'e dokununca gerçek şerit oluşması.
6. Yeni proje 3 ses şeridiyle açılır; eski proje 3 satır (sanal) gösterir.

## Erişilebilirlik (WP 7.2)

- **Klip bloğu = tek TalkBack odağı:** "<tür> klibi, <ad>, başlangıç <zaman> kare <ff>, süre <zaman> kare <ff>"; seçili durumu `selected`, çevrimdışı/erişilemez durumu `stateDescription`. Çift dokunma = seç/seçimi kaldır (dokunma ile aynı).
- **Özel eylemler** (jestsiz düzenleme, `SurfaceActions.onClipAction`): Oynatma başında böl, Klibi sil, Başı kırp ±1 kare, Sonu kırp ±1 kare, Taşı ±1 kare. Her eylem o klibi seçer ve araç çubuğunun aynı düzenlemesini tek geçmiş adımı olarak uygular (kilitli şerit reddi, bağlı A/V çifti kuralları aynen).
- Kırpma tutamaçları ayrı odak durağı olarak kalır ("Başı/sonu oynatma başına kırp").
- Şerit başlıkları `heading()` — TalkBack başlık gezinmesi şeritleri dolaşır.
- RitimSheet: TalkBack açıkken sheet/alt sayfa açılınca odak başlığa gider; Ayarlar sheet'i kapanınca odak araç çubuğundaki Ayarlar düğmesine döner (`RitimSheetTrigger`).
- Büyük yazı: üst çubuk ve Export hapı `heightIn(min)`, araç çubuğu yüksekliği etiket satırının fontScale fazlası kadar büyür, sheet başlığı 3 satır, Light kapsam seçici `widthIn(min)`.

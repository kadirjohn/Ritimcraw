# Medya paneli — timeline'a medya ekleme (WP 2.3)

Timeline'a medya **yalnız medya panelinden** girer: timeline'da klasörden doğrudan ekleme yolu yoktur.
Panel yalnız eklenebilir medyayı listeler (Kitaplık) ve isteğe bağlı olarak bir klasörden **önce Kitaplığa**
yeni medya getirir. Tüm seçiciler ortak `RitimSheet` kabuğundadır (export sheet'i gibi alttan).

| Dosya | İçerik |
|---|---|
| `ui/timeline/MediaPanelModel.kt` | **Saf** yarı: `MediaPanelType`, `MediaPanelModel` (liste, arama, sıralama, rozetler), `MediaOffline`, `MediaPanelSelection`, `MediaPanelMemory` (hızlı yol), `MediaPanelStage`, `MediaPanelPlanner` (yerleşim), `MediaPanelLayout` |
| `ui/timeline/MediaPanelSheet.kt` | İnce Compose katmanı: tür seçici (Compact), panel (Tall), satır, Klasör sekmesi, klasör tarayıcısı sarmalayıcısı, `MediaPanelFolderHost` |
| `ui/timeline/AddClipRow.kt` | Eski seçicinin saf yardımcıları (alt satır, küçük resim kuyruğu, decode önbelleği) + `AddClipThumb` karo |
| `data/timeline/TimelineEdit.kt` | `TimelineEdit.Batch` — "Ekle (N)" = tek geri alma adımı |
| `data/SourceKinds.kt` | `canAddToTimeline` (AUDIO açık) + `IMAGE_CLIPS_ENABLED` (WP 3.2'nin tek bayrağı) |
| `data/VideoTree.kt`, `ui/library/FolderImportBrowser.kt` | İsim filtresi (`accept` / `acceptName`, `kindOf`) — varsayılanlar Kitaplığın video davranışı, değişmedi |
| `ui/AppNav.kt` | Klasör akışının üç parçası tek yerde (`importOneFromFolder`, `onImportFolderPicked`, `generateFolderPreview`) — Kitaplık ve panel aynı boru hattını çağırır; `mediaStatus` → `MediaOffline` |

**Kaldırılan:** `TimelineAddDialog` (`AlertDialog` içinde tek seçimli liste) ve dört metni
(`timeline_add_title/_empty/_cancel/_row_cd`). "Aynı klip zaten var" türünde bir timeline onayı **yoktu**;
"Projede" rozeti tekrar eklemeyi engellemediği için yenisi de eklenmedi. (Kitaplığın içe aktarma
"kopya" sorusu — aynı baytlar Kitaplıkta — bir içe aktarma kararıdır, olduğu gibi kalır ve Klasör
sekmesinde de çalışır.)

## 1. Akış

```
timeline "+" (araç çubuğu "Ekle" ya da son video klibin sonundaki yuvarlak "+")
  ├─ dokunma     → Tür seçici (RitimSheet Compact): Video / Ses / Resim
  │                 └─ tür → Medya paneli (RitimSheet Tall)
  └─ uzun basış  → doğrudan son kullanılan türün paneli (hızlı yol)

Medya paneli: [Kitaplık | Klasör]   başlık: "Video ekle" / "Ses ekle" / "Resim ekle"
  Kitaplık: arama alanı + liste (en yeni üstte), çoklu seçim, sabit alt çubuk "Ekle (N)"
  Klasör:   hatırlanan klasör adı + "Klasörü aç" / "Başka klasör seçin" (ilk kez: "Klasör seçin")
            → mevcut tam ekran FolderImportBrowser (türün dosyalarıyla)
            → içe aktarılanlar ÖNCE Kitaplığa girer → tarayıcı kapanınca panel Kitaplık sekmesine döner
              ve yeni kaynaklar SEÇİLİ gelir → "Ekle (N)"
```

Durum (`MediaPanelStage`, `rememberSaveable`): `null` / `"PICKER"` / tür adı. Seçim, sekme ve arama tür başına
saklanır (`rememberSaveable(type)`); panel kapanınca ve başarılı eklemeden sonra sıfırlanır.

**Tek seçim kipi (WP 2.4):** `MediaPanelHost(..., single = true)` — proje oluşturma sheet'inin "Videodan
başlat"ı. Dokunuş seçimi değiştirir (`MediaPanelSelection.only`), başlık "Video seçin", alt çubuk "Seç";
Klasör sekmesinden dönüşte içe aktarılanların sonuncusu seçili gelir. "Projede" rozeti yok (henüz proje yok),
çevrimdışı = Kitaplık erişimi. Ayrıntı: [CREATE_PROJECT.md](CREATE_PROJECT.md).

## 2. Liste kuralları (`MediaPanelModel.items`)

- **Tür filtresi** Kitaplığın kendi filtresiyle aynı: Video = MCRAW + ENCODED, Ses = AUDIO, Resim = IMAGE.
  **UNKNOWN hiçbir türde listelenmez.**
- **Arama:** kırpılmış sorgu, büyük/küçük harf duyarsız, gösterilen ad (`displayOrId`) ya da dosyanın özgün
  adı (`originalName`) içinde alt dize. Boş sorgu = hepsi.
- **Sıralama:** en yeni üstte = katalog (içe aktarma) sırasının tersi. Kayıtta içe aktarma zamanı yok;
  Kitaplığın varsayılan sırası zaten içe aktarma sırasıdır.
- **Çoklu seçim:** sıra = **işaretleme sırası**; "Ekle (N)" bu sırayla yerleştirir. Arama bir satırı seçimden
  düşürmez (gizli seçili satır sayıya dahildir). Kitaplıktan silinen / çevrimdışı olan / türü uymayan id seçimden
  otomatik düşer (`prune`, aramasız küme üzerinden).
- **Liste tembel:** kabuk gövdesini tek sütun olarak kaydırdığı için `LazyColumn` sabit yükseklik alır
  (`MediaPanelLayout.listHeightDp`: Tall yüksekliği − tahmini kabuk/sekme/arama/alt çubuk payı × yazı ölçeği,
  en az 160 dp). Yalnız görünen satırlar küçük resim çözer (TL-S1); eksik küçük resimler panel açıkken
  sırayla tek tek üretilir (TL-S2, eski seçicinin kuralı). Ses kaynağı küçük resim istemez (glif).

## 3. Rozetler

| Rozet | Kaynak | Davranış |
|---|---|---|
| **Projede** | açık projenin (commit edilmiş) kliplerinin `sourceId` kümesi | yalnız bilgi; **tekrar eklemeyi engellemez** |
| **Çevrimdışı** | önce projenin MediaCheck kararı (`NOT_FOUND`, `ACCESS_REQUIRED`, `DIFFERENT_FILE`), yoksa Kitaplık erişimi (`LOST` → erişim gerekiyor, `GONE` → bulunamadı) | satır devre dışı, seçilemez; neden metni + **"Yeniden bağla"** |
| — | `TEMPORARILY_UNAVAILABLE`, `CHECKING`, `READY` | çevrimdışı **sayılmaz** (MediaCheck kuralı: yavaş SSD silinmiş dosya değildir) |

**"Yeniden bağla" (WP 2.6 kancası):** proje düzeyinde relink akışı henüz yok. Eylem görünür ama
**devre dışı** ve altında açıklama: "Buradan yeniden bağlama sonraki bir güncellemede gelecek". 2.6:
`MediaPanelRow` içindeki devre dışı `TextButton`'ı kendi akışına bağlar (`onClick` + `enabled = true`),
açıklama satırını kaldırır; `MediaOffline` nedeni relink'in başlangıç durumudur.

## 4. Ekleme kuralları (`MediaPanelPlanner`)

Seçilenlerin tamamı **tek kayıtlı düzenleme**dir: bir kaynak = `AddClip`/`AddClipPair`, birden çok =
`TimelineEdit.Batch` → **tek geri alma adımı**; ileri alma aynı id'leri yeniden üretir. Yeni id'ler
`TimelineIds.newId`. Eklemeden sonra son yerleşen klip seçilir.

**Video** — WP 2.3 öncesi kural aynen:
- İlk video şeridinin **sonuna** eklenir (`TimelineGeometry.appendStart`; playhead'e bakılmaz).
- Süre = `frameCount`, bilinmiyorsa belgeli yer tutucu (`UNKNOWN_DURATION_FRAMES` = 90).
- Metadata'da ses **KNOWN-present + gerçek örnekleme hızı** ise **linked pair** (`AddClipPair`): aynı aralıkta
  ilk ses şeridine ses yarısı, video'nun `linkedAudioId`'si bağlı (AUD-06 dürüst kapı; tahmin yok).
- Çoklu seçim: işaretleme sırasıyla art arda (her biri bir öncekinin sonuna).
- Not (değişmedi): çiftin ses yarısı ilk ses şeridine çakışma denetimi olmadan konur (eski davranış);
  o şeritte bağımsız bir ses klibi varsa ikisi miksajda üst üste çalar.

**Ses** — AUDIO kaynağı → bağımsız `ClipKind.AUDIO` klip:
- Süre = `floor(durationUs × fps / 1e6)` proje karesi (en az 1; dosyadan uzun olmaz), süre henüz yazılmadıysa
  yer tutucu.
- **Yer:** playhead'den (≥) başlayarak, **mevcut ses şeritlerinden herhangi birinde çakışmadan sığdığı en erken
  başlangıç**; eşitlikte üstteki şerit (en küçük `index`). Sonuç:
  - herhangi bir ses şeridi playhead'de boşsa → playhead'de, ilk boş şeritte;
  - hepsi doluysa → sağa doğru klibi tutan ilk boşluğa ya da en erken biten şeridin sonuna.
  - Aralıklar yarı açık: uç uca değmek çakışma sayılmaz.
- **Yeni şerit açılmaz.** Projede hiç ses şeridi yoksa ekleme yapılmaz (`plan` → null; varsayılan projede
  bir ses şeridi vardır).
- Çoklu seçim: her sonraki kaynak bir öncekinin bitişinden itibaren aranır (art arda).

**Resim** — WP 3.2'ye kadar yerleştirilemez (§6).

Çevrimdışı (`access != OK`) ya da türü uymayan kaynak planda atlanır; geriye bir şey kalmazsa plan yok.

## 5. Ses kaynağı: önizleme ve export

**Export — açabiliyor (değişiklik gerekmedi).** WP 4.2'nin `MediaCodecExportAudioSources` sınıfı türden
bağımsızdır: kaynağı Kitaplık kaydının `uri`'siyle `MediaExtractor`'a verir, ilk `audio/*` izini seçer ve
`MediaCodec` ile `DecodedPcmSource` (= `PcmBlockSource`) açar. AppNav bunu zaten
`stores.sources.get(id)?.uri` ile bağlıyor. Miks planı (`AudioPlan.mixPlan`) ses şeridindeki her klibi
kaynağın **kendi** hızıyla yerleştirir; bağımsız klip `boundVideoId = null` olur, link durumu varsayılan
`ATTACHED`'dır. Video olmayan bir proje de sesli export üretir (çözünürlük kuralı sesi uzatır). Kanıt:
`MediaPanelAudioExportTest` (panelin planladığı ses klibi → `AudioExportPrep.Active`, 44.1 kHz kaynak,
playhead'den başlayan miks aralığı). Cihaz yarısı (gerçek mp3/m4a/wav/flac çözümü) cihazda doğrulanacak.

**Önizleme — çalmaz (bilinen boşluk, WP 4.4).** Timeline önizlemesinin ses taşıması yalnız **o anki video
klibinin kendi sesini** editörün `EditorAudioPlayback`'iyle çalar; ses şeridini karıştıran gerçek zamanlı
bir mikser yok. Bu yüzden bağımsız ses klipleri (bu WP'den önce de var olan "ayrılmış" ses klipleri gibi)
önizlemede **sessiz**, export'ta **sesli**dir. "En küçük bağlama" burada yetmez — eksik olan kaynak açma
değil, mikserin kendisi; o WP 4.4'ün işi (`DecodedPcmSource`/`PcmSourcePool` önizlemede aynen kullanılacak,
AUDIO_EXPORT.md §4.4 notu). Önizleme yüzeyi bu dalgada W3.3'te olduğu için dokunulmadı.

Diğer notlar (WP 4.6 için):
- Ses ayarları sheet'i (AUD-03) örnekleme hızını video metadata kaydından okur; AUDIO kaynakta bu kayıt
  `notVideo` (tümü UNKNOWN) olduğundan kontroller **devre dışı** görünür. 4.6 hızı `MediaSource.audio`'dan
  okumalı.
- Ses klibinin dalga formu WP 4.5'te (bu dalgada W4.5).

## 6. Resim (WP 3.2 kancası)

- Tür seçicide **Resim** seçilebilir; satırın alt metni "Resim klipleri bir sonraki güncellemede".
- Panel Kitaplığın resimlerini listeler (arama, rozetler, Klasör sekmesiyle içe aktarma çalışır), ama satırlar
  **seçilemez** ve alt çubukta "Ekle" devre dışı + aynı açıklama.
- **Tek bayrak:** `SourceKindRules.IMAGE_CLIPS_ENABLED` (`data/SourceKinds.kt`). WP 3.2 bunu `true` yapınca
  `canAddToTimeline(IMAGE)`, `MediaPanelType.IMAGE.addable`, satır seçimi ve "Ekle" birlikte açılır.
  Planlayıcıda `MediaPanelType.IMAGE -> return null` dalını 3.2 doldurur (yer: video şeridine playhead'de ya
  da sona; süre = proje ayarı "resim süresi", WP 2.4; `ClipKind.IMAGE`). Testler bayrağı
  `SourceKindRules.IMAGE_CLIPS_ENABLED` üzerinden okur, sabit `false` beklemez — yalnız
  `MediaPanelModelTest.video_and_audio_are_addable_image_waits_for_the_wp_3_2_switch` ve
  `SourceKindRulesTest` "kapalı" iddiasını açıkça taşır; 3.2 bu iki satırı çevirir.

## 7. Klasör sekmesi

- **Mevcut akış yeniden kullanılır:** Kitaplığın tam ekran `FolderImportBrowser`'ı (ızgara/liste, sıralama,
  çoklu seçim, içe aktarma öncesi önizleme, kopya sorusu, diskten silme hariç — panel o callback'i vermez,
  varsayılan dürüst "başarısız" sonucu döner). Tür başına isim filtresi:
  Video = `VideoTree.isSupportedVideoName` (değişmedi), Ses = `SourceImportGate.nameClaimsAudio`
  (WP 4.7 matrisi), Resim = `SourceImportGate.nameClaimsImage`.
- **Önce Kitaplık:** her dosya AppNav'ın klasör boru hattından geçer (kalıcı belge izni, `SourceRepository.import`,
  küçük resim, metadata/facts geçişi — ses/resim için `SourceImportRunner.probeAndPersist`). Ses/resim için
  önce **WP 2.2 kapısı** (`SourceImportRunner.gate`: bayt imzası + WP 4.7 ses probe'u); ret = sayılan hata,
  yerelleştirilmiş neden (`AudioImportText.rejectionRes`). Tür baytlardan düzelir (`importKind`).
- Tarayıcı kapanınca içe aktarılan belge uri'leri Kitaplık id'lerine çözülür (`importedSourceIds`, tarayıcının
  "içe aktarıldı" eşleşmesiyle aynı) ve **seçilebilir olanlar seçime eklenir**.
- Klasör seçimi Kitaplıkla **aynı hatırlanan klasördür** (`stores.importFolder`); panelden değiştirmek
  Kitaplığınkini de değiştirir (eski izin `FolderFlow` korumasıyla bırakılır).
- İş parçacığı notu: klasör tarayıcısının içe aktarma çağrıları senkron ve çağıranın (ana) iş parçacığında
  (mevcut toplu içe aktarma deseni). Kapı da orada `runBlocking` ile IO'da çalışır; ses probe'u dosya başına
  çözücü denemesi içerir → büyük ses toplu içe aktarmasında takılma cihazda ölçülmeli (gerekirse tarayıcının
  içe aktarması korutine taşınır — ayrı iş).

## 8. Hızlı yol hafızası (`MediaPanelMemory`)

- "Son kullanılan tür" = **son başarılı eklemenin** türü (yalnız açılıp eklenmeyen tür, örn. resim, kısayol
  olmaz). Hiç ekleme yoksa **Video**.
- Ömür: uygulama süreci (`MediaPanelMemory.session`) — timeline kapanıp açılınca kalır, süreç yeniden
  başlayınca Video'ya döner. Diske yazılmıyor; istenirse `LibraryPrefsStore` deseniyle tek alan eklenir.
- Uzun basış TalkBack'te uzun tıklama eylemi olarak duyurulur ("Son kullanılan medya türünü aç").

## 9. Erişilebilirlik

- Satırın tamamı `toggleable(role = Checkbox)`: TalkBack ad + bilgi satırı + rozetleri tek odakta ve
  işaret durumunu (`toggleableState`) okur; çevrimdışı satır `disabled`. Onay kutusu yalnız durum işareti.
- Hedefler ≥ 48 dp (satır 64 dp, sekmeler 48 dp, düğmeler `heightIn(min = 48.dp)`).
- Tüm metinler en + tr (`StringsParityTest`); boş durumlar (`media_panel_empty`, `media_panel_no_match`)
  `StaticA11yAuditTest` boş durum listesinde. Tür seçicinin glifi dekoratif (satır metni yanında; sayaç 66 → 67).
- Ham `ModalBottomSheet(` yok (`RitimSheetSourceGuardTest`: panel Compact + Tall `RitimSheet`, eski diyalog yok).

## 10. Testler

| Test | Kapsam |
|---|---|
| `MediaPanelModelTest` | tür filtresi (UNKNOWN yok), eklenebilirlik/3.2 bayrağı, arama, en yeni üstte, "Projede", çevrimdışı öncelik + MediaCheck eşlemesi, seçim sırası/prune/adopt, uri → id, hızlı yol, aşama, klasör isim filtresi/türü/etiketi, liste yüksekliği |
| `MediaPanelPlannerTest` | video sona ekleme, yer tutucu, linked pair, art arda + tek geri alma/ileri alma aynı id'ler, ses şeridi yokken çift yok; ses playhead'de/ikinci şerit/en erken boşluk/eşitlikte üst şerit/uç uca, art arda, süre yuvarlama, şerit yoksa ekleme yok; resim yok, çevrimdışı atlanır, boş batch kaydedilmez |
| `MediaPanelAudioExportTest` | panelin ses klibi export miksinde kaynağın hızıyla, playhead'den |
| `SourceKindRulesTest` | `canAddToTimeline`: AUDIO açık, IMAGE = bayrak (kapalı), UNKNOWN kapalı |
| `RitimSheetSourceGuardTest` | panel `RitimSheet` (Compact + Tall), `TimelineAddDialog` yok |

## 11. Cihazda doğrulanacaklar (görsel doğrulanmadı)

- Tür seçici ve panelin görünümü (açık/koyu), Tall yükseklik, liste yüksekliği tahmini (büyük yazı ölçeğinde
  gövdenin hafif kayması kabul), klavye açıkken arama + alt çubuk.
- Uzun basış: yuvarlak "+" ve araç çubuğu "Ekle"; dokunma geri bildirimi (yuvarlak "+" artık `FilledIconButton`
  değil, aynı şekil/renk `combinedClickable` kutu — ripple ve basılı durum görünümü).
- Video: çoklu ekleme art arda, linked pair, tek geri alma; "Projede" rozeti; çevrimdışı satır görünümü ve devre
  dışı "Yeniden bağla".
- Ses: gerçek mp3/m4a/wav/flac/ogg dosyalarıyla playhead'de yerleşim, şerit seçimi, **export'ta duyulması**;
  önizlemede sessiz olduğu (WP 4.4'e kadar beklenen).
- Resim: listeleniyor, seçilemiyor, açıklama metinleri (en/tr).
- Klasör sekmesi: ilk kez klasör seçimi, hatırlanan klasör, ses/resim dosyalarının listelenmesi, kapı reddi
  mesajı, kopya sorusu, tarayıcıdan dönünce yeni kaynakların seçili gelmesi; büyük ses toplu içe aktarmasında
  ana iş parçacığı takılması.
- TalkBack: satır duyurusu (ad, bilgi, rozet, işaretli/işaretsiz, devre dışı), uzun tıklama eylemi, sekmeler.

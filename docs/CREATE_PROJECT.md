# Ritimcraw — Proje oluşturma sheet'i ve `ProjectSuggestion` (WP 2.4)

**Plan:** [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) Faz 2 WP 2.4, §8 (resim süresi 3 sn, ses 48 kHz), D7 (rasyonel fps) · **Sahip:** "Create project" sheet — ilk video isteğe bağlı; seçilirse o klip timeline'a girer, yoksa çözünürlük/fps/diğer ayarlar · **Bağlar:** [PROJECTS_SCREEN.md](PROJECTS_SCREEN.md) (WP 1.5), [MEDIA_PANEL.md](MEDIA_PANEL.md) (WP 2.3), [RITIMSHEET.md](RITIMSHEET.md), [TIMELINE_SCHEMA_V2.md](TIMELINE_SCHEMA_V2.md), [CLIP_TRANSFORM.md](CLIP_TRANSFORM.md) (kanvas), [SOURCE_KINDS.md](SOURCE_KINDS.md)

| Dosya | İçerik |
|---|---|
| `data/project2/ProjectSuggestion.kt` | **Saf.** Biçim sözlüğü (`AspectShape`, `FrameOrientation`, `ResolutionTier`, `DeliveryProfile`, `AspectChoice`, `ProjectFormat`, `ProjectFormats`), `SourceFacts` (kaynak + metadata kaydından), `ProjectSuggestion.suggest` + `SuggestionNote` |
| `data/project2/EncoderCapabilityCheck.kt` | **Saf.** `VideoEncoderCaps` / `EncoderCapsSource` arayüzleri, `EncoderCapabilityCheck.check` → `EncoderVerdict` (+ en yakın destekli öneriler) |
| `data/project2/AndroidEncoderCaps.kt` | Cihaz yarısı: `MediaCodecList` (REGULAR_CODECS) H.264/HEVC kodlayıcıları, `VideoCapabilities` |
| `data/timeline/TimelineOutputFields.kt` | `output.background` ve `output.stillDurationUs` alanlarının tipli okuyucu/yazıcısı (şema §8 aşağıda) |
| `ui/projects/CreateProjectForm.kt` | **Saf.** Form durumu (`CreateProjectForm`), her düzenleme kuralı, doğrulama, kirlilik, oluşturma planı (`CreateProjectRules.plan`), kayıtlı durum kodeki (`CreateProjectFormCodec`) |
| `ui/projects/ProjectFormatPickers.kt` | Durumsuz seçici bileşenler (2.5 yeniden kullanır, §7) |
| `ui/projects/CreateProjectSheet.kt` | İnce Compose: `CreateProjectFlow` (form sheet'i ↔ medya paneli tek seçim), `CreateProjectHost` |
| `ui/projects/ProjectsPresenter.kt` | `create(request, baseName)`, `proposedName(baseName)` (`createQuick` kaldırıldı) |
| `ui/projects/ProjectsScreen.kt` | "Yeni proje" → sheet |
| `ui/timeline/MediaPanelSheet.kt` / `MediaPanelModel.kt` | `single` kipi (tek seçim, "Seç") + `MediaPanelSelection.only` |
| `ui/AppNav.kt` | Projects çağrısına `createHost` (kaynaklar, metadata, küçük resim, klasör hattı, kodlayıcı listesi) |

**Testler:** `ProjectSuggestionTest` (20), `EncoderCapabilityCheckTest` (8), `CreateProjectFormTest` (13), `TimelineOutputFieldsTest` (4), `ProjectsPresenterTest` (+1: hızlı oluşturma testi `create`'e çevrildi, yazılı-ad/ilk-revizyon testi eklendi), `MediaPanelModelTest` (+1 tek seçim). Görsel düzen **cihazda doğrulanmadı** (§9).

---

## 1. Akış

```
Projects ekranı
  "Yeni proje" (başlıktaki tonlu düğme ya da boş durumdaki dolu düğme)
   └─ Oluşturma sheet'i (RitimSheet Tall, kirli koruma, sabit alt çubukta tek "Oluştur")
        [ Boş proje | Videodan başlat ]           ← AppSegmentedControl
        ├─ Videodan başlat → (video yoksa) medya paneli açılır: Video türü, TEK SEÇİM, başlık "Video seçin",
        │                    alt çubuk "Seç"; Kitaplık + Klasör sekmeleri aynen (klasörden içe aktarılan Kitaplığa girer)
        │     └─ seçim → forma döner: kaynak kartı (küçük resim, ad, "Kaynak: 1080×1920 · 29.97 fps", [Değiştir])
        │                + "Videodan önerilen ayarlar" notları; format alanlarının TAMAMI öneriyle dolar
        ├─ Ad          (varsayılan "İsimsiz proje" numaralı — 1.5 kuralı)
        ├─ En-boy      16:9 · 9:16 · 4:5 · 1:1 · 21:9 · 4:3 · Özel   + Yatay | Dikey
        ├─ Çözünürlük  720p · 1080p · 1440p · 2160p · 4320p   (Özel'de Genişlik × Yükseklik)   "Çıktı: 1920×1080"
        ├─ Kare hızı   23.976 · 24 · 25 · 29.97 · 30 · 50 · 59.94 · 60 · 120
        │     └─ kodlayıcı yetenek uyarısı + "… kullan" önerileri (§5)
        ├─ Teslim      709 SDR | HLG | PQ
        ├─ Ses         48 kHz (salt bilgi)
        ├─ Resim süresi 1 · 2 · 3 · 5 · 10 sn (varsayılan 3)
        └─ Arka plan   siyah · koyu gri · gri · beyaz · kroma yeşil · Özel (#RRGGBB)
   "Oluştur" → ProjectsPresenter.create → repo.create(ad, {timeline}) → Open(id) → timeline açılır, sheet kapanır
```

* **Aşamalar** (`rememberSaveable`): `createProposed` (sheet açık ↔ önerilen ad), `stage` = `FORM` / `PICK`. Form durumu tek bir dizge olarak kaydedilir (`CreateProjectFormCodec`): döndürme ve süreç ölümü girişi korur; bozuk/eski kayıt varsayılanlara düşer (çökme yok).
* Panel ve form **iki ayrı sheet'tir, üst üste değil**: seçim sırasında form sheet'i çizilmez, panel kapanınca (seçimle ya da vazgeçerek) form geri gelir. Videodan başlat seçilip panel boş kapatılırsa kip "Videodan başlat" kalır, kartta "Video seçin" düğmesi ve açıklama görünür, "Oluştur" kapalıdır.
* **Boş proje'ye dönüş:** seçili video bırakılır; format hâlâ o videonun önerisiyle **birebir aynıysa** (dokunulmamış) boş proje varsayılanlarına döner, kullanıcı bir alanı değiştirdiyse format korunur.
* **Video seçimi** formun **format** alanlarının tamamını (en-boy, yön, çözünürlük, fps, teslim) öneriyle değiştirir; ad, resim süresi, arka plan korunur. Video değiştirmek yeni önerinin tamamını yeniden uygular (belgeli karar: kaynak seçmek "bu kaynağa göre ayarla" demektir).
* **Hızlı oluşturma yolu kaldırıldı (karar):** sheet'in varsayılanları zaten boş projedir; "Yeni proje" → "Oluştur" iki dokunuştur. Uzun basışa taşımak gizli bir ikinci yol olurdu (Material düğmelerinde uzun basış yok, keşfedilemez). `ProjectsPresenter.createQuick` silindi, yerine `create(request, baseName)`.
* **Hata:** `Failed(CREATE)` snackbar'ı gösterilir, **sheet açık kalır ve girdi korunur** (yeniden denenebilir). Sheet yalnız `Open` olayında kapanır. Yazım sürerken (`working`) sheet kapatılamaz ve "Oluştur" kapalıdır (çift dokunuş iki proje yapmaz).

## 2. Ad kuralı

* Önerilen ad = `ProjectsRules.numbered(projects_default_name, ekrandaki canlı adlar)` — sheet açılırken.
* Kullanıcı önerilen adı **değiştirmediyse** (`autoNumber`), presenter yazım anında adı **canlı adlara karşı yeniden numaralandırır** (arka arkaya iki oluşturma "İsimsiz proje" + "İsimsiz proje 2" olur; test). Yazılan ad aynen kullanılır (ad benzersizliği kural değildir — 1.5).
* Doğrulama `ProjectNames.normalize`: boş / 100'den uzun / kaydedilemeyen karakter → satır içi hata (1.5'in metinleri), "Oluştur" kapalı.

## 3. Öneri kuralları (`ProjectSuggestion.suggest`)

Girdi `SourceFacts.of(kaynak, metadata kaydı)`: depolanan boyut (kayıtta yoksa metadata `resolution` "WxH"), **etkin dönüş** = `RotationState.effectiveDeg(kapsayıcı yönü (bilinmiyorsa 0), elle dönüş)`, bildirilen fps (yalnız **KNOWN** `fpsNominal`), ölçülen fps (`fpsMeasured`, zaman damgalarından), etiketli transfer (yalnız KNOWN), LOG tanısı. Hiçbir değer tahmin edilmez.

| Alan | Kural | Not (`SuggestionNote`) |
|---|---|---|
| Görünür boyut | depolanan boyut; dönüş 90/270 ise genişlik↔yükseklik | boyut bilinmiyor → boş proje boyutu + `SizeUnknown` |
| En-boy | uzun:kısa oranı, **%3** içinde en yakın standart şekil (16:9, 21:9 = 64:27, 4:3, 5:4, 1:1); yön kaynağınki (kare → yatay) | hiçbiri tutmuyorsa **Özel** = görünür boyut (uzun kenar > 7680 ise oran korunarak 8K'ya küçültülür, çift) + `CustomAspect` |
| Çözünürlük | kaynağın kısa kenarının **karşıladığı en büyük** basamak (kaynak ≥ hedef; %2 pay: 1920×1072 → 1080p) | kısa kenar < 720 → 720p (büyütme) + `BelowSmallestTier` |
| Fps — güvenilir CFR | bildirilen (yoksa ölçülen) hız → en yakın preset (göreli uzaklık; eşitlikte tam sayı). **Rasyonel:** 29.97 → 30000/1001, 23.976 → 24000/1001, 59.94 → 60000/1001 | yalnız ölçülen varsa `RateMeasured` (MCRAW'da kapsayıcı fps anahtarı yok) |
| Fps — VFR | bildirilen ve ölçülen **%1**'den fazla ayrışıyorsa: bildirilen hızın preset'i | `VariableRate` (uyarı rengi) |
| Fps — standart dışı | en yakın preset **%1**'den uzaksa: en yakın **tam sayı** preset (15 → 24, 48 → 50) | `NonStandardRate` |
| Fps — yüksek | > 120 (%1 payla) → 120 | `HighRate` |
| Fps — bilinmiyor | 30 | `RateUnknown` |
| Teslim — RAW | MCRAW → **709 SDR** (HDR otomatik açılmaz) | `RawHdrOptional`: "HDR teslim için HLG/PQ'yu kendiniz seçin" |
| Teslim — Log | LOG tanılı (Mi-Log) → **709 SDR** (etiketten önce gelir) | `LogHdrOptional` |
| Teslim — etiketli | transfer `hlg` → HLG, `st2084`/`pq` → PQ | `HdrTagged` |
| Teslim — diğer | 709 SDR | — |

**Boş proje varsayılanları** (`ProjectFormats.BLANK`): 16:9, 1080p (1920×1080), 30 fps, 709 SDR; resim süresi 3 sn; arka plan siyah.

## 4. Alanlar

| Alan | Değerler | Model / dosya |
|---|---|---|
| Ad | serbest metin | `ProjectMeta.name` |
| En-boy | 16:9, 9:16, 4:5, 1:1, 21:9, 4:3, Özel. Yön düğmesi en-boyu çevirir: 16:9↔9:16, 4:5↔5:4, 21:9↔9:21, 4:3↔3:4 (altı çip dışında kalan çevrilmiş oran seçili ek çip olarak görünür), Özel'de G×Y yer değiştirir; 1:1'de yön kapalı | `output.width/height` (yön boyutlarda — TL-P1 kuralı; `orientationDeg` = 0 yazılır, onu kimse okumuyor) |
| Çözünürlük | 720p…4320p = **kısa kenar**; uzun kenar = kısa × oran — tam ve çiftse aynen (1920, 1440, 1350), değilse **16'nın en yakın katı** (21:9 720p → 1712). Özel: 128–8192 arası **çift** G ve Y (geçersiz metin formata girmez, satır içi hata) | aynı |
| Fps | 23.976, 24, 25, 29.97, 30, 50, 59.94, 60, 120 | `output.withRate(FrameRate)` → `fps` (nominal) + `fpsNum/fpsDen` |
| Teslim | 709 SDR = `rec709/sdr-video/hdr=false`; HLG = `rec2020/hlg/true`; PQ = `rec2020/pq/true` | mevcut `colorSpace/transfer/hdr` |
| Ses | 48 kHz, salt bilgi (`AudioProbe.mixRateHz`) | yazılmaz |
| Resim süresi | 1, 2, 3, 5, 10 sn (varsayılan 3) | `output.stillDurationUs` (yeni) |
| Arka plan | siyah (varsayılan) `#000000`, koyu gri `#333333`, gri `#808080`, beyaz `#FFFFFF`, kroma yeşil `#00B140`, Özel `#RRGGBB` | `output.background` (yeni) |

**Dürüstlük notları** (alan yalnız varsayılan dışındayken gösterilir; TL-P1 "sadece çıktıya ulaşanı sun" kuralının oluşturma için uyarlaması — sahip bu alanları istedi, sheet kaydedileni ve bu sürümde etkisini açıkça söyler):

* **Kesirli fps** (23.976/29.97/59.94): WP 3.0'dan beri **uçtan uca rasyonel** (export PTS, ses, altyazı, oynatma — [RATIONAL_FPS.md](RATIONAL_FPS.md)); not kaldırıldı.
* **HLG/PQ:** kaydedilir; timeline dışa aktarımı bugün `hdr/transfer` okumuyor → "hâlâ 709 SDR üretir" (WP 5.3 renk aşamasını bağladı ama teslim hâlâ SDR Rec.709; HLG/PQ teslimi açık iş — not hem oluşturma hem ayar sheet'inde kalır).
* **Arka plan:** WP 2.5'ten beri önizleme ve export kanvasının boş alanını (FIT/CUSTOM boşluğu, boşluk kareleri) bu renk doldurur; not kaldırıldı.
* **Resim süresi:** resim klipleri `SourceKindRules.IMAGE_CLIPS_ENABLED` açılana dek eklenemez → medya panelinin "Resim klipleri bir sonraki güncellemede" metni bayrak kapalıyken gösterilir (3.2 bayrağı açınca kendiliğinden kalkar).

## 5. Kodlayıcı yetenek kontrolü

* **Arayüz:** `VideoEncoderCaps` (mime, genişlik/yükseklik hizalaması, `supportsSize(w,h)`, `supports(w,h,fps)`); kaynak `EncoderCapsSource`. Cihaz: `AndroidEncoderCaps` — `MediaCodecList(REGULAR_CODECS)` içindeki tüm H.264 (`video/avc`) ve HEVC (`video/hevc`) **kodlayıcıları** (donanım + yazılım), `VideoCapabilities.isSizeSupported` / `areSizeAndRateSupported` (iki yönelim de denenir), süreç başına bir kez yüklenir (IO'da, sheet açılınca). Sorgu hatası → boş liste → "bilinmiyor", asla "desteklenmiyor".
* **Karar** (`EncoderCapabilityCheck.check`, saf):

| Sonuç | Koşul | Gösterim |
|---|---|---|
| `Supported(mimes)` | en az bir kodlayıcı boyutu hizalı ve boyut+hızı destekliyor | hiçbir şey; yalnız HEVC yapabiliyorsa ipucu "dışa aktarırken HEVC seçin" |
| `Unsupported(ALIGNMENT)` | hiçbir kodlayıcının hizalamasına uymuyor | kırmızı kart + öneriler |
| `Unsupported(SIZE)` | hizalı ama hiçbiri bu boyutu yapamıyor (ör. 4320p) | kırmızı kart + öneriler |
| `Unsupported(RATE)` | boyut var, bu hızda yok (ör. 2160p120 yalnız AVC'li cihaz) | kırmızı kart + öneriler |
| `Unknown(beyondCommonLimits)` | liste yok/yükleniyor | yalnız statik sınır aşılırsa (kenar > 8192 ya da piksel hızı > 2160p120) uyarı |

* **Öneriler** ("En yakın desteklenen:", her biri "… kullan" düğmesi → `withFormat`):
  * `sameRate` — aynı hızda en büyük desteklenen boyut: hazır şekilde alt basamaklar (azalan); Özel'de önce kodlayıcı hizalamasına yuvarlanmış aynı boyut, sonra oran korunarak her alt basamağın kısa kenarına ölçeklenmiş boyut.
  * `sameSize` — aynı boyutta, seçilenden düşük en yüksek desteklenen preset hız (rasyonel dahil: 60 yoksa 59.94).
* Kontrol **engellemez** (uyarıdır): proje oluşturulabilir; ayarlar sonradan değiştirilebilir ve dışa aktarma kodlayıcı seçimini kendi planında ayrıca yapar. Özel G/Y geçersizken kontrol gösterilmez.
* "4320p120" gibi uyumsuz kombinasyonlar cihaz listesiyle `SIZE`/`RATE` olarak, liste yoksa statik sınırla anlaşılır uyarı alır.

## 6. Oluşturma planı (`CreateProjectRules.plan`)

1. Doğrulama hatası → `Invalid(errors)` (düğme zaten kapalı).
2. `output` = `ProjectFormat.applyTo(varsayılan output)` + `TimelineOutputFields.withBackground` + `withStillDuration`.
3. Proje = `TimelineWire.defaultProject()` şeritleri (`v` video, `a` ses) + bu output.
4. **Videodan başlat:** `MediaPanelPlanner.plan(proje, VIDEO, [kaynak], playhead 0, hasAudioPair, newId)` — WP 2.3'ün video ekleme kuralı aynen: ilk video şeridinin sonu (= kare 0), süre = `frameCount` (bilinmiyorsa 90 karelik yer tutucu), metadata'da ses **KNOWN-present + gerçek örnekleme hızı** ise linked pair (`CreateProjectRules.hasAudioPair` = TimelineScreen'in AUD-06 kapısı). Kaynak yok / çevrimdışı / id uyuşmuyor → `SourceUnavailable` (kart "Seçilen video artık Kitaplıkta kullanılamıyor", "Oluştur" kapalı).
5. `Ready(CreateProjectRequest(name, autoNumber, project))` → presenter `repo.create(ad, {timeline: encodeSection(project)})` → **tek yazım, revizyon 1** (boş projenin ayrı bir revizyonu yok — PROJECTS_SCREEN.md §8 isteği) → `Open(id)`.

Klip süresi (WP 3.0 ile düzeldi): kaynak süresi **saniye** üzerinden proje ızgarasına çevrilir — `TimelineGeometry.addDuration(kareSayısı, ölçülenFps, durationUs, output.rate)` = round(kare / kaynakFps × proje hızı). 30 fps kaynak 60 fps projede 2× kare alır. Ölçülen fps yoksa `durationUs`'tan (son−ilk pts) türetilir, o da yoksa eski kare sayısı kuralı. Aynı yol: medya paneli, oluşturma sheet'i, paylaşım ile ekleme.

## 7. 2.5 için yeniden kullanılabilir bileşenler

`ui/projects/ProjectFormatPickers.kt` — hepsi **durumsuz** (değer al, seçimi bildir):

| Bileşen | İmza özeti |
|---|---|
| `AspectPicker(choices, selected: AspectChoice?, onPick)` | `null` = Özel; çipler `CreateProjectRules.aspectChoices` |
| `OrientationPicker(orientation, enabled, onPick)` | Yatay/Dikey segmentli |
| `ResolutionPicker(format, customWidthText, customHeightText, widthError, heightError, onTier, onWidth, onHeight)` | basamak çipleri ya da Özel G×Y + "Çıktı: G×Y" |
| `FrameRatePicker(choices, selected, onPick)` | preset çipleri (+ listede olmayan mevcut hız) |
| `DeliveryPicker(selected, onPick)` | 709 SDR/HLG/PQ |
| `StillDurationPicker(seconds, selectedUs, onPick)` | saniye çipleri |
| `BackgroundPicker(presets, rgb, custom, text, error, onPreset, onCustom, onText)` | 48 dp renk düğmeleri + Özel hex |
| `EncoderVerdictCard(verdict, format, onApply)` | uyarı + öneri düğmeleri |
| `FormSectionLabel`, `FormNote` | başlık / not satırı |

Saf taraf: `ProjectFormats.fromOutput(output)` mevcut bir projenin çıktısını forma çevirir (hazır şekil+basamak tam eşleşirse o, değilse Özel); `ProjectFormat.applyTo(output)` geri yazar (extras korunur); `DeliveryProfile.of(output)`; `TimelineOutputFields` okuyucuları. 2.5'te fps değişimi `retime` olmalı (TL-P1 kuralı) — `applyTo` yalnız oluşturma içindir, var olan projede çıplak alan kopyası klipleri yeniden yorumlar.

### 7.1 WP 2.5 — ayar sheet'i (uygulandı)

`TimelineSettingsSheet` kök listesi: En-boy, Çözünürlük, Yön, Fps, Teslim, Arka plan, Resim süresi. Alt sayfalar yukarıdaki seçicileri **olduğu gibi** çizer (kopya yok); seçim alt sayfada kalır (çip seçili görünür), geri oku listeye döner. Model `TimelineSettingsModel.editFor` her seçimi **tek undo adımına** çevirir:

* Fps → `TimelineEdit.RetimeTo(FrameRate)` (rasyonel; saniye korunur, snapshot ile geri alınır).
* En-boy / basamak / yön → `SetOutput` (yalnız boyut). Klip düzenlemesi gerekmez: FIT/FILL her render'da kanvastan yeniden hesaplanır, CUSTOM kanvasa normalize (CLIP_TRANSFORM.md).
* Teslim → `SetOutput` (yalnız `colorSpace/transfer/hdr`); HLG/PQ notu kalır.
* Arka plan → `SetOutput` (`output.background`); Özel hex yalnız **tam** renkte bir adım yazar (tuş başına değil).
* Resim süresi → `SetOutput` (`output.stillDurationUs`); yalnız yeni eklenen resimleri etkiler.
* Özel boyutlu projede çözünürlük sayfası boyutu salt gösterir (Özel G×Y düzenleme bu sheet'te yok — bilinen sınır).

## 8. Şema eklemeleri

`output` nesnesine iki **isteğe bağlı** alan (sürüm artışı yok; [TIMELINE_SCHEMA_V2.md](TIMELINE_SCHEMA_V2.md) §2.2):

```jsonc
"output": { …, "background": "#000000", "stillDurationUs": 3000000 }
```

* D17 kanalıyla taşınır: `TimelineOutput.extras` (WP 1.2'den beri her sürüm okur ve aynen geri yazar); tipli erişim `TimelineOutputFields`. **`TimelineModel.kt` ve `TimelineWire.kt` değişmedi** (paralel W3.2'nin dosyaları).
* Yoksa/yanlış türdeyse varsayılan (siyah, 3 sn) okunur; ham değer kullanıcı alanı ayarlayana dek yerinde kalır. Süre aralığı 0,1–600 sn.
* Yeni projeler iki alanı **her zaman** yazar.

## 9. Cihazda doğrulanacaklar (görsel doğrulanmadı)

* Sheet görünümü (açık/koyu), Tall yükseklik, uzun gövdenin kaydırılması, klavye açıkken ad/G×Y/hex alanları ve sabit "Oluştur" çubuğu (RitimSheet inset sahibi).
* Çip satırlarının (FlowRow) dar ekranda kaydırması; 21:9 ve ek "5:4" çipi; renk düğmeleri (48 dp hedef, seçili kenarlık).
* Videodan başlat: panelin tek seçim davranışı (ikinci dokunuş başkasını seçer), "Seç" düğmesi, Klasör sekmesinden içe aktarılan son dosyanın seçili gelmesi; panel kapanınca forma dönüş ve kart; Değiştir.
* Gerçek kaynaklarla öneri: dikey telefon klibi (yön 90) → 9:16; MCRAW → ölçülen fps notu + RAW HDR ipucu; Mi-Log → Log ipucu; HLG telefon videosu → HLG; VFR telefon videosu (düşük ışık) → VFR uyarısı.
* `MediaCodecList` sonucu: gerçek cihazda 4320p / 2160p120 / 4320p120 uyarıları ve öneri düğmeleri; yükleme süresi (sheet açılışında takılma yok mu).
* Oluştur → timeline yeni projede açılıyor mu; videodan başlatmada klip + bağlı ses başta mı; geri → listede "29.97 fps" vb.; ad numaralandırması.
* Kirli koruma: alan değiştirip scrim/geri/X → "atılsın mı?"; döndürmede form ve aşama korunuyor mu; panel açıkken döndürme.
* Oluşturma hatası (disk dolu benzetimi): snackbar sheet'in altında görünür mü; sheet girdiyle açık kalıyor mu.
* TalkBack: segmentli kip, bölüm başlıkları (heading), çipler, renk düğmeleri ("Siyah", seçili durumu), uyarı kartı ve öneri düğmeleri.

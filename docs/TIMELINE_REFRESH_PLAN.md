# Ritimcraw — Timeline Yenileme Planı

**Dal:** `timeline-new-refresh` · **Taban:** main `b35a9f22` (2 Aralık 2026) · **Durum:** PLAN — henüz kod yok
**Girdiler:** sahip kararları (11 madde), [araştırma raporu](TIMELINE_REFRESH_RESEARCH.md), mevcut kod incelemesi
**Sahip onayı (2 Aralık 2026):** §8'deki tüm varsayılan kararlar **onaylandı**. Lisans konusu **sona bırakıldı** (§2 D13, §4 WP 6.0). Çalışma **otonom süpervizör** ile yürür (§10).
**Kapsam kuralı:** Bu dosyada ve bu çalışmanın tüm çıktılarında yalnızca **Ritimcraw** vardır.

---

## 0. Çalışma kuralları

| Konu | Kural |
| --- | --- |
| Dal akışı | Tüm iş `timeline-new-refresh` dalına birleşir. İşçiler bu daldan ayrılır, süpervizör bu dala merge eder. **main'e dokunulmaz**; sahip beğenirse main'e alınır. Main ilerlerse dal main'den güncellenir (merge). |
| Cihaz testi | **Planın kodu bitene kadar cihazda test gerekmez** (sahip kararı). Her faz yalnızca JVM + masaüstü C++ kapılarıyla "bitti" sayılır. Cihaza bağlı riskler (ses senkronu, HDR, termal, jest hissi) için çekirdek mantık cihazsız test edilebilir yazılır; gerçek cihaz kontrolü **§7 Son cihaz kabul listesi**nde toplanır. |
| Denetim | Sahip: "sıkı denetçilere gerek yok". Süpervizör her iş paketinde (WP) iki kapıyı koşar, riskli mantığı (veri göçü, kaydetme, ses sözleşmesi) **kendisi okur**. Bağımsız denetçi yalnızca veri-bozucu iki WP için tek seferlik, hafif (1.2 göç, 1.1 kaydetme). |
| Kapılar | Her WP öncesi: `JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=… ./gradlew --offline :app:assembleDebug :app:testDebugUnitTest --rerun -Pkotlin.daemon.jvmargs=-Xmx3072m -Dorg.gradle.jvmargs=-Xmx4g` → 0 fail; `bash tools/build-desktop.sh` → 52 SUCCESS (yalnız C++/GL değişen WP'lerde zorunlu, diğerlerinde faz sonunda). |
| Commit | Yazar `kadirjohn <kc4ca@protonmail.com>`. Push yok. WP başına tek atomik commit. |
| APK | Cihaz testi olmadığı için her merge'de APK kurulmaz. Faz 7 sonunda ya da sahip isterse kurulur. Debug paket: `com.kadirjohn.ritimcraw.debug`. |
| Fazlar arası | Her faz sonunda eski proje fixture'ı ve bir MP4 export'u ile **geri dönüş karşılaştırması** (araştırma §4). |

---

## 1. Hedefler ve kapsam dışı

**Hedefler** (sahip kararları):
1. Projects ekranı gerçek proje yönetimi: oluştur, kaydet (render'sız), aç, çoğalt, yeniden adlandır, sil (geri alınabilir). Açılışta **medya var mı kontrolü**; eksik medya için yeniden bağlama.
2. "Proje oluştur" bottom sheet: ilk video seçilirse timeline'a aktarılır; seçilmezse detaylı ayarlar. Ayarlar sonradan değiştirilebilir.
3. Timeline'da güçlü kurgu: klip **döndürme**, proje kadrajından geniş klibi elle **zoom/pan**, kadraj/çözünürlük/fps sonradan değişebilir, resim klipleri, çoklu ses.
4. Ses: video ve ses ayrı açılıp kapanır; **varsayılan 3 ses şeridi**, fazlası eklenebilir (soldaki panel kaydırılarak); üst üste sesler; ses klibine farklı seçenekler.
5. Medya ekleme yalnızca **medya paneli** (bottom sheet) ile: Library + klasör seçip yeni medya.
6. Üst çubukta **Edit** ve **Light**. Light = library klip düzenleyicinin tamamı (Light / Color / Detail / Frame) timeline içinde; ayrı bir "Color penceresi" yok. **Klip başına renk + proje geneli renk**, renk kopyala/yapıştır.
7. **Tam film emülasyonu** (negatif + baskı, grain, halation), Light penceresinde **ve** library klip düzenleyicide.
8. Tüm seçici/form pop-up'ları **alttan sheet** (kısa onaylar dialog kalır).

**Kapsam dışı (bu planda yok):** anahtar kareler (Ken Burns — K'da model rezerve), ducking, ayarlama katmanları, HSL qualifier/maske/power window, hareket takibi, OTIO/FCPXML çift yönlü takas (Faz 7'de yalnız opsiyonel pilot), HDR teslimin cihaz doğrulaması (Faz 6 sonu, ayrı), ses hız/pitch DSP.

---

## 2. Karar günlüğü

Araştırmadan alınanlar **A**, araştırmadan **bilinçli sapmalar S**, bu plan için varsayımlar **V**.

| # | Karar | Gerekçe |
| --- | --- | --- |
| D1 (A) | Proje başına atomik `project.json` + türetilen proje indeksi; Room yok. İndeks kaybolursa dizin taranarak yeniden kurulur. | Araştırma A. İki yetkili kayıt (JSON + DB) riskinden kaçınılır. |
| D2 (**S**) | **Çalışma renk uzayı değişmez: DaVinci Wide Gamut lineer → DaVinci Intermediate** (mevcut `COLOR_MODEL_V2_PLAN.md` K1-A, sahip kararı D2). Araştırmanın ACEScg/ACEScct önerisi **uygulanmaz**. | Mevcut tüm renk düğümleri, OpenDRT girişi ve kayıtlı düzenlemeler DI/DWG'ye göre. ACES'e geçmek mevcut her düzenlemeyi görsel olarak kaydırır. Çift dönüşüm kontrolleri (J) ve golden frame fikri korunur. |
| D3 (A) | Library grade'i timeline'a eklenirken **klibe değer olarak kopyalanır** (snapshot). Aynı asset'ten iki klip bağımsız renk taşır. **"Library rengini yeniden al"** komutu. | Araştırma H. Sahip kararı: klip başına renk. |
| D4 (A) | İşlem sırası: decode + giriş dönüşümü → klip grading → klip film + uzamsal → frame/transform + kompozit → **proje grading/film** → **tek** çıkış dönüşümü. | Araştırma H. Çıkış dönüşümü iki kez uygulanmaz. |
| D5 (A) | Klip filmi ile proje filmi birlikte varsa **klip filmi kazanır** (çift negatif/baskı simülasyonu yok). | Araştırma I. |
| D6 (A) | Ses: önizleme ve export için **tek blok tabanlı PCM mixer**; önizleme saati `AudioTrack.getTimestamp`; export PTS'i örnek indeksinden. İlk milestone **sesli MP4 export** (şu an export'ta ses yok). | Araştırma D. |
| D7 (**V**) | **Zaman modeli:** mevcut kare-gridi (proje fps'inde `FrameRange`) korunur; yeniden yazılmaz. Fps'e **rasyonel (pay/payda) alan** eklenir (`23.976`, `29.97`, `59.94`); ses ve altyazı µs olarak kalır. `retime` (TL-P1) rasyonel fps ile çalışacak şekilde genişletilir. Tam rasyonel zamana geçiş **yapılmaz**. | 4900 testli kare-gridi modeli sağlam; araştırmanın rasyonel zamanı fayda/risk açısından bu planda aşırı. 29.97/23.976 desteği rasyonel fps ile elde edilir. WP 3.0'da maliyet küçükse yapılır, değilse bu presetler gizli kalır. |
| D8 (**V**) | Resim klibi varsayılan süresi **3 sn** (araştırma önerisi, proje ayarında değişir). | Sahip bir değer vermedi; araştırmaya uyuldu. |
| D9 (**V**) | Ses şeridi: varsayılan **3 görünür**, **üst sınır 8** (başlangıç mühendislik sınırı; 3/6/8 aktif kaynak testi cihaz aşamasında). | Araştırma "evrensel sınır bulunamadı" diyor; 8 makul başlangıç. Sahip "3'ten sonrası da eklenebilsin" dedi. |
| D10 (A) | Light = **geniş pencere/sheet**, önizleme pencere içinde görünür; kısa yatay ekranda tam ekran, tablette yan panel. Sekmeler library ile aynı: Light / Color / Detail / Frame. Üstte **Klip / Proje** kapsam seçici. | Araştırma M + sahip kararı. |
| D11 (A) | Timeline'a medya yalnızca **Library üzerinden** eklenir; klasör/dosya seçimi **önce Library girdisi** oluşturur. | Araştırma L + sahip kararı 7. |
| D12 (A) | Film: **spektral referans masaüstünde sabitlenir**, mobilde per-pixel kısım tablolanır, grain/halation ayrı GPU pass. **Lisans kararı sona bırakıldı (D13)**: GPL-3.0 kod / CC BY-SA veri; veri paketi hiçbir derlemeye gömülmez. | Araştırma I. Ritimcraw'ın mevcut OpenDRT GPL-3.0-or-later portu da aynı envantere girer. |
| D13 (**güncel**) | **Lisans kararı sona bırakıldı** (sahip, 2 Aralık). Film **kodu/arayüzü** ve GPU geçişleri yazılır; **film veri paketi APK'ya gömülmez** — profil/tablo verisi ayrı, isteğe bağlı bir paketten yüklenir ve **hiçbir sürümde bundle edilmez** (debug dahil), lisans yolu seçilene kadar. Gerçek stok verisi yalnız yerel geliştirme makinesinde, repoya girmeden test edilir. Lisans yolu (§8 Q4) tüm fazlar bittikten sonra tek kez sorulur. | Kod yazımı lisans kararını beklemeden ilerler; yükümlülük doğuran dağıtım kararı ertelenir. |
| D14 (**S**, Faz 0 bulgusu) | **Timeline export'unda renk bugün yalnız düz `GradeK` izdüşümüdür** (düğüm zinciri, OpenDRT çıkışı, pozlama anahtar kareleri uygulanmıyor; `AppNav.kt:584` + `TimelineMp4Exporter.kt:475-528`) ve grade kaynak bazlı + canlı. Faz 5.1 göçünde eski klipler **tam v2 snapshot**'ına (düğümler + çıkış dönüşümü) taşınır — yani timeline export'u library'de görünenle **aynı** olur (sahibin hedefi); eski export çıktısından farklı olabilir ve bu bilinçli bir düzeltmedir. Değişiklik son mesajda bildirilir. | Faz 0 envanteri (docs/TIMELINE_REFRESH_INVENTORY.md). Sahip "library'deki renk timeline'a yansısın" dedi. |
| D15 (V, Faz 0 bulgusu) | **Ses çekirdeği Kotlin'de** (mevcut `AudioMixer` genişletilir; JNI yok): durumlu bantsınırlı resampler, downmix matrisi, lookahead limiter, bloklu akış. C++ çekirdeğindeki hazır resampler/downmix/limiter yalnız **algoritma referansı**. Konvansiyonlar: stereo kaynak merkez pozisyonda **kazanç kaybetmez** (denge yasası); mono kaynak sabit-güç pan ile stereo'ya; 5.1/7.1 → ITU downmix. Her şey JVM'de test edilebilir (cihazsız). | Mevcut mixer açıkları (bellekte tüm PCM, −3 dB stereo, limiter/dither yok, durumsuz resampler, mute/solo yok). Cihaz testi sona kaldığı için çekirdek tamamen host-testli olmalı. |
| D16 (S, Faz 0 bulgusu) | **WP 1.0 eklendi:** uygulama bugün **geçersiz JSON** yazıyor (`ProjectJson.quote`, `GradeStore.quote`, `SourceRepository.jsonString` kontrol karakterlerini kaçışlamıyor; tek doğru yazıcı `SubtitleCueWire.quote`) ve geçerli bir dosya ilk ilgisiz store yazımında geçersize dönüyor. Faz 1.1'den önce tek doğru `quote`. Okuyucular kaçışı zaten çözdüğü için geriye uyumlu. | Faz 0 bulgusu. Proje dosyası artık birincil kayıt olacağı için yazıcı doğruluğu şart. |
| D17 (V, Faz 0 bulgusu) | **Okuma toleransı (WP 1.2/3.x):** bilinmeyen `TrackKind`/kaynak türü veya ters klip aralığı bugün bütün timeline'ı sessizce boş varsayılana düşürüyor ve sonraki kayıt dosyayı boşla EZİYOR; `parseSources2` bilinmeyen türü MCRAW yapıyor; bilinmeyen alanlar kayboluyor. Yeni proje dosyası: satır-toleranslı okuma, bilinmeyen tür/alan **korunur** (round-trip), gelecek şema **salt okunur**, proje başına kendi `schemaVersion`'ı. Göç yetim kayıtları (sarkan `linkedAudioId`, yetim metadata/export satırı) **sessizce düzeltmez**, raporlar. | Faz 0 envanteri §Faz 1 uyarıları. |
---

## 3. Hedef mimari (özet)

```
Library (global, değişmez):  Asset(id=sourceId, kind VIDEO|MCRAW|AUDIO|IMAGE, meta, thumb/waveform)
        ▲  referans (assetId)
Project (proje başına dosya):
  ProjectMeta(id, ad, tarihler, revision, şema sürümü)
  Output(width,height,fps(rasyonel),orientation, teslim profili 709|HLG|PQ, ses 48k, still süresi, arka plan)
  Tracks[](id, kind, index, name, muted, hidden, solo, locked)
  Clips[](id, trackId, assetId, sourceRange, timelineRange, linkId?,
          kind: VIDEO|STILL|AUDIO,
          gradeSnapshot (ClipGradeV2 değeri + sürüm),   ← Faz 5
          transform (mode fit|fill|custom, kaynak yönü, crop, anchor, pos, scale, rot, flip), ← Faz 3
          filmSpec?,                                      ← Faz 6
          audio: gain, pan, fadeIn/out, …)
  ProjectGrade (düğüm grafiği) + ProjectFilm?             ← Faz 5/6
  MediaManifest (asset parmak izi: ad, boyut, süre, hash, son değişim) ← durum kontrolü/relink
```

**Render grafiği (önizleme ve export aynı):** kaynak → giriş dönüşümü (DWG/DI) → klip düğümleri → klip film → transform/kompozit (proje kanvası) → proje düğümleri/film → **çıkış dönüşümü (OpenDRT veya legacy)** → ekran/encoder.

**Ses:** `PcmSource` (MediaExtractor+MediaCodec) → bloklu resampler → klip kazancı/pan/fade → şerit kazancı/mute/solo → toplama → limiter → (a) `AudioTrack` stream (önizleme, saat kaynağı) / (b) AAC encoder → `MediaMuxer` (export).

**UI:** Üst çubuk `Edit | Light`; Edit: mevcut timeline + medya paneli + şerit başlıkları; Light: geniş sheet, library düzenleyicinin ortak bileşenleri.

---

## 4. Fazlar

Boyut: **S** (≤1 işçi, küçük) · **M** · **L**. Risk: ▲ düşük · ▲▲ orta · ▲▲▲ yüksek.

### Faz 0 — Envanter, referans ve temel çizgi *(paralel yapılabilir, kodu az)*

| WP | İş | Çıktı | Boyut/Risk |
| --- | --- | --- | --- |
| 0.1 | Mevcut `project.json` şeması ve grade serileştirmesi envanteri | `docs/TIMELINE_REFRESH_INVENTORY.md`: bölümler (sources, metadata, timeline, grades, audio…), alan listesi, LUT/tonemap serileştirme | S ▲ |
| 0.2 | **Gerçek proje fixture'ları**: cihazdaki gerçek `project.json`'dan (anonimleştirilmiş) eski sürüm örnekleri | `app/src/test/resources/fixtures/` (v1 örnekleri) | S ▲ |
| 0.3 | **Golden frame çerçevesi:** küçük sabit kaynak + sabit grade → bilinen çıktı karesi (masaüstü C++ parite süitine eklenir); renk değişikliklerinde regresyon yakalar | `core/tests/` golden + karşılaştırma yardımcıları | M ▲▲ |
| 0.4 | **Lisans envanteri:** APK'ya giren GPL/CC/Apache bileşenleri (OpenDRT portu, motioncam-decoder, vb.) + film için seçenek notu | `docs/LICENSE_INVENTORY.md` | S ▲ |
| 0.5 | **Mixer sözleşme denetimi:** mevcut saf `AudioMixer/AudioPlan` (PCM biçimi, trim, resample durumu, gain/pan, blok sınırları) iki tüketici için yeterli mi; açıklar listesi | kısa not + eksik testler | S ▲ |

**Kabul:** belgeler + fixture'lar + golden altyapısı main kapılarını bozmadan dalda.

### Faz 1 — Çoklu proje, kalıcılık, göç *(her şeyin temeli)*

| WP | İş | Ana dosyalar | Boyut/Risk |
| --- | --- | --- | --- |
| 1.0 | **Tek doğru JSON `quote`** (D16): `ProjectJson.quote`, `GradeStore.quote`, `SourceRepository.jsonString` ve benzerleri kontrol karakterlerini (`\n \r \t \b \f`, `\u00XX`) kaçışlar; tek ortak yazıcıya birleştirilir; geçerli dosya ilgisiz store yazımından sonra geçerli kalır; `ProjectFixturesTest`'teki iki `known_issue_*` testi ters çevrilir | `ProjectJson.kt`, `GradeStore.kt`, `SourceRepository.kt` | S ▲▲ |
| 1.1 | **ProjectRepository:** `files/projects/<id>/project.json`, atomik yazma (`AtomicFile`), revision, tek yazıcı + birleştirme (500 ms) + açık Kaydet kuyruğu boşaltır; `index.json` türetilir/yeniden kurulur; liste/oluştur/aç/kaydet/**kopya olarak kaydet**/yeniden adlandır/**soft-delete+geri al** | yeni `data/project2/` (ProjectId, ProjectMeta, ProjectRepository, ProjectIndex) | M ▲▲▲ |
| 1.2 | **Şema v2 + göç (D17: satır-toleranslı okuma, bilinmeyen tür/alan korunur, yetim kayıtlar raporlanır):** timeline şemasına alanlar (Track bayrakları: ad/muted/hidden/solo/locked; Clip: kind, linkId, boş `grade`/`transform` yer tutucuları; Output: rasyonel fps) — **tek seferde** sürüm artışı; eski tek `project.json` timeline bölümü → **"İsimsiz proje"** (idempotent, kararlı göç kimliği, doğrula, işaretle, eski dosyayı koru) | `TimelineModel.kt`, `TimelineStore.kt` (parse/render), `ProjectMigrations`, yeni göç sınıfı | M ▲▲▲ |
| 1.3 | **TimelineStore'u proje kimliğine bağla:** library/grades/metadata bölümleri global `project.json`'da kalır (library DB); yalnız **timeline** bölümü projeye taşınır. `AppNav`: `openTimeline(projectId)` | `TimelineStore`, `AppNav` (ince) | M ▲▲ |
| 1.4 | **Medya manifesti + durum denetleyici:** asset parmak izi (ad, boyut, süre, örneklenmiş hash), açılışta sınırlı eşzamanlılıkla durumlar **Kontrol ediliyor / Hazır / Erişim gerekli / Bulunamadı / Farklı dosya / Geçici ulaşılamıyor** | `data/project2/MediaCheck.kt` | M ▲▲ |
| 1.5 | **Projects ekranı:** liste (poster, ad, tarih, süre, durum rozeti), "Yeni proje" (şimdilik hızlı oluştur; sheet Faz 2), satır menüsü (yeniden adlandır / çoğalt / sil + Geri al snackbar), boş durum | `ui/projects/ProjectsScreen.kt` (yeniden yazılır) | M ▲▲ |
| 1.6 | **Timeline'da eksik medya:** klipte çevrimdışı gösterimi (süre/kurgu korunur), banner, export öncesi eksik kaynak listesi | `TimelineScreen`/`TimelineSurface` küçük | S ▲ |

**Kabul testleri:** çöküş simülasyonu (tmp dosya yarıda → sağlam yedek açılır); göç idempotent; eski fixture "İsimsiz proje" olarak açılır ve **timeline içeriği birebir eşit**; indeks silinirse yeniden kurulur; soft-delete/geri al; revision artışı; gelecek şema → salt okunur hata.

### Faz 2 — Ortak sheet, proje oluşturma formu, medya paneli, yeni kaynak türleri

| WP | İş | Ana dosyalar | Boyut/Risk |
| --- | --- | --- | --- |
| 2.1 | **`RitimSheet` ortak kabuğu:** başlık, görünür kapat/geri, çok sayfalı yığın (alt sayfa → geri), sabit alt eylem çubuğu, IME/insets tek sahip, "kirli form kapanma koruması", odak geri dönüşü. Mevcut `TimelineSettingsSheet`, `CaptionSheet`, `AudioSettingsSheet` ve paylaşım diyalogları (çoklu paylaşım onayı, önizleme şeridi) bu kabuğa taşınır; **kısa onaylar dialog kalır** | yeni `ui/components/RitimSheet.kt` + taşımalar | M ▲▲ |
| 2.2 | **Yeni kaynak türleri:** `SourceKind` += `AUDIO`, `IMAGE` (wire adları, göç güvenli); ShareIntents bayt kapısına ses/resim imzaları; metadata probe (ses: süre/örnekleme/kanal; resim: boyut/EXIF yönü); küçük resim (resim decode, ses ikonu); library satır/rozet/filtre | `data/SourceRepository.kt`, `ShareIntents.kt`, `MetadataExtractor`, `ClipThumbnails`, `LibraryScreen` | L ▲▲▲ |
| 2.3 | **Medya paneli (sheet):** timeline "+" → tür seçimi **Video / Ses / Resim** (uzun basış son türe hızlı yol) → filtreli Library listesi/ızgarası; sekmeler **Library / Klasör**; arama; çoklu seçim; **"Projede"** rozeti (tekrar eklemeyi engellemez); çevrimdışı öğeler eklenemez + relink; **Klasörden ekle** = mevcut klasör içe aktarma akışı, sonuç **önce Library**'ye girer. Eski `TimelineAddDialog` kaldırılır | `ui/timeline/MediaPanel*.kt`, mevcut `FolderImportBrowser` yeniden kullanımı | L ▲▲ |
| 2.4 | **Proje oluşturma sheet'i:** iki giriş — **Videodan başlat** (medya paneli video filtresi → seçilen klibin önerisi) / **Boş proje**. Tek form, tek "Oluştur". Saf `ProjectSuggestion` (kaynağın görünür boyutu, rotation, güvenilir CFR→rasyonel preset, **VFR uyarısı**, HDR/Log önerisi — Log/RAW için HDR teslimi otomatik açılmaz). Ayarlar: ad, **en-boy** (16:9, 9:16, 4:5, 1:1, 21:9, 4:3, özel), çözünürlük (720p–4320p, kadrajdan türetilir, encoder hizalaması + `MediaCodecList` yetenek kontrolü), **fps** (23.976/24/25/29.97/30/50/59.94/60/120), yön, **teslim profili** (709 SDR / HLG / PQ), ses 48 kHz, **resim süresi (3 sn)**, arka plan rengi | `ui/projects/CreateProjectSheet.kt`, `ProjectSuggestion.kt` (saf) | L ▲▲ |
| 2.5 | **Ayarları sonradan değiştirme:** mevcut TL-P1 ayar sayfası yeni alanlarla genişler (en-boy, teslim profili, arka plan, still süresi); fps değişimi `retime` (rasyonel) | `TimelineSettingsSheet/Model`, `TimelineOps.retime` | M ▲▲ |
| 2.6 | **Relink akışı (sheet):** tek/toplu; seçilen klasörü bir kez indeksle, benzersiz eşleşme öner (ad+boyut+süre → örneklenmiş hash → tam SHA-256 isteğe bağlı), çakışmaları göster, asset kimliği sabit kalır | `data/project2/Relink.kt`, UI | M ▲▲ |

**Kabul:** ProjectSuggestion tablo testleri (rotation 90/270 eksen değişimi, VFR/CFR, HDR/Log); asset kind göçü; relink eşleştirme testleri; panel liste mantığı (filtre/rozet/offline) saf testlerle.

### Faz 3 — Şerit modeli, resim klipleri, klip dönüşümü, tuval tabanlı önizleme

| WP | İş | Ana dosyalar | Boyut/Risk |
| --- | --- | --- | --- |
| 3.0 | **Rasyonel fps:** `TimelineOutput.fps` → (num,den) uyumlu değer sınıfı; cetvel/etiket (`majorStepFramesFor`), export planı, `AudioPlan` fps kullanımları, `retime` | çok dosya, küçük her biri | M ▲▲ (maliyet büyükse 23.976/29.97 gizli kalır — D7) |
| 3.1 | **Şerit modeli ve UI:** `TimelineEdit` += `AddTrack/SetTrackFlags/ReorderTrack/DeleteTrack/RenameTrack` (undo'lu); şerit başlıklarında **göz (video gizle)** ve **hoparlör (sessiz)** (48 dp, durum semantiği), **Solo** menüde; **varsayılan 3 ses şeridi görünür**, başlık sütunu + satırlar **aynı dikey scroll state**, `1–3 / 5` göstergesi, 4. ve sonrası için soldaki panel kaydırılır; uzun basış menüsü (ad, kilit, sil); "Ses şeritleri" erişilebilir liste | `TimelineSurface.kt` (başlık sütunu), `TimelineEdit/Ops`, yeni `TrackHeader.kt` | L ▲▲▲ |
| 3.2 | **Resim klipleri:** `ClipKind.STILL` (kaynak süresi sınırı yok, trim/uzat/split/duplicate), `TimelinePreviewPlan`/export'ta doku kaynağı, EXIF yönü bir kez normalize, `ImageDecoder.setTargetSize` + `inSampleSize` bellek sınırı | `TimelineModel`, `TimelinePreviewPlan`, `TimelineMp4Exporter`, görsel decode yardımcısı | L ▲▲▲ |
| 3.3 | **ClipTransform + proje kanvası render'ı:** parametrik model (`mode fit/fill/custom`, kaynak yönü/mirror, crop, anchor, normalize position, scale, rotation, flip); **tek GL fonksiyonu** (önizleme + export); **önizleme artık proje kanvasını** (proje en-boy oranı, letterbox/taşma) çizer — şu an `ContentScale.Fit` ile ham kaynak karesi gösterir, çıktı kırpması görünmez (TL-P1 denetim bulgusu); proje kadrajı değişince Fit/Fill otomatik yeniden hesap, Custom anchor+pan/zoom korur; çift orientation koruması | `TimelinePreviewPlan`, GL tarafı (`GlesShaderSources`, `GlesPreviewSession`), `TimelineMp4Exporter` | L ▲▲▲ |
| 3.4 | **Frame modu etkileşimi:** seçili klipte önizleme üstünde pan/pinch/rotate jestleri (timeline jestleriyle çakışma kuralı: jest başlangıç bölgesine kilit, iki parmak merkez zoom), merkez/kenar/yatay-dikey snap, taşma overlay'i, sayısal giriş + sıfırla + "Orijinale dön", 90° hızlı döndür, flip X/Y | `ui/timeline/FrameMode*.kt` | M ▲▲ |
| 3.5 | **Render grafiği sözleşmesi:** "klip-sonrası / kompozit-sonrası" aşamalarını adlandıran küçük arayüz (Faz 5'in proje renk aşaması ve Faz 6 film bu noktaya takılır); şimdilik boş aşamalar | küçük | S ▲ |

**Kabul:** saf matris testleri (fit/fill, 2.39:1→16:9, 9:16→16:9, rotation 90/270, flip, kadraj değişimi sonrası); golden kare (rotated + fill); resim EXIF 8 yön fixture; şerit işlemleri undo; hit-test/jest sınıflandırma testleri.

### Faz 4 — Ses *(Faz 3 ile paralel; yalnızca Faz 1'e bağlı)*

| WP | İş | Ana dosyalar | Boyut/Risk |
| --- | --- | --- | --- |
| 4.1 | **PCM çekirdeği (D15: Kotlin, JNI yok; stereo kazanç kaybetmez; bloklu akış, durumlu resampler, limiter):** `PcmSource` (MediaExtractor+MediaCodec, blok API, trim/priming bilgisi), durumlu resampler (44.1/48/96 kHz), mono→stereo / downmix matrisi, **ortak mixer** (mevcut `AudioMixer/AudioPlan` genişletilir); PTS fixture; belleğe tüm PCM alınmaz (ring + sınırlı decoder havuzu) | `data/timeline/Audio*.kt`, yeni `PcmSource` | L ▲▲▲ |
| 4.2 | **Sesli MP4 export (İLK MILESTONE):** offline mix → AAC-LC → `MediaMuxer` (iki track); PTS `floor(sampleIndex×1e6/rate)`; In/Out aralığı ve proje sonu kuralı; limiter + headroom; export iptali; videonun **kendi (linked) sesi** de girer. *Not: bugün export'ta hiç ses yok* | `TimelineMp4Exporter`, `TimelineExport` (`audioSkipped` kalkar) | L ▲▲▲ |
| 4.3 | **Şerit/klip ses semantiği:** mute/solo/volume/pan/fade (solo varken mute'lu şerit sessiz), linked A/V (aynı `linkId`, ayrı clipId; **Sesi ayır** → bağımsız klip, çift ses yok; ses yarısı başka şeride taşınabilir; kilitli karşı şeritte uyarı) | `TimelineOps/Edit`, `AudioPlan` | M ▲▲ |
| 4.4 | **Gerçek zamanlı önizleme mixer'ı:** tek `AudioTrack(MODE_STREAM)` sink; saat = `getTimestamp` (yoksa tahmin); seek/pause/route/audio-focus; video kareleri bu saatten seçilir; ses cihazı yoksa monotonik saat | `ui/timeline` playback, `EditorAudioPlayback` yerine/yanına | L ▲▲▲ |
| 4.5 | **Waveform:** akışta min/max kutuları + ikili birleştirmeli zoom piramidi, asset parmak izine bağlı önbellek, ses klibinde ve linked video'nun ses lane'inde çizim | `data/audio/Waveform*.kt`, `TimelineSurface` | M ▲▲ |
| 4.6 | **Ses klibi seçenekleri (sheet) + ses ekleme:** ses klibine dokununca farklı araç çubuğu (seviye, pan, fade in/out, ayır, kaynağı değiştir, sil); "Ses ekle" medya panelinden; ses şeridi başlığına dokununca ekleme sheet'i | `TimelineToolbarModel`, sheet | M ▲▲ |
| 4.7 | **İçe aktarma biçim matrisi:** mp3/aac/m4a/wav/flac/ogg/opus için probe sınıfı + uzantı/MIME ön filtresi + gerçek extractor/codec denemesi; süre metadata'sı boşsa örneklerden türet | `data/audio/AudioProbe.kt` | M ▲▲ |

**Kabul (cihazsız):** mixer blok matematiği (örnek-tam, eşit hızda birebir geçiş), resampler durum sürekliliği, PTS fixture, solo/mute kuralları, linked A/V düzenleme testleri, waveform piramidi testleri. **Gerçek A/V senkron ve codec davranışı §7 cihaz listesinde.**

### Faz 5 — Klip + proje renk, Edit/Light, kopyala/yapıştır *(Faz 3'e bağlı)*

| WP | İş | Ana dosyalar | Boyut/Risk |
| --- | --- | --- | --- |
| 5.1 | **Klip renk snapshot'ı (D14: eski klipler TAM v2 snapshot'a göç eder; timeline export = library görünümü):** klip `ClipGradeV2` değerini + sürüm taşır; timeline'a ekleme anında Library grade'i kopyalanır; **"Library rengini yeniden al"**; eski kaynak-bazlı export grade'i → klip snapshot'ına **göç** (mümkünse; ayrıştırılamayan eski çıkış dönüşümü için legacy renderer sürümü); eksik LUT/film sürümü açılışta bildirilir | `TimelineModel/Store`, `data/grade2/ClipGradeV2.kt` | L ▲▲▲ |
| 5.2 | **Proje grade'i:** klip renginden sonra çalışan düğüm grafiği (proje seviyesi), bypass anahtarları (klip / proje), **tek çıkış dönüşümü** (çift uygulama yok) | `TimelineModel`, render grafiği (3.5) | M ▲▲▲ |
| 5.3 | **Önizleme/export'ta renk uygulama:** `NeutralGrade` kalkar; klip başına `GradeK` önizleme render'ına verilir; proje grade'i kompozit sonrası geçişte; canlı etkileşimde analitik shader, sabit zincirde 3D LUT bake (33³ başlangıç, 65³ referans); önbellek anahtarı (düğüm sürümü/sırası/ayarlar/LUT hash/çalışma uzayı/bake modu) | `GlesPreviewSession`, `TimelineMp4Exporter` | L ▲▲▲ |
| 5.4 | **Ortak renk düzenleyici bileşenleri:** 7.4k satırlık `ClipEditorScreen`'den Light/Color/Detail/Frame **panel içeriklerini durumsuz bileşenlere çıkar**, `GradeEditorState` arayüzü (kapsam: Library-klip / Timeline-klip / Proje); library düzenleyici **aynı bileşenleri** kullanır — **library davranışı değişmez** (regresyon testleri) | `ui/editor/*` (büyük refactor, adım adım) | L ▲▲▲ |
| 5.5 | **Edit/Light modları ve Light penceresi:** üst çubuk `Edit | Light`; Light geniş sheet/panel (önizleme içinde görünür), sekmeler Light/Color/Detail/Frame, üstte **Klip / Proje** kapsam seçici + seçili node + bypass; kısa yatay ekranda tam ekran, tablette yan panel; sekme başına **tek araç seçici + bir ana kontrol grubu** (sürekli kaydırma ve kalabalık sekme yok); Frame sekmesinde önizleme jesti (3.4) | `ui/timeline/LightMode*.kt` | L ▲▲▲ |
| 5.6 | **Renk kopyala/yapıştır:** "Rengi kopyala" (node sırası, color/WB/curve/LUT/film değerleri; frame/stab/detail/ses ayrı kapsam), belirli node'ları yapıştır, "seçili/tüm kliplere uygula" tek undo; **split sonrası iki klip aynı snapshot'ı alır** | `GradeClipboard.kt` (var), timeline ops | M ▲▲ |
| 5.7 | **Birleşik undo:** tek proje komut geçmişi (timeline + renk + kadraj); slider sürüşü tek işlem, ayrık node işlemi ayrı; Library kendi geçmişini korur | `TimelineHistory`, `GradeHistory` köprüsü | M ▲▲ |
| 5.8 | **Library'ye tekerlek/film girişi hazırlığı:** library düzenleyicide aynı bileşenlerin yeni özellikleri (film Faz 6) otomatik gelir; ek iş yok, burada yalnız kontrol listesi | — | S ▲ |

**Kabul:** golden kareler (klip rengi / proje rengi / bypass / çift çıkış dönüşümü yok); göç: eski export ile göç edilmiş export görsel karşılaştırma (golden); copy/paste ve split-miras testleri; library editör regresyon testleri (mevcut ~4900 test + yeni).

### Faz 6 — Film emülasyonu *(Faz 5'e + lisans kararına bağlı)*

| WP | İş | Boyut/Risk |
| --- | --- | --- |
| 6.0 | **Lisans kararı ERTELENDİ** (D13): kod ve arayüz yazılır; film veri paketi **hiçbir derlemeye gömülmez**; paket yükleyici/manifest hazırlanır. Lisans yolu tüm fazlar bitince sahibe tek soruyla sorulur. | atlandı |
| 6.1 | **Masaüstü referans:** açık kaynak spektral film simülasyonunun sabit sürümü (commit) kurulur; seçilen stok çiftleri için referans çıktı ve golden patch'ler; HDR/SDR gri+doygun patch seti | M ▲▲ |
| 6.2 | **Tablo üretim araç zinciri** (APK dışı, masaüstü araç): film+baskı çiftleri için per-pixel tablolar/LUT + manifest (kaynak, sürüm, hash, lisans, giriş/çıkış uzayı); paket biçimi + yükleme (ilk pakette sınırlı doğrulanmış çift, kalanı isteğe bağlı indirme/yükleme) | L ▲▲▲ |
| 6.3 | **GPU per-pixel aşaması:** tablolardan film pozlama→negatif→baskı→tarama; giriş: DWG/DI'den profilin lineer giriş primaries'ine dönüşüm (D2), `inputSpace/outputSpace/outputReference` kaydı; çıkışta çift tonemap yok | L ▲▲▲ |
| 6.4 | **Uzamsal geçişler:** halation/diffusion (Gauss piramidi, yarım/çeyrek çözünürlük), **grain** (sabit `filmSeed`+kare idx+koordinat → pause/seek/export'ta deterministik; preview çözünürlüğünden bağımsız fiziksel ölçek) | L ▲▲▲ |
| 6.5 | **Film modeli + zincir konumu:** `FilmSpec` (negatif, baskı, strength, ileri: exposure/grain/halation/diffusion); klip filmi + proje filmi (**klip kazanır**, D5); display-rendered baskı preset'i için ayrı çıkış profili seçeneği | M ▲▲ |
| 6.6 | **Film seçici UI (Light → Color sekmesi):** önizlemeli kart tarayıcısı (görünür kartlar öncelikli, düşük çözünürlük, 1–2 arka plan işi, kaydırınca iptal, önbellek anahtarı frame/asset+grade hash+stok çifti+sürüm), Film/Baskı/Strength ana kontroller; **library klip düzenleyicide aynı bileşen** | L ▲▲ |
| 6.7 | **Performans:** önizleme proxy (720p/1080p) hedefi, export saniye oranı raporu, bellek tepe noktası; HDR teslim ayrı bayrak (cihaz aşamasında) | M ▲▲ |

**Kabul (cihazsız):** golden patch karşılaştırmaları (referans vs mobil tablo, ΔE tolerans), grain determinizmi testi, zincir-sırası testi (çift tonemap yok), film kartı önbellek mantığı testleri.

### Faz 7 — Sağlamlaştırma ve ana dala hazırlık

| WP | İş |
| --- | --- |
| 7.1 | **Proje arşivi** (`.ritimproj` = zip: `manifest.json`, `project.json`, poster; boyut/giriş sınırı; özel LUT/film için hash+sürüm+lisans kaydı) içe/dışa aktarma |
| 7.2 | Erişilebilirlik geçişi (TalkBack: şerit başlıkları, sheet odak, trim eylemleri, Light kontrolleri), büyük yazı ölçeği |
| 7.3 | Geri dönüş karşılaştırmaları: eski proje fixture'ları, sesli MP4, renkli RAW; göç ve export golden'ları |
| 7.4 | Lisans ekranı/NOTICE güncellemesi (Faz 6 kararına göre), `docs/` güncel |
| 7.5 | *(opsiyonel)* OTIO dışa aktarma pilotu (mevcut `OtioExport.kt` temel) |
| 7.6 | **Sahip cihaz kabul turu** (§7) → sahip onayı → main'e alma kararı |

---

## 5. Sıralama ve paralellik

```
Faz 0 (paralel, küçük) ──► Faz 1 ──┬─► Faz 2 ──┐
                                   ├─► Faz 4 (ses; 4.1/4.2 hemen) ──┐
                                   └─► Faz 3 (3.0, 3.1, 3.2→2.2'ye bağlı; 3.3/3.4) ─► Faz 5 ─► Faz 6 ─► Faz 7
```

- **Hemen başlayabilir:** Faz 0 (hepsi), sonra Faz 1.1–1.2 (seri), Faz 4.1/4.5 (Faz 1'e çok az bağımlı; PCM çekirdeği ve waveform kendi dosyalarında).
- **Seri zorunlu:** 1.1 → 1.2 → 1.3 (şema + depo + bağlama). 3.3 → 3.5 → 5.2/5.3. 5.4 → 5.5. 6.1 → 6.2 → 6.3.
- **Çakışma noktaları (aynı dosya, seri veya dikkatli merge):** `TimelineScreen.kt`/`TimelineSurface.kt` (1.6, 3.1, 3.4, 4.5, 5.5), `TimelineModel.kt`/`TimelineStore.kt` (1.2, 3.2, 5.1, 5.2), `AppNav.kt` (1.3, 2.3, 2.4 — her biri en fazla birkaç satır), `ClipEditorScreen.kt` (5.4 tek işçi, başka kimse dokunmaz).
- **Aynı anda en fazla 2–3 işçi** (önceki turlarda 4 işçi hesap limitine takıldı; kurtarma: işçi thread'ine "kaldığın yerden devam" mesajı).

Tahmini iş paketi sayısı: Faz 0: 5 · Faz 1: 6 · Faz 2: 6 · Faz 3: 6 · Faz 4: 7 · Faz 5: 8 · Faz 6: 8 · Faz 7: 6 → **~52 WP**. En riskli/pahalı: 1.1–1.3 (veri), 2.2 (yeni kaynak türleri), 3.2/3.3 (resim + kanvas render'ı), 4.1/4.2/4.4 (ses), 5.1/5.3/5.4 (renk önizleme + refactor), 6.2–6.4 (film).

---

## 6. Test stratejisi

| Katman | Ne | Nerede |
| --- | --- | --- |
| Saf JVM | Göç, depo, atomiklik, manifest durumları, relink eşleştirme, proje önerisi, şerit/klip düzenleme, transform matrisleri, mixer blok matematiği, resampler durumu, PTS, waveform piramidi, panel filtre/rozet, renk kopyala/yapıştır, film kart önbellek anahtarı | `app/src/test` |
| Masaüstü C++ | Renk çekirdeği, film tabloları, grain determinizmi, golden kareler | `core/tests`, `tools/build-desktop.sh` |
| Fixture | Eski `project.json` örnekleri (anonim), küçük ses/resim dosyaları, EXIF 8 yön, VFR/CFR örnek meta verisi | `app/src/test/resources` |
| Golden | Klip/proje renk, bypass, rotated/fill kare, film patch | C++ parite süiti |
| **Cihaz (son tur)** | **Planın kodu bitince**; §7 listesi | sahip + süpervizör |

Sürekli ölçüm: her faz sonunda eski proje + sesli MP4 + renkli RAW geri dönüş karşılaştırması.

---

## 7. Son cihaz kabul listesi *(yalnız kod bitince)*

1. **Proje:** oluştur → düzenle → uygulamayı öldür → aç (kayıp yok); kopya/yeniden adlandır/sil+geri al; başka bir klasöre taşınmış medya → eksik medya + relink; eski sürümden gelen proje "İsimsiz proje".
2. **Oluşturma sheet'i:** videodan başlat (dikey/yatay, VFR, HDR/Log), boş proje, ayarları sonradan değiştirme (fps değişince süre korunuyor mu).
3. **Medya paneli:** Library / klasör ekleme, ses ve resim ekleme, "Projede" rozeti, çevrimdışı öğe.
4. **Şeritler:** göz/hoparlör, 3 ses şeridi, 4.+ için kaydırma, solo, uzun basış menüsü, TalkBack.
5. **Ses:** sesli export (başlangıçta ve birkaç dakika sonra klik/clap senkron ofseti), önizleme senkronu (Bluetooth route değişimi, seek, pause), kısa efekt + uzun müzik, farklı örnekleme hızları, mp3/m4a/wav/flac/ogg/opus içe aktarma.
6. **Resim:** EXIF yönleri, HEIC/AVIF, büyük çözünürlük, Fit/Fill.
7. **Kadraj:** geniş klip + elle zoom/pan, 90° döndürme, flip, proje kadrajı değişince yeniden kadraj; önizleme = export kadrajı.
8. **Renk:** klip rengi, proje rengi, bypass, kopyala/yapıştır, split mirası, "Library rengini yeniden al"; Light penceresi (kısa yatay, tablet, TalkBack); önizleme = export (golden kare).
9. **Film:** kart önizlemeleri, strength, klip vs proje önceliği, 4K export süresi/termal, HDR ayrı.
10. **Pop-up tutarlılığı:** tüm seçici/formlar alttan sheet, kısa onaylar dialog, geri tuşu/IME/yatay.

---

## 8. Küçük kararlar (hepsi onaylandı)

| # | Soru | Varsayılan (itiraz edilmezse) |
| --- | --- | --- |
| Q1 | Resim klibi varsayılan süresi | **3 sn** (D8) |
| Q2 | Ses şeridi üst sınırı | **8**, varsayılan 3 görünür (D9) |
| Q3 | Fps için rasyonel değer (23.976/29.97/59.94) | Eklenir; maliyet büyükse WP 3.0'da ertelenir (D7) |
| Q4 | **Film lisans yolu** | **Ertelendi** — tüm fazlar bitince tek soru (D13); o zamana kadar veri paketi hiçbir sürüme gömülmez |
| Q5 | Ek renk araçları (HSL eğrileri, density, waveform/vectorscope) | **Süpervizör seçer** (soru sorulmaz): Faz 5 bitince HSL eğrileri + waveform/vectorscope eklenir; density yalnız zaman kalırsa |
| Q6 | Çalışma renk uzayı: DWG/DI korunur (D2), ACES'e geçilmez | **Korunur** |

---

## 9. Onaydan sonra ilk adım

1. Bu plan sahibin onayıyla `timeline-new-refresh` dalında kesinleşir.
2. **Faz 0** WP'leri (envanter, fixture, golden altyapısı, lisans envanteri, mixer denetimi) iki işçiyle başlatılır.
3. Faz 0 bitince **Faz 1.1–1.3** tek işçiyle seri (veri güvenliği öncelikli), yanında Faz 4.1 (PCM çekirdeği) paralel.
4. Her faz sonunda süpervizör kısa durum raporu verir; cihaz testi §7'ye kadar istenmez.

---

## 10. Süpervizör protokolü (otonom çalışma)

**Canlı durum tahtası:** `/Users/kc4ca/Downloads/Ritimcraw-Timeline-Refresh-Plan.md` — bu planın segmentlere (WP) bölünmüş canlı kopyası. Süpervizör bir WP bittiğinde o satırı günceller (durum, commit, tarih, not).

| Kural | Ayrıntı |
| --- | --- |
| Tik | Her **20 dakikada bir** süpervizör çalışır: tahtayı okur, çalışan işçilerin worktree'lerini (değişen dosya, ahead commit, son değişiklik zamanı) ve thread durumunu kontrol eder, biten işleri merge eder, bağımlılığı çözülen yeni WP'leri başlatır. |
| Eşzamanlılık | En fazla **3 işçi** aynı anda. Hesap limiti (5 saatlik) işçi düşürürse: worktree'deki iş kurtarılır, işçi thread'ine "kaldığın yerden devam" mesajı gönderilir; limit sıfırlanana kadar bekler. |
| Dal | İşçi dalı → `timeline-new-refresh` (entegrasyon worktree'si `/Users/kc4ca/.t3/worktrees/Ritimcraw/timeline-new-refresh`). **main'e hiç dokunulmaz**; tüm fazlar bitip sahip onaylayınca main'e alınır. |
| Test/denetim | Makul seviye: WP başına iki kapı (gerekirse yalnız ilgili olan). Bağımsız denetçi yalnız 1.1 (kaydetme) ve 1.2 (göç) için hafif, tek seferlik. Süpervizör riskli mantığı kendisi okur. |
| Sahibe soru | **Sorulmaz.** Belirsizlikte plan/karar günlüğüne ve varsayılanlara göre karar verilir, kararlar tahtaya yazılır. Tüm fazlar bittikten sonra **tek bir son mesaj**: sonuç özeti, lisans yolu (Q4), main'e alma onayı, cihaz kabul turu (§7). |
| Cihaz | Kod bitene kadar cihaz testi/APK kurulumu yok. |
| Kayıt | Her işlem `.planning/night-2026-11-29/QUEUE.md`'ye ve Downloads tahtasına işlenir; kararlar hafıza notunda tutulur. |


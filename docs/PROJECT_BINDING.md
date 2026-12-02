# Ritimcraw — Timeline'ın Proje Kimliğine Bağlanması (WP 1.3)

**Plan:** [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) §2 D14/D16/D17, §3, Faz 1 WP 1.3 · **Depo:** [PROJECT_REPOSITORY.md](PROJECT_REPOSITORY.md) · **Şema/göç:** [TIMELINE_SCHEMA_V2.md](TIMELINE_SCHEMA_V2.md) · **Medya:** [MEDIA_CHECK.md](MEDIA_CHECK.md) · **Envanter:** [TIMELINE_REFRESH_INVENTORY.md](TIMELINE_REFRESH_INVENTORY.md) R1.7/R1.8/R1.10
**Kod:** `data/project2/TimelineProjectBinding.kt` (politika + koordinatör + kiralama), `data/project2/TimelineProjectsHost.kt` (ince Android yapıştırıcı), `ui/ProjectNoticeBanner.kt`, `ui/AppNav.kt` (bağlama noktaları), `MainActivity.kt` (açılış).
**Kural:** veri kaybı sıfır tolerans; emin olunmayan yerde "koru ve raporla".

---

## 1. Ne değişti (tek cümle)

Timeline ve ses durumu artık global `files/project.json` yerine **seçili projenin** `files/projects/<id>/project.json` dosyasında yaşar; kullanıcı akışı aynıdır: "Open timeline" göçle oluşan **"İsimsiz proje"**yi açar.

| Bölüm | Nerede |
| --- | --- |
| `timeline` | **proje** (`ProjectSession` ile) |
| `audio` (clips[] + links[]) | **proje** (R1.7) |
| `manifest` (medya parmak izleri, WP 1.4) | **proje** |
| library/sources, grades, metadata, exports, luts, presets, ayarlar | **global** `project.json` (kütüphane DB) — değişmedi |

## 2. Açılış sırası

```
MainActivity.onCreate
 ├─ ProjectFile.open(files/project.json)            ← global kapı (salt-okunur kararı burada)
 └─ TimelineProjectsHost.start(appContext)           ← SONRA: göç kapının kararını görür
      └─ binding.start()  (idempotent, süreç başına bir kez)
           └─ scope.async(Dispatchers.IO) {
                 outcome = LegacyTimelineMigration.runIfNeeded(global, repo)   // asla fırlatmaz; fırlatsa bile Failed'e çevrilir
                 log("legacy timeline migration: $outcome")                    // Log tag: RitimcrawProjects
                 migrationOutcome.value = outcome                              // bellekte okunabilir
                 primeReaderAudio(outcome)                                     // proje-dışı okuyucular için ses durumu
              }
AppNav "Open timeline" / paylaşımdan "Zaman çizelgesine ekle"
 └─ binding.open()  →  awaitMigration()  →  route(outcome)
       ├─ PROJECT → chooseDefault(repo.list()) → ProjectLease (oturum)
       └─ LEGACY  → LegacyLease (eski global dosya yolu, aynen)
```

* Açılış **bloke edilmez**: göç arka planda, ana iş parçacığı dışında koşar; hiçbir istisna dışarı sızmaz.
* **Yarış:** kullanıcı göç sürerken timeline'a girerse `open()` göçün bitmesini **bekler** (yerel dosya işi, milisaniyeler; bu sırada ekran boş koyu bir kutu gösterir). Böylece eski yol göç kopyası alınırken asla yazılmaz ve kopya yarım kaydedilmiş dosyadan alınmaz. Göç idempotent + işaretli olduğundan ikinci başlatma/ikinci süreç bir şey yapmaz.
* Başarı raporu global dosyadaki `migration.timelineToProject` işaretindedir (sayılar + ilk 200 sorun). Başarısızlık işaret yazmaz (sonraki açılış yeniden dener); nedeni log'da ve `binding.migrationOutcome`'da.

### 2.1 Rota kararı (`TimelineBindingPolicy.route`)

| Göç sonucu | Rota |
| --- | --- |
| `Migrated`, `AdoptedExisting`, `EmptyMarked`, `AlreadyDone` | PROJECT |
| `Skipped(NO_FILE)` (temiz kurulum, eski veri yok) | PROJECT |
| `Skipped(READ_ONLY_PROCESS / UNREADABLE_OR_TOO_NEW / LEGACY_BLOCKED / OTHER)` | LEGACY |
| `Failed` | LEGACY |

LEGACY = WP 1.3 öncesi davranış (global `TimelineStore`/`AudioStore`), yalnız R1.10 bildirimi eklenmiş. Kullanıcının verisi, en son gördüğü yerde kalır; sonraki açılışta göç yeniden dener ve o anki global içeriği taşır.

### 2.2 "Hangi proje?" (`TimelineBindingPolicy.chooseDefault`)

Proje kimliği olmadan açma (geçiş dönemi, 1.5'e kadar; **WP 1.5'ten beri** Projects ekranı daima kimlikle açar, bu yol yalnız paylaşım akışı ve eski çağıranlar içindir ve başına "son açılan proje (canlıysa)" eklendi — bkz. [PROJECTS_SCREEN.md](PROJECTS_SCREEN.md) §6):

1. `migrated-legacy-timeline` (göçle oluşan "İsimsiz proje") canlıysa → o;
2. yoksa `unnamed-default` (daha önce burada oluşturulan boş "İsimsiz proje") canlıysa → o;
3. yoksa en son değiştirilen canlı proje;
4. hiçbiri yoksa **oluştur**: `createWithId("unnamed-default", "İsimsiz proje", {timeline: varsayılan})`; o kimlik silinmiş/bozuk bir projede tutuluyorsa ona dokunulmaz, rastgele kimlikle yeni proje yapılır.

Soft-delete edilmiş ve bozuk satırlar asla seçilmez; kullanıcının sildiği göç projesi diriltilmez. `unnamed-default` göç kimliğinden **ayrıdır** — aksi hâlde başarısız bir göçün sonraki denemesi `AlreadyExists` ile kilitlenirdi.

## 3. Kiralama (`TimelineLease`) ve kayıt

`binding.open(projectId?)` bir `TimelineLease` verir: `timeline: TimelineStore`, `audio: AudioStore`, `notice: StateFlow<ProjectNotice?>`, `mediaStatus`, `flush(point)`, `release()`. `TimelineScreen` hiç değişmedi: aynı `TimelineStore`/`AudioStore` tiplerini alır; mağazalar artık bir **arka uç** (`Backend`) üzerinden çalışır (dosya arka ucu = eski davranış bayt-özdeş).

* Aynı proje ikinci kez açılırsa aynı kiralama paylaşılır (referans sayımı); son sahip `release()` edince oturum kapanır.
* Süreç genelinde tek koordinatör (`TimelineProjectsHost`): ekran yeniden kurulsa da aynı projede ikinci oturum açılmaz.

### 3.1 Flush politikası

| An | Ne olur |
| --- | --- |
| düzenleme (`store.save`) | bellek güncellenir, `session.schedule` — **500 ms** birleştirme, en son durum kazanır |
| ekrandan çıkış (`onBack` → `timelineOpen=false`) | `releaseLater(SCREEN_EXIT)`: binding'in kendi scope'unda flush + kapat (kompozisyon ölse de yazılır) |
| arka plana gidiş (`ON_STOP`) | `flushAllLater()`: açık her proje hemen yazılır |
| export başlarken | dışa aktarılan durum `store.save` ile kaydedilir + `flushLater(EXPORT_START)` |
| kapanış (`release`, son sahip) | flush; **başarısızsa ve bekleyen düzenleme varsa kiralama KAPATILMAZ**, kayıtta kalır: sonraki `open` aynı kiralamayı (ve düzenlemeleri) geri verir, sonraki flush yeniden dener |

Not: `TimelineScreen` (değişmedi) timeline'ı yalnız geri tuşunda kaydeder; açık ekranda süreç ölürse kaydedilmemiş timeline düzenlemeleri bugün de kaybolur (WP 1.3 öncesiyle aynı). Ses düzenlemeleri her eylemde kaydedilir ve arka planda flush edilir. Ekran içi otomatik kayıt → 2.x notu (§7).

### 3.2 Medya manifesti bağı (WP 1.4)

* Her timeline kaydında: `manifest.reconcile(manifestUse(project), now)`; değiştiyse `manifest` bölümü aynı `schedule`'a eklenir. `manifestUse`: manifestte zaten olan kaynak **kendi parmak izini korur** (bir kayıt doğrulanmış tabanı kütüphanenin daha zayıf bilgisiyle asla değiştirmez); yeni kaynak yalnız konumuyla (`uri`, kütüphaneden) başlar. Boyut/hash/süre tahmin edilmez.
* Açılışta: kullanılan kaynaklar için `MediaCheck.check(...)` proje kiralamasının ömrüyle başlar (`AndroidMediaProbe`, gerçek bağlama), anlık görüntüler `mediaStatus`'a; bitince READY gözlemler `adoptObserved` ile taban çizgisi olarak kaydedilir (bilinen değerler ezilmez; değişmiş dosya taban olmaz). Proje kapanınca iş **iptal** edilir (`runInterruptible` takılan sağlayıcı çağrısını keser). UI gösterimi 1.6/2.6 işi.
* Taban ilk kez benimsenince proje bir kez yazılır (revizyon +1, `modifiedAt` güncellenir) — yalnız ilk açılışta, sonra değişiklik yoksa yazım yok.

### 3.3 Proje-dışı ses okuyucuları

Tek kaynak editör ve klip başına MP4 export'u (`audioLinkFor`, editörün bağ durumu) proje bağlamı olmadan kaynak başına ses bağını okur. `stores.audio` artık `binding.readerAudioStore`: **son bağlanan projenin** ses durumu; proje bilinene kadar (açılıştaki göçten hemen sonra hazırlanır) global `audio` bölümü — göç onu kopyaladığı için içerik aynıdır. Bu okuyucu üzerinden yazan üretim kodu yok (yazsa global dosyaya gider, eski davranış).

WP 1.5 kararı: okuyucular **aktif proje → son açılan proje → (kayıt hiç yoksa) göç projesi/`unnamed-default` → ATTACHED** sırasını izler; ayrıntı [PROJECTS_SCREEN.md](PROJECTS_SCREEN.md) §6.

## 4. Sahip adına verilen kararların uygulanışı

### R1.7 — `audio` proje başına
* Göç genişletildi: boş olmayan eski `audio` bölümü (links ve/veya clips ve/veya master) **kayıpsız ağaç olarak** projeye kopyalanır, timeline ile aynı doğrulamadan geçer (geri okunan bölüm == yazılan; `AdoptedExisting` için de ses eşit olmalı, değilse `Failed`, üzerine yazılmaz). Eski global bölüm yerinde kalır. İşarete `audioLinkRows/audioClipRows` eklendi.
* Timeline içeriği boş ama ses durumu olan eski dosya artık "boş" sayılmaz → varsayılan timeline + ses ile proje oluşur (ör. "ses kaldırıldı" kararı kaybolmaz).
* İlk ses kaydı bölümü `AudioStore`'un kanonik biçiminde yeniden yazar (geçersiz satırlar/bilinmeyen alanlar düşer) — global dosyada her `AudioStore` kaydında olanın aynısı.

### R1.8 — export geçmişi global, satırda `projectId`
* `TimelineRef.projectId: String?` (satırın `timeline` nesnesi içinde `"projectId"`; null'da yazılmaz → eski satırlar bayt-özdeş). `TimelineRef.capture(name, project, projectId)`; AppNav kiralamanın `projectId`'sini verir (LEGACY yolunda null).
* Okuma toleranslı: alan yok/yanlış türde → null; gömülü v1 timeline'lı eski kuyruk satırı okunur ve retry aynı anlık görüntüyü kullanır (`TimelineRefProjectIdTest`).

### R1.10 — korumalı/gelecek şema görünür
* `TimelineStore.save` false dönerse kiralama bildirimi açar; AppNav timeline'ın üstünde `ProjectNoticeBanner` gösterir (en+tr string kaynakları): "Bu proje daha yeni bir sürümle oluşturulmuş; salt okunur". Ekran düzenlemeyi kabul eder ama kaydetmez; banner kapatılabilir, sonraki reddedilen kayıtta geri gelir. Proje gelecek şemadaysa veya timeline bölümü `FUTURE_SCHEMA` ise banner **açılışta** görünür.
* Bildirimler: `ReadOnlyNewer` (proje/timeline şeması daha yeni ya da süreç salt-okunur), `ReadOnlyUnreadable` (timeline kapsayıcısı bozuk), `SaveFailed` (disk/izin; düzenlemeler kuyrukta), `ConflictCopy(ad)`.

## 5. Çakışma politikası (`RevisionConflict`)

Tek yazıcı olduğundan çok nadir (başka bir süreç/araç dosyayı değiştirdiyse). Güvenli varsayılan, ayrıntılı UI yok:

1. **Diskteki sürüm kazanır kendi dosyasında**: o projeye dokunulmaz (ezme yok).
2. **Bekleyen düzenleme korunur**: editörün tüm durumu (timeline + audio + manifest + bekleyenler) `repo.duplicate(id, "<ad> (çakışma kopyası)", ...)` ile **yeni bir projeye** yazılır; kiralama o kopyada devam eder (`projectId` değişir; sonraki export satırları kopyanın kimliğini taşır).
3. **Bildirilir**: banner "Proje başka bir yerde değişmiş; düzenlemeleriniz "…" olarak kaydedildi".
4. Kopya da yazılamazsa düzenlemeler kuyruğa geri konur (`ProjectSession.restorePending`) ve `SaveFailed` gösterilir; sessiz kayıp yok.

Bir sonraki kimliksiz açılış yine "İsimsiz proje"yi (diskteki sürüm) açar; çakışma kopyası 1.5 Projects ekranında listelenecek (bkz. §7). Oturum eklemeleri: `ProjectSession.takePending()` / `restorePending()`.

## 6. Test haritası (host)

* `TimelineBindingPolicyTest` (6): rota tablosu; "İsimsiz proje" bulma/oluşturma (göç > varsayılan > en yeni > oluştur; silinmiş/bozuk asla); salt-okunur bildirim kararı; manifest `used` haritası (taban korunur, tekrar reconcile değişiklik yapmaz); medya istekleri; ses bölümü kodeki.
* `TimelineProjectBindingTest` (14): göç sürerken açma bekler ve göç edilen klipleri alır; göç süreçte bir kez / süreçler arası idempotent; fırlatan göç çökertmez → eski yol; boş/dosyasız → tek "İsimsiz proje", silinirse yenisi; paylaşılan kiralama; flush politikası (500 ms birleştirme + export/arka plan/ekran çıkışı anında yazar); ses ve manifest projede, global ses dokunulmamış, okuyucular izler; medya taban çizgisi benimseme; proje kapanınca `MediaCheck` iptali (takılı prob kesilir); gelecek şemalı proje / timeline bölümü salt-okunur + bildirim, dosya bayt-özdeş; çakışma → kopya, yeni dosya dokunulmamış, editör kopyada devam; son flush başarısızsa kiralama + düzenlemeler korunur; salt-okunur süreçte eski yol bildirimi.
* `LegacyAudioMigrationTest` (5): links+clips kayıpsız kopya + eski bölüm yerinde + işaret sayıları; idempotans; sesi olan boş timeline göç eder, boş ses bölümü etmez; sessiz timeline'da ses bölümü yok; farklı sesli mevcut proje sahiplenilmez/ezilmez, eşitse sahiplenilir.
* `TimelineRefProjectIdTest` (3): yeni satır `projectId` taşır; null'da anahtar yok; eski satır (gömülü v1) okunur; yanlış tür yok sayılır.

## 7. Cihazda doğrulanacaklar (host'ta yapılamaz)

* Güncelleme sonrası ilk açılış: timeline aynı kliplerle açılıyor mu; `files/projects/migrated-legacy-timeline/project.json` oluştu mu; global dosyada `migration` işareti; `adb logcat -s RitimcrawProjects`.
* Düzenle → geri → uygulamayı öldür → aç: düzenlemeler duruyor mu (projede). Ses kaldır/ayır → tek klip export'u sesi doğru uyguluyor mu (okuyucu yolu).
* Arka plana alma (`ON_STOP`) flush'ı; export başlatma; export satırında `projectId`; eski kuyruk satırının retry'ı.
* `AndroidMediaProbe` ile açılış medya kontrolü: SAF/MediaStore/dosya yolu; çıkarılmış kart; ekran kapanınca iptal.
* Banner görünümü (gelecek şemalı proje elle konup) — görsel doğrulama cihazda.

## 8. 1.5 / 1.6 / 2.x için notlar

* **1.5 (Projects ekranı) — YAPILDI**, bkz. [PROJECTS_SCREEN.md](PROJECTS_SCREEN.md): kimlikle açma, son açılan kaydı, okuyucu ses kararı (aktif → son açılan → ATTACHED), `quiesce` ile flush, 30 günlük purge. Özgün not: `binding.open(projectId)` hazır; kimliksiz açma yolunu (`chooseDefault`) gerçek seçimle değiştir. Çakışma kopyaları (`"<ad> (çakışma kopyası)"`) listede görünmeli. Proje-dışı ses okuyucuları "son bağlanan proje"yi okuyor — editör/klip export'unun hangi projenin ses kararını kullanacağı 1.5'te netleşmeli (öneri: aktif proje; proje yoksa ATTACHED). Kopyala/yeniden adlandır sırasında açık kiralama varsa önce `flush`.
* **1.6 (medya durumu UI):** `TimelineLease.mediaStatus` ve `ProjectLease.readReport` (karantina/uyarılar) hazır; gösterilmiyor. Yeniden bağlama `MediaManifest.accepting` + `schedule` ile.
* **2.x (editör):** ekran içi otomatik kayıt (her düzenlemede `store.save` → zaten 500 ms birleştirilir) eklenirse süreç ölümünde kayıp kalkar; bugün yalnız geri tuşunda kaydediliyor (değiştirilmedi). Ayrıntılı çakışma UI'ı ("yeniden yükle / benim sürümüm") istenirse `ProjectLease.resolveConflict` yerine geçer.
* Paralel işler: `TimelineMp4Exporter/TimelineExport` ve `data/audio/AudioProbe*` değiştirilmedi; `AudioStore`'a yalnız `Backend` arayüzü eklendi (dosya davranışı aynı).

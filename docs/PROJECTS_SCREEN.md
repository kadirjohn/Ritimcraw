# Ritimcraw — Projects ekranı (WP 1.5)

**Plan:** [TIMELINE_REFRESH_PLAN.md](TIMELINE_REFRESH_PLAN.md) Faz 1 WP 1.5 (sahip: "Projects ekranı gerçek proje olsun; 'Open timeline' değil 'Create project'") · **Bağ:** [PROJECT_BINDING.md](PROJECT_BINDING.md) · **Depo:** [PROJECT_REPOSITORY.md](PROJECT_REPOSITORY.md) · **Medya:** [MEDIA_CHECK.md](MEDIA_CHECK.md) · **Sheet:** [RITIMSHEET.md](RITIMSHEET.md)
**Kod:** `data/project2/ProjectsCatalog.kt` (saf kurallar: `ProjectsRules`, `ProjectSummary`, `MediaHealth`, `LastOpenedStore`), `ui/projects/ProjectsPresenter.kt` (durum + eylemler, Android'siz), `ui/projects/ProjectsScreen.kt` (ince Compose), `data/project2/TimelineProjectBinding.kt` (son açılan kaydı, okuyucu sesi, purge, `quiesce`), `ui/AppNav.kt` (yalnız Projects → timeline bağlantısı).
**Testler:** `ProjectsRulesTest` (13), `ProjectsPresenterTest` (16). Görsel düzen **cihazda doğrulanmadı** (§7).

---

## 1. Ekran akışı

```
Projects sekmesi
 ├─ yükleniyor   → dönen gösterge + "Projeler yükleniyor…" (yalnız ilk yüklemede; yenilemede eski liste kalır)
 ├─ hata         → "Projeler listelenemedi" + Yeniden dene
 ├─ boş          → "Henüz proje yok" + açıklama + [Yeni proje] (dolu düğme)
 └─ liste        → başlıkta [＋ Yeni proje] (tonlu düğme) + satırlar (son değişiklik azalan)
      ├─ dokun        → timeline o projectId ile açılır
      ├─ uzun bas / ⋮ → satır menüsü (RitimSheet Compact): Yeniden adlandır · Çoğalt · Sil
      │     ├─ Yeniden adlandır → RitimSheet + metin alanı (kirli koruma, satır içi hata)
      │     ├─ Çoğalt          → "<ad> kopyası" (alınmışsa "<ad> kopyası 2"…)
      │     └─ Sil             → soft-delete + snackbar "“<ad>” silindi  [Geri al]"
      └─ Yeni proje   → oluşturma sheet'i (WP 2.4, [CREATE_PROJECT.md](CREATE_PROJECT.md)): ad önerisi "İsimsiz proje"
                        (alınmışsa "İsimsiz proje 2"…), Boş proje / Videodan başlat → "Oluştur" → timeline o id ile açılır
```

* "Open timeline" metni ve dizgesi (`projects_open_timeline`) kaldırıldı. Göçle oluşan "İsimsiz proje" sıradan bir satırdır.
* Ayrıntılı oluşturma sheet'i (çözünürlük/fps/ilk video) **WP 2.4'te geldi** ([CREATE_PROJECT.md](CREATE_PROJECT.md)); 1.5'in hızlı oluşturma yolu (`createQuick`) kaldırıldı — sheet'in varsayılanları boş projedir, "Yeni proje" → "Oluştur" iki dokunuştur.

## 2. Liste modeli

`ProjectsPresenter.state: StateFlow<ProjectsUiState>` = `phase` (LOADING/READY/ERROR) + `rows` + `working` (bir oluştur/çoğalt/sil sürüyor → birincil düğme kapalı; çift dokunuş iki proje yapmaz).

| Satır | Ne zaman | Dokunma | Menü |
| --- | --- | --- | --- |
| `Project(summary, health)` | okunabilir proje (yedekten kurtarılmış dahil) | aç (id ile) | yazılabilirse 3 eylem; gelecek şemada yalnız açıklama |
| `Broken(id, reason, projectFile, …)` | `project.json` ve `.bak` okunamıyor | menüyü açar (asla açılmaz) | açıklama + dosya yolu (seçilebilir) + "Yolu kopyala" |
| `LegacyTimeline` | göç tamamlanmadı (WP 1.3 LEGACY rotası) | kimliksiz açma → eski global timeline | yok |

`ProjectSummary` (`ProjectsRules.summarize`, proje dosyasından, medya IO'su yok):

* **ad**, **son değişiklik** (`meta.modifiedAt`; ekranda `DateUtils` göreli/yerelleştirilmiş, < 1 dk "Az önce"),
* **süre** = `TimelineOps.resolveLength` (TL-17 kuralı) proje karesi cinsinden → ms = kare × den × 1000 / num (projenin **kendi** kesirli hızıyla; 300 kare @ 30000/1001 = 10,01 s). Boş timeline "Boş". Satırda ayrıca "30 fps" / "29.97 fps" (`ProjectsRules.fpsText`).
* **poster** = VIDEO izindeki ilk (zaman sırasıyla) kaynaklı klibin `sourceId`'si → kütüphanenin mevcut `ThumbnailStore` PNG'si (`ClipThumbnails` önbelleği; yeni üretim yok). Yoksa satırın yer tutucusu.
* `readOnly` = proje **veya** timeline bölümü daha yeni şemada; `timelineUnreadable` = timeline bölümü bozuk (salt okunur açılır, süre/poster bilinmez, "Zaman çizelgesi hasarlı; salt okunur açılır").
* `mediaRequests` = `TimelineBindingPolicy.checkRequests` (kullanılan kaynaklar, kütüphane konumu, manifest parmak izi).

Sıralama `ProjectsRules.sort`: `modifiedAt` azalan, eşitlikte id. Çakışma kopyaları (`"<ad> (çakışma kopyası)"`) sıradan proje oldukları için listelenir. Disk işi repository'nin IO dağıtıcısında; liste ve medya kontrolü `binding.scope` (Default) üstünde, ana iş parçacığında değil.

## 3. Rozet kuralları

İki ayrı köşe (paylaşılan `FileListRow`): **alt-sağ hap** (tek) + **alt-sol durum satırı**.

| Hap (`ProjectsRules.pill`) | Koşul |
| --- | --- |
| "Açılamıyor" | `Corrupt` (her şeyi yener) |
| "Salt okunur" | gelecek şema (proje/timeline) veya timeline bölümü bozuk |
| — | yazılabilir proje |

Durum satırı (`ProjectsRules.mediaLine`, `MediaHealth.of`): proje listede göründükten **sonra**, proje başına `MediaCheck.checkAll(requests, deep = false)` (izin, var mı, boyut, mtime; içerik okunmaz — derin kimlik kontrolü projenin açılışında kalır, WP 1.4).

| Medya durumları | Satır |
| --- | --- |
| `NOT_FOUND` + `ACCESS_REQUIRED` + `DIFFERENT_FILE` = N > 0 | "N medya eksik" (hata rengi) |
| yalnız `TEMPORARILY_UNAVAILABLE` = M > 0 | "M medyaya şu an ulaşılamıyor" (sakin renk; **asla "eksik" denmez**) |

N > 0 iken satır menüsünün başında **"Eksik medyayı bul"** → relink sheet'i (WP 2.6, [RELINK.md](RELINK.md)).
| hepsi READY / henüz cevap yok | — |

* Sonuçlar presenter'da proje id'siyle tutulur; yenilemede eski rozet yeni cevap gelene kadar kalır (titreme yok). Ekrandan çıkınca kontrol iptal edilir.
* Kullanılan medyası olmayan projede kontrol yapılmaz.

## 4. Eylemler

Hepsi `ProjectsPresenter`'da, **tek seferde bir** (mutex), önce `binding.quiesce(id)`:
ekran çıkışında hâlâ koşan `releaseLater` işleri beklenir, projenin kiralaması hâlâ kayıtlıysa flush edilir. Böylece timeline'dan çıkıp **hemen** yeniden adlandırma/silme, bekleyen timeline yazısını daha yeni bir revizyonla karşılaştırmaz (aksi hâlde WP 1.3 çakışma politikası gereksiz bir "çakışma kopyası" yapardı). Test: `renaming_right_after_leaving_the_timeline_keeps_the_edit_and_makes_no_conflict_copy`.

| Eylem | Kural |
| --- | --- |
| **Yeni proje** | (WP 2.4) sheet önerisi `proposedName` = `ProjectsRules.numbered(projects_default_name, ekrandaki adlar)`; "Oluştur" → `create(request, base)`: öneri korunduysa ad yazım anında canlı adlara karşı yeniden numaralanır; `repo.create(ad, {timeline: sheet'in projesi})` (ilk video dahil, tek revizyon); `Open(id)` olayı. |
| **Yeniden adlandır** | `ProjectNames.normalize` önce: `BLANK` "Bir ad girin", `TOO_LONG` "En fazla 100 karakter kullanın", `INVALID_CHARACTERS` "Ad, kaydedilemeyen karakterler içeriyor" — sheet açık kalır, hata alanın altında. Aynı ad (kırpılmış) → yazım yok. Başka hata → sheet kapanır + snackbar. |
| **Çoğalt** | `ProjectsRules.copyName(ad, "%1$s kopyası", canlı adlar)`; `repo.duplicate` (yeni id, rev 1, medya kopyalanmaz). |
| **Sil** | `repo.softDelete`; satır hemen kalkar; `Deleted(id, ad)` → snackbar "Geri al" (uzun süre) → `repo.restore`. Çöp kutusu UI'ı yok. |

Ad numaralandırma: kırpılmış + büyük/küçük harf duyarsız karşılaştırma; ilk boş numara (boşluk yeniden kullanılır: "A", "A 3" varsa → "A 2"). Ad benzersizliği **kural değildir** (kimlik id'dir); yalnız aynı adlı satır yığınını önler. Uzun adlar kopya ekinden önce 80, numara ekinden önce 95 kod noktasına kırpılır (100 sınırı aşılmaz, vekil çift bölünmez). Kontrol edilen adlar yalnız **canlı** projelerdir.

Hatalar fırlatılmaz: `Failed(CREATE | DUPLICATE | DELETE | RESTORE)` → snackbar (`projects_*_failed`). Gelecek şemalı proje için menü yalnız açıklama gösterir (depo zaten `ReadOnlyFutureSchema` ile reddeder). Bozuk proje silinemez/değiştirilemez (depo kuralı: bozuk dosyaya dokunulmaz).

## 5. Purge politikası

* Soft-delete edilmiş projeler **30 gün** (`ProjectsRules.PURGE_AFTER_MS`) sonra kalıcı silinir: `repo.purgeDeleted(now − 30 gün)`.
* Ne zaman: **uygulama açılışında bir kez**, `TimelineProjectBinding.start()` içindeki göç işinden hemen sonra, arka planda (IO). Hata log'a yazılır, sonraki açılışta yeniden denenir; açılışı bloke etmez.
* Salt-okunur süreç (daha yeni sürümün global dosyası, `ProjectFile.readOnly`) hiçbir şey silmez.
* Canlı ve bozuk projeler asla silinmez (depo kuralı). Snackbar'daki "Geri al" ile 30 gün arasında UI'dan geri getirme yolu yok (çöp kutusu UI'ı ileride istenirse `repo.listDeleted()` hazır).

## 6. Açma, son açılan proje, proje-dışı ses okuyucuları

* **Projects ekranındaki tüm girişler açık kimlik kullanır**: AppNav `timelineProjectId` (rememberSaveable) + `timelineOpen`; `binding.open(ProjectId.parse(id))`. Timeline kapanınca id sıfırlanır.
* Kimliksiz açma (`binding.open()`) yalnız geriye uyum için kalır: paylaşımdan "Zaman çizelgesine ekle" ve onun "Aç" snackbar eylemi, ve LEGACY satırı.
* **Son açılan proje** kaydı: her proje kiralaması açılışında `LastOpenedStore.put(id)` → `files/projects/last-opened.json` (`{"version":1,"projectId":"…"}`, atomik yazım). Global `project.json` yerine buraya yazılır: kütüphane depolarının oku-değiştir-yaz kayıtlarıyla yarışmaz; klasör taraması onu görmez (noktalı ad proje kimliği değildir). Okunamazsa "hiç yazılmamış" sayılır.
* Kimliksiz açma sırası artık: **son açılan (canlıysa)** → göç projesi → `unnamed-default` → en yeni → oluştur (WP 1.3 sırası, başına son açılan eklendi). Paylaşılan klip, kullanıcının en son çalıştığı projeye gider.
* **Proje-dışı ses okuyucuları** (tek klip editörü, klip başına MP4 export'u; `binding.readerAudioStore`) — 1.3'ün açık noktası, karar (`ProjectsRules.readerAudioProject`):
  1. açık timeline varsa **aktif proje**;
  2. yoksa **son açılan proje** (canlıysa);
  3. kayıt hiç yazılmamışsa (güncellemeden sonraki ilk açılış) 1.5 öncesi her kimliksiz açmanın gittiği proje: göç projesi, yoksa `unnamed-default` — kullanıcının eski ses kararları ilk açılışta kaybolmaz;
  4. hiçbiri yoksa / son açılan silinmişse **ATTACHED** (boş `AudioProject`: kaynak sesi ekli).
  LEGACY rotasında okuyucular eskisi gibi global `audio` bölümünü okur. Silme/geri alma sonrası `binding.refreshReaderAudio()` (açık timeline varsa dokunmaz).

## 7. Cihazda doğrulanacaklar (görsel doğrulanmadı)

* Liste görünümü: poster oranları (FileListRow yer tutucusu 16:9), uzun ad 2 satır, "5 dk önce · 1:23 · 30 fps" satırı, hap ve medya satırının köşeleri, ⋮ düğmesi.
* Boş durum ve başlıktaki tonlu "Yeni proje" düğmesi; dar ekranda başlık taşması.
* Hızlı oluştur → timeline doğrudan yeni projede açılıyor mu; geri → listede en üstte mi; poster ilk klip eklenince geliyor mu (kütüphane küçük resmi varsa).
* Yeniden adlandır sheet'i: klavye ile kayma (RitimSheet inset sahibi), kirli korumanın "atılsın mı?" onayı, satır içi hata.
* Sil → snackbar Geri al; arka arkaya iki silmede snackbar sırası.
* TalkBack: satır tek odak (ad + tarih/süre + durum + hap birleşik okunur), ⋮ "<ad> için diğer seçenekler"; menü eylemleri düğme olarak.
* Medya rozeti: SAF izni kaldırılmış klip → "1 medya eksik"; çıkarılmış SD kart → "şu an ulaşılamıyor".
* Bozuk proje (elle `garbage` yazılmış `project.json`): "Açılamıyor" + yol + kopyala.
* Paylaşımdan "Zaman çizelgesine ekle" → son açılan projeye ekleniyor mu.
* 30 günlük purge: saat ileri alınarak açılışta silinmiş proje klasörü gidiyor mu (`adb logcat -s RitimcrawProjects`).

## 8. 2.4 ve sonrası için notlar

* **2.4 (oluşturma sheet'i) — YAPILDI** ([CREATE_PROJECT.md](CREATE_PROJECT.md)). Planlama notu: `ProjectsPresenter.createQuick` yerine sheet'in sonucu (ad, çözünürlük, fps, ilk video) ile `repo.create(ad, {timeline: ayarlı proje})` → aynı `Open(id)` olayı. Ad önerisi `ProjectsRules.numbered(projects_default_name, …)` ile aynı kalabilir. İlk video verilirse klip eklemesi oluşturma ile aynı yazımda yapılmalı (boş projenin ayrı bir revizyonu olmasın).
* Timeline export adı hâlâ `timeline_export_name` (sabit "Timeline"); proje adı kiralamada var (`repo.open(id).meta.name`) — dışa aktarma adını projeye bağlamak 2.x işi.
* Çakışma kopyasına geçen kiralama son açılan kaydını güncellemez (kopya listede görünür; bir sonraki açılış kaydı düzeltir).
* Çöp kutusu UI'ı istenirse: `repo.listDeleted()` + `restore` hazır; purge süresi `ProjectsRules.PURGE_AFTER_MS`.
* Poster için `ProjectMeta.thumbnail` (proje klasöründe göreli yol) henüz yazılmıyor; poster her listede timeline'dan türetilir (kütüphane küçük resmi silinirse yer tutucu).

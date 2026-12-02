# Relink — eksik medyayı yeniden bağla (WP 2.6)

Eşleme kuralları WP 1.4'ün `RelinkMatcher`'ıdır ([MEDIA_CHECK.md](MEDIA_CHECK.md) §Relink); bu WP onları bir
sheet'e (RitimSheet Tall) bağlar.

| Dosya | İçerik |
|---|---|
| `data/project2/Relink.kt` | **Saf:** `RelinkTarget`, `RelinkModel` (öneri + seçimler, bir dosya → bir kaynak), `RelinkIndex` (klasör indeksi, yalnız gereken hash), `RelinkLibrary`, `RelinkApply` (farklı içerik ayrımı + uygulama) |
| `data/project2/RelinkAndroid.kt` | `RelinkIo`: klasör listesi, örneklenmiş hash, tek dosya parmak izi, `SourceRepository` köprüsü (hepsi IO'da) |
| `ui/relink/RelinkSheet.kt` | İnce Compose: sheet, aday listesi, "Bağla (N)", farklı içerik onayı; `RelinkPanelHost` (medya paneli kancası) |
| `TimelineProjectBinding.kt` | `TimelineLease.baselineOf` / `acceptRelinked`, `TimelineProjectBinding.acceptRelinked(projectId, …)` |
| `SourceRepository.kt` | `relink(id, uri, adoptNewContent)`, `sameContent(id, uri)` |

## Girişler

* **Medya paneli:** çevrimdışı satırın "Yeniden bağla" düğmesi (tek kaynak). Sheet paneli geçici olarak değiştirir;
  kapanınca panel döner. Taban çizgisi açık projenin manifest parmak izi, yoksa Kitaplık adı + eski uri.
* **Projects ekranı:** hızlı denetim eksik medya bulduysa satır menüsünün başında **"Eksik medyayı bul"** —
  projenin tüm eksik kaynakları (toplu). Hedefler = hızlı denetimin `NOT_FOUND / ACCESS_REQUIRED / DIFFERENT_FILE`
  dediği kaynaklar.
* Timeline banner'ı bu WP'de yok (1.6).

## Akış

1. **Klasör seç** (SAF `OpenDocumentTree`, kalıcı okuma izni) → klasör **bir kez** listelenir: tek child sorgusu
   (ad/boyut/mtime = `capture(withHash = false)` katmanı, içerik okunmaz). Yalnız **doğrudan alt dosyalar**
   (alt klasörlere inilmez).
2. `RelinkMatcher.needsHash` ile yalnız boyutu uyan adaylar örneklenmiş hash'le okunur (en çok 192 KiB/dosya),
   sonra `RelinkMatcher.plan`.
3. Satır durumları: **Eşleşme bulundu** (benzersiz CONFIRMED — önceden işaretli), **çakışma** (aynı dosyayı birden
   çok kaynak istiyor — işaretlenmez, kullanıcı seçer), **olası eşleşmeler** (LIKELY/POSSIBLE — işaretlenmez),
   **bulunamadı**. Her satır en iyi 5 adayı ad · boyut · (süre) · güven etiketiyle radyo liste olarak gösterir.
   Bir dosya en çok bir kaynağa bağlanır (başka satırda seçilirse öncekinden düşer).
4. Tek kaynakta **Dosya seç** (`OpenDocument`): seçilen dosya doğrudan işaretlenir; içerik uygulamada yargılanır.
5. **Bağla (N):** önce her seçim Kitaplık kimliğiyle (ilk 1 MiB SHA-256 + boyut, IN-16) karşılaştırılır. Farklı
   olan varsa kısa onay: **Yine de bağla** (Kitaplık kaydı yeni içeriğin parmak izini benimser) / **Bunları atla**.
6. Uygulama: `SourceRepository.relink` — **kaynak id'si aynı**, uri yeni, `Access.OK`; kliplerin `sourceId`'si hiç
   değişmez. Sonra açık projede `lease.acceptRelinked` (Projects ekranında `binding.acceptRelinked`, "son açılan
   proje" kaydını değiştirmez) → `MediaManifest.accepting` + kayıt + **MediaCheck yeniden koşar**; Projects listesi
   yeniden yüklenir (hızlı denetim tekrar). Küçük resim + metadata yeniden üretilir. Sonuç Toast'la özetlenir.

## Kapsam dışı / bilinen sınırlar

* **Tam SHA-256** doğrulaması yok (isteğe bağlı katman; örneklenmiş hash + Kitaplık ön-ek kimliği yeterli sayıldı).
* Manifest taban çizgisi olmayan (proje hiç READY görmemiş) ya da yalnız Kitaplıkta olan kaynakta boyut/hash
  bilinmez → yalnız ad eşleşmesi (POSSIBLE), otomatik işaret yok; uygulama yine Kitaplık kimliğiyle denetlenir.
* "Yine de bağla" sonrası iki Kitaplık kaydı aynı parmak izini taşıyabilir (yeni dosya ayrıca içe aktarılmışsa).
* Sheet durumu (indeks, seçimler) döndürmede korunmaz (parmak izleri kaydedilemez); klasör yeniden seçilir.
* Klasör listesinin büyük klasörde süresi ve sağlayıcı davranışı cihazda ölçülmedi.

## Testler (sahip kuralı: az)

`RelinkTest`: (1) benzersiz önceden işaretli, çakışma tahmin edilmez, bir dosya → bir kaynak, farklı içerik yalnız
onayla; (2) toplu relink sonrası manifest yeni parmak izini taşır, klibin `sourceId`'si aynı, projede kullanılmayan
kaynak benimsenmez.

## Cihazda bakılacaklar (görsel doğrulanmadı)

Sheet görünümü (açık/koyu, Tall, büyük yazı), aday listesi ve radyo seçimi, ilerleme çubuğu; panelde "Yeniden bağla"
→ sheet → kapanınca panele dönüş; Projects menüsünde "Eksik medyayı bul" ve sonrası rozetin kaybolması; SD kart /
bulut klasörü; farklı içerik onayı; Toast metinleri (en/tr); TalkBack (radyo satırları).

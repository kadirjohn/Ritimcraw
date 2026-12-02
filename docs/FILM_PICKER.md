# Film seçici + önizlemede film (WP 6.6)

Plan: `docs/TIMELINE_REFRESH_PLAN.md` Faz 6 WP 6.6, D5, D13. Önceki: `FILM_STAGE.md` (6.3–6.5), `PREVIEW_COLOR.md` (5.3), `FILM_PACK_FORMAT.md`.

## 1. Yerleşim

**Color → Film** alt sekmesi (`EditorCategories.COLOR_FILM`; satıra tek öğe). Timeline Light'ta klip kapsamı = klip filmi (snapshot `film`), proje kapsamı = proje filmi (`projectGrade.film`; proje kapsamının alt sekmeleri artık `Nodes | Film`). Kütüphane editöründe aynı bileşen (`ui/editor/grade/FilmPanel.kt`).

* Üstte kısa ipucu (D5: klip filmi o klipte proje filminin yerini alır / kendi filmi olan klipler proje filmini atlar; kütüphanede §3 notu).
* **Kart şeridi** (yatay `LazyRow`): "Film yok" + yüklü paketlerin tüm stok çiftleri; ad = manifestin `display_name`'i (UI dili → `en` → kod), birden çok paket varsa altında paket id'si. Kart seçimi = tek ayrık undo adımı; yeni seçim mevcut düğmeleri (strength/exposure/gelişmiş) korur.
* Seçili filmin altında **Strength**, **Film exposure** (±4 EV UI), "Gelişmiş" katlanır: grain miktar/boyut, halation miktar/yarıçap, diffusion miktar. Sürükleme = tek birleşik adım (`editFilm(merge = true)` + `setDragActive`), çift dokunuş = varsayılan.
* Paket yoksa boş durum + **Film paketi yükle** (SAF `OpenDocument` → `FilmPackStore.importFrom`; D13: tek veri yolu). Paket listesi varken "Paket ekle". Seçili film yüklü değilse kırmızı satır (render filmsiz).

Düzenleme yolu: `GradeEditorState.filmSupported / film / editFilm(film, merge)`. Timeline klip: `ClipGradeSnapshotWire.encode(snapshot.copy(film))`, proje: `ProjectGrade.look().copy(film)` — ikisi de timeline geçmişinde, 5.2 birleştirme deseni (`…:film` anahtarı).

## 2. Kartlar (önizlemeli)

`FilmCardSource`: kart tabanı = **filmden önceki** o anki kare (timeline: pompanın duraklatılmış klip render'ı — film/proje aşaması varken çıkışsız çalışma teli; kütüphane: gösterilen önizleme karesi), ≤160 px genişliğe küçültülür. Her kart = önizlemenin kendi CPU split'i (`TimelinePreviewColor.applyStage`): klip kapsamı = klip filmi + proje düğümleri + ekran kodlaması; proje kapsamı = proje düğümleri + film. Kartlar varsayılan düğmelerle (strength 1, uzamsal yok) çizilir.

* Önbellek: `FilmPackShelf.cardCache` (LRU 96), anahtar = kaynak:kare:klip-render anahtarı (`PreviewClipColor.baseKey` — film/aşama hariç grade hash'i) + aşama teli + kapsam + `paket@sürüm` + çift.
* İş sınırı: `Semaphore(2)`; kart yalnız bileşimdeyken (görünürken) 150 ms bekleyip kuyruğa girer, kaydırınca `LaunchedEffect` iptal → bekleyen iş düşer. Oynatma kart tabanını değiştirmez (yalnız duraklatılmış render'lar).
* Bilinen sapma: filmsiz + aşamasız klipte taban klibin **kendi** telidir (OpenDRT/tonemap'li klipte kart, filmi tonemap'li kareye uygular); ana önizleme doğrudur.

## 3. Kütüphane filmi

`data/LibraryFilmStore.kt`: `files/library-films.json` (`{"v":1,"films":{sourceId: FilmSpecWire}}`), grade kaydının **dışında** (v2 kaydı ve revizyonu bayt-eşit kalır). `LibraryGrade.film` → `ClipGradeSnapshot.of` yeni klip snapshot'ına kopyalar; "Library rengini yeniden al" klibin filmini korur (6.5 kuralı).

**Karar (zor kısım belgelendi):** kütüphane editörünün önizlemesi ve kütüphane MP4 export'u filmi **uygulamaz**. Gerekçe: kütüphane önizlemesinin GPU pencere yolu kareyi doğrudan SurfaceView'a çizer (CPU son geçişi yok) ve `Mp4Exporter`'ın develop/GPU/encoded yolları çalışma karesi kapısı taşımaz; ikisi büyük ayrı işler. Panel bunu tek satırla söyler; kartlar filmi gösterir. Kütüphane film düzenlemeleri grade undo geçmişine girmez (300 ms sonra diske yazılır). Timeline'da tam çalışır.

## 4. Önizlemede film (5.3 yolu)

`TimelinePreviewColor.of(..., films)`: film argümanları export'unkiyle **aynı fonksiyonlardan** — klip: `TimelineColorParams.clipInputs(..., films)` (filmli klip çıkışsız çalışma teli + legacy tonemap/LUT kapalı), proje: `stagePlan.film → films.args`. D5 klip başına (`PreviewClipColor.projectFilm` = klip filmi çalışıyorsa null). `applyStage`: ters OETF → **klip filmi** (`applyFilm`, çalışma karesi) → proje düğümleri + **proje filmi** + tek çıkış (`projectToDisplay(..., film, displayEncode = klip filmi çalıştı, frameIndex)`). Grain karesi = proje çıkış kare indeksi (export'un `done`'u; pompa için oynatma kafasının çıkış karesi). Still: proje filmi (kare 0). Uzamsal geçişler önizleme çözünürlüğünde (fiziksel ölçek çözünürlükten bağımsız).

`colorKey`'e film argümanları (tablo tutamağı, strength, exposure, uzamsal tel, seed) girer. Tablolar: `FilmPackShelf.tables()` = ekran başına bir `FilmRunTables` (`NativeProjectStage`, senkronize), içe aktarmadan sonra yenisi; eskiler ekrandan çıkınca 2 sn gecikmeyle serbest bırakılır. Bypass: "klip renkleri kapalı" klip filmini, "proje rengi kapalı" proje filmini düşürür (yalnız önizleme).

**Performans:** ayrı taslak katmanı eklenmedi — 5.3 deseni zaten geçerli (sürüklemede pompa önce `PLAYBACK_MAX_DIM` DRAG katmanı, 120 ms sessizlikte SETTLE). Film = kare başına CPU geçişi (+ uzamsal açıksa piramit/grain); oynatmada kare düşmesi cihazda ölçülecek (GL `FILM_STAGE`/`FILM_GRAIN`/`FILM_BLUR` shader'ları hâlâ bağlı değil; tetikleyici = oynatma kare düşürürse GL bağlantısı). İlk film kullanımında paket doğrulama + tablo yükleme ana iş parçacığında bir kez olur (önizleme rengi hesaplanırken).

## 5. Test

`TimelinePreviewColorTest.the_preview_runs_the_exports_films_and_the_clip_film_wins`: filmli klipte önizleme isteği = export'un çağrıları (çalışma teli), D5, `applyStage` sırası (klip filmi → ekran kodlaması, proje filmi yok), film düğmesi `colorKey`'i değiştirir, kart tabanı anahtarı değişmez. D13 guard testi (`FilmReferenceDataGuardTest`) yeşil; repoya film verisi girmedi.

## 6. Cihazda bakılacaklar (görsel doğrulanmadı — cihaz yok)

1. Paket yokken Film sekmesi: boş durum + "Film paketi yükle" → SAF → kartlar beliriyor mu; hatalı dosyada mesaj.
2. Kartlar: küçük filmli kareler dolup geliyor mu, hızlı kaydırmada takılma/ısınma; 360 dp'de kart şeridi + kaydırıcılar sığıyor mu.
3. Klip filmi seçince ana önizleme ≈ export karesi (soluk/çift tonemap yok); proje filmi + klip filmli klip (D5).
4. Strength/exposure/grain sürüklemesi: tek undo adımı; sürükleme akıcılığı (DRAG katmanı) ve oynatmada kare düşmesi (`RitimcrawPreviewColor` log'u).
5. Kütüphane: film seçimi diske kalıyor mu, yeni timeline klibine taşınıyor mu; ipucu satırı okunuyor mu.
6. Grain: duraklatılmışken kare kare değişiyor, aynı karede sabit mi.

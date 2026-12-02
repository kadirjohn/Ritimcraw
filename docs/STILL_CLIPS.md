# Resim (still) klipleri (WP 3.2)

Plan: `TIMELINE_REFRESH_PLAN.md` Faz 3 WP 3.2, §8 Q1 (varsayılan süre 3 sn). Kaynak türü: `SOURCE_KINDS.md`
(WP 2.2 — IMAGE kaynağı, EXIF, `ImageThumbnails`). Yerleşim: `CLIP_TRANSFORM.md` (WP 3.3/3.5).

Still klip = **`ClipKind.IMAGE`** olan bir `TimelineClip` (şemadaki mevcut tel adı `"IMAGE"`; planın "STILL"
adı için yeni tel adı **eklenmedi**), VIDEO şeridinde, kaynağı `SourceKind.IMAGE` olan bir `MediaSource`.

| Dosya | İçerik |
|---|---|
| `data/timeline/StillClips.kt` | Saf kurallar: `StillClips` (süre, yerleşim, trim/uzat, ekleme, EXIF → D4, `sourceFrame`), `StillRaster`, `StillDecode` (hedef boyut + `inSampleSize`), `StillCacheKey`, `StillLru` |
| `data/timeline/TimelineOps.kt` | `trim` still dalı, `split` normalizasyonu, `retime` kaynak ofseti 0 |
| `data/timeline/TimelineEdit.kt` | `AddStill`, `RestoreClip` (still trim geri alma), `TrimClip.inverse` still dalı |
| `data/timeline/TimelineExport.kt` | `Entry.Still`, `ClipSkip.Reason.NOT_AN_IMAGE` |
| `data/timeline/TimelinePreviewPlan.kt` | `Frame.Still` |
| `engine/StillImageDecoder.kt` | Android: BitmapFactory decode (örneklenmiş, EXIF bir kez), önizleme LRU'su, export RGB888 biçimi |
| `export/TimelineMp4Exporter.kt` | `stillFor` dikişi + `writeStill` |
| `ui/timeline/ProjectCanvasPreview.kt` | `still`/`stillFrame` girdisi (aynı `TransformMath` çizimi) |
| `ui/timeline/TimelineScreen.kt` | Yalnız still önizleme bağlantısı (decode efekti + canvas girdisi) |
| `ui/timeline/TimelineGeometry.kt` | `trimDragPosition` still dalı (uzatma serbest) |
| `ui/AppNav.kt` | Export'un `stillFor` bağlantısı (`StillImageDecoder.decodeRgb888`) |

## 1. Model kuralları (`StillClipsTest`)

| Kural | Davranış |
|---|---|
| Kaynak süresi sınırı | **Yok.** Sağ ve sol kenar hem kırpar hem **uzatır** (`StillClips.trim`, `TimelineOps.trim` still dalı) |
| Sınırlar | en az **1 kare**; zaman çizelgesi başı ≥ 0; aynı şeritteki **komşular**: sol uzatma önceki klibin sonunda, sağ uzatma sonraki klibin başında durur (çakışma üretmez). Sınıra kenetlenip hiç hareket etmeyen kenar = no-op (geçmişe yazılmaz) |
| Kaynak ofseti | Anlamsız → **her zaman `sourceRange = [0, süre)`** (`normalized`). Trim, split, retime, ekleme bunu korur; model değişmezi (kaynak süresi = timeline süresi) aynen geçerli |
| Trim geri alma | `TrimClip.inverse` still için `RestoreClip(öncesi)` — kenar-konumu geri yükleme (`RestoreTrim`) normalize edilen kaynak aralığını ifade edemez; tam klip geri gelir |
| Split | İki still; ikisi de normalize; bağlantı yok |
| Duplicate / move | Değişiklik yok; tür korunur |
| Retime | Modelde klip **hızı yok**. Proje fps değişimi (`TimelineOps.retime`) still'in saniye cinsinden süresini korur, kaynak ofseti 0 kalır. Gelecekte bir hız kontrolü gelirse `StillClips.hasSpeed(clip) == false` → kontrol gizli / no-op |
| Ses | Still **sessizdir**: bağlı ses klibi yaratılmaz (`AddStill` tek klip), önizlemede still'in kendisi ses üretmez; altındaki ses şeridi klipleri WP 4.4 miksiyle (export'taki gibi) çalar, export'un ses ayağı yalnız AUDIO şeridini karıştırır |
| Varsayılan süre | `DEFAULT_SECONDS = 3.0` → `round(3 × output.rate.value)` kare, en az 1 (30 fps → 90, 25 → 75, 23.976 → 72, 29.97 → 90) |
| Tel | `"kind":"IMAGE"` (zaten şemadaydı); eski sürümler bilinmeyen türü değil, bilinen `IMAGE`'ı okur ama yorumlamaz — WP 1.2 sonrası sürümler klibi korur |

Video klipler **değişmedi**: trim yine yalnız küçültür, sürükleme uzatmayı dondurur (`video_trim_is_unchanged_shrink_only`).

## 2. Ekleme işlemi

`StillClips.addStillEdit(project, source, playheadFrame, newId?, durationFrames?) → TimelineEdit.AddStill?`

- Yalnız `SourceKind.IMAGE` (`StillClips.canPlaceAsStill`); projenin **ilk VIDEO şeridi**; yoksa `null`.
- Süre: varsayılan 3 sn (yukarıda).
- Yer: **playhead** (tam kareye yuvarlanır, ≥ 0) — o aralık şeritte boşsa. Değilse video eklemenin kuralı:
  şeridin son klibinin **arkasına** eklenir (`appendStart`; video ekleme `TimelineGeometry.appendStart` ile
  bugün de hep böyle yapar). Sonuç: yeni klip **hiçbir zaman çakışmaz** (video eklemenin güvencesi).
- Tek klip, tek geri alma adımı (`AddStill.inverse = RemoveClip`). `AddStill` IMAGE olmayan klibi reddeder (no-op).

## 3. Decode ve bellek (`StillDecode`, `StillImageDecoder`)

Tarif (saf, `StillDecode.plan`; Android yürütücüsü `StillImageDecoder.decode`):

1. **Hedef boyut:** dik (upright) resim hedef kanvası **örter** (FILL ölçeği: varsayılan dönüşümdeki her
   kanvas pikselinin gerçek bir resim pikseli var), kaynaktan **büyütülmez**, ve `MAX_PIXELS = 16 MP`
   (64 MB ARGB) içinde kalır.
   - Export: hedef = proje kanvası (`TimelineExportPlan.width/height`).
   - Önizleme: hedef = proje kanvası, uzun kenar `PreviewTiers.PAUSED_MAX_DIM` (1280) ile sınırlı
     (`StillDecode.previewTarget`). **Tek katman:** still sürükleme/oynatmada yeniden decode edilmez.
2. **`inSampleSize`:** örneklenen resmin her iki eksende hedefin hâlâ üstünde kaldığı en büyük 2'nin kuvveti
   (son ölçek her zaman **küçültme**), sonra örneklenen ara görüntü 16 MP'yi aşarsa ikiye katlanır (son boyut
   örneklenene küçülür). Örnek: 48 MP (8000×6000) → 1080p kanvas: `inSampleSize 4` (2000×1500 ara), çıktı
   1920×1440; 4K kanvas: `2` (4000×3000), 3840×2880. 200 MP'lik resim 8K kanvasa: ara ve çıktı ≤ 16 MP.
3. **Decode:** `BitmapFactory` (küçük resimle **aynı** çözücü ve aynı EXIF tablosu), `ARGB_8888`, **sRGB**
   istenir (timeline çıktısı SDR Rec.709; P3/HEIF renkleri platform çözücüsünde dönüştürülür). Animasyonlu
   GIF/WebP → **ilk kare** (BitmapFactory davranışı). HEIF/AVIF/WebP/PNG/JPEG platform codec'leriyle.
4. **Tek Matrix geçişi:** tarifin boyutuna ölçek, sonra EXIF planı (döndür, sonra aynala).

**Önbellek:** önizleme `StillLru<StillCacheKey, DecodedStill>`, 64 MB bayt bütçeli LRU (`allocationByteCount`).
Anahtar `StillCacheKey(sourceId, fingerprint, hedefGenişlik, hedefYükseklik)`: aynı kaynağın klipleri tek
decode'u paylaşır; önizleme ve export **farklı** boyutlar → asla paylaşmaz/birbirini düşürmez. Ekrandan çıkışta
temizlenir (bitmap'ler GC'ye bırakılır — çizimde olabilir, `recycle` edilmez). Export kendi koşusu içinde
kaynak başına **bir kez** decode eder (`stills` haritası; başarısızlık da hatırlanır), koşu sonunda bırakır.

## 4. Yön katmanı (çift yön koruması — WP 3.3'e uyum)

**Karar:** EXIF yönü **decode sırasında, bir kez** piksellere uygulanır (küçük resimle aynı yer, aynı tablo).
Tampon diktir; `StillClips.sourceFrame(w, h, exif)` → `SourceFrame(applied = metadata = EXIF'in D4 öğesi)`.
`TransformMath.place` bu yüzden `remaining = applied⁻¹ ∘ effective = kimlik` hesaplar — **EXIF ikinci kez
uygulanmaz** (`the_decoded_still_is_never_turned_twice`). Kullanıcı `ClipTransform.sourceOrientation` ile yönü
geçersiz kılarsa yalnız **fark** döner (WP 3.3 sözleşmesi: geçersiz kılma metadata'nın yerine geçer).

EXIF → D4 (`StillClips.orientationOf`; `ImageOrientation.plan` "döndür sonra aynala" → D4 "aynala sonra çeyrek tur"):
1/0 → (0, –) · 2 → (0, ayna) · 3 → (2, –) · 4 → (2, ayna) · 5 → (3, ayna) · 6 → (1, –) · 7 → (1, ayna) · 8 → (3, –).
Derece/ayna `ExifInterface.getRotationDegrees` kuralıyla ve küçük resim matrisinin piksel hareketiyle testle kilitli.

Neden decode katmanı: önizleme platform `Canvas`'ına dik bitmap verir; küçük resim ile still asla dikliğe dair
farklı karar veremez (ikisi aynı kodu çalıştırır); export CPU örnekleyicisi dik tampon görür. HEIF'te `irot` +
EXIF çift uygulanma riski varsa küçük resim de aynı hatayı gösterir — tek düzeltme ikisini birden çözer
(cihazda doğrulanacak).

## 5. Önizleme yolu

- `TimelinePreviewPlan.Frame.Still(clipId, sourceId)`; plan export planının girdilerini aynen kullanır
  (`Entry.Still`) — önizleme = export.
- Still üzerinde `clipAt == null` → **video oturumu açılmaz** (açık olan kapanır), pompa siyah/boş hedef alır;
  still ses üretmez (WP 4.4'ten beri ses, şerit miksinden gelir; still'in ses yarısı yok). `TimelineScreen` still'in kaynağını `Dispatchers.IO`'da `decodeCached` ile bir kez decode
  eder; `ProjectCanvasPreview` bitmap'i **aynı** `TransformMath.place` çizimiyle (WP 3.3'ün `PlacedBitmap`'i)
  kanvasa koyar; altyazı overlay'i aynen üstte.
- Latest-wins pompası ve STEP katmanları video klipler için **değişmedi**; still için render isteği yoktur
  (sabit doku), scrub hızlı: yeniden decode yok.
- Oynatma döngüsü still karesinde `previewFrame = null` yazar (çizim still bitmap'inden).

## 6. Export yolu

`TimelineExportPlan`: still klibi fps/kare sayısı kapısından **geçmez** — tek `Entry.Still(clipId, sourceId,
outputStart, frameCount)`. Kapılar: kaynak kütüphanede değil → `SOURCE_MISSING`; kaynak IMAGE değil →
`NOT_AN_IMAGE` (span siyah, sebep loglanır). Tür VIDEO olan bir klip (IMAGE kaynaklı bile olsa) eski yoldan
gider (dürüst `FPS_UNKNOWN`). Yalnız video içeren projelerin planı **bayt bayt aynıdır**.

`TimelineMp4Exporter.writeStill` (entry başına):

1. `stillFor(sourceId, W, H)` — koşu başına kaynak başına **bir** çağrı; `null` → siyah kareler + stage satırı.
2. `POST_CLIP` **entry başına bir kez**, önbellekteki decode'un **kopyasında** (önbellek kirlenmez).
3. `TransformMath.place` + `CanvasCompositor.composeRgb888` **bir kez** (varsayılan dönüşüm dahil — still'in
   eski bayt-eşit yolu yoktur; `legacyFill` video içindir).
4. `POST_COMPOSITE` **bir kez** (aşama çerçeveyi yerinde ve kare indeksi olmadan değiştirir → aynı içerikte
   kare başına uygulamakla eşdeğer; zamana bağlı bir aşama — ör. film grain'i — gelirse bu, kare başına
   uygulamaya çevrilmeli: WP 6.x notu).
5. I420 dönüşümü altyazısız karelerin hepsi için **bir kez**; altyazının kapladığı kare kopyalanır, yakılır,
   ayrı dönüştürülür. PTS çıktı ızgarasında. Ses: still sessizdir.

Mevcut export testleri (bayt-eşitlik dahil) yeşil: video yolu değişmedi.

## 7. Timeline çizimi

Değişiklik **gerekmedi**: klip bloğu filmstrip'i (TL-M1) zaten **kaynak başına tek küçük resmi** blok boyunca
döşüyor (`ClipFilmstrip`, VIDEO şeridi) ve IMAGE kaynağın küçük resmi WP 2.2'den beri aynı
`files/thumbnails/<id>.png` anahtarında (`ThumbnailStore.fileFor`). Still bloğu bu yüzden resminin tekrarlanan
döşemesiyle çizilir; `TimelineSurface.kt`'e dokunulmadı. (Görsel doğrulanmadı.)

## 8. Medya paneli bayrağı — entegrasyonda süpervizörün yapacağı

Bu WP panel dosyalarına **dokunmadı** (W2.3 paralelde). Entegrasyonda:

1. W2.3'ün medya panelindeki **resim ekleme bayrağını** (`docs/MEDIA_PANEL.md`'de adı geçen resim/IMAGE
   bayrağı) `true` yap.
2. Panelin IMAGE satırı ekleme geri çağrısını `TimelineScreen`'de şuna bağla (video satırı mevcut `addClip`'te kalır):

   ```kotlin
   if (StillClips.canPlaceAsStill(source.kind)) {
       StillClips.addStillEdit(project, source, playheadFrame)?.let { edit ->
           applyEdit(edit)
           selectedClipId = edit.clip.id
       }
       return
   }
   ```
3. Panel tür izni için `SourceKindRules.canAddToTimeline` kullanıyorsa IMAGE'ı orada `true` yap
   (`fun canAddToTimeline(kind) = isVideo(kind) || kind == SourceKind.IMAGE`) — eski `TimelineAddDialog`
   W2.3'te kaldırıldığı için başka tüketicisi kalmaz; `SourceKindsTest`'teki IMAGE satırını güncelle.
   Paylaşım akışı (`AppNav.addToTimeline`) resimleri bugün timeline'a sormaz (SOURCE_KINDS §6) — değişmedi.

## 9. Cihazda doğrulanacaklar (görsel doğrulanmadı — bu WP'de cihaz yok)

1. JPEG/PNG/WebP/GIF/HEIF/AVIF still önizlemede ve export'ta **dik**, EXIF 2–8 doğru (aynalar dahil);
   HEIF'te `irot`+EXIF çift dönme yok; küçük resim ile aynı yön.
2. 48 MP+ fotoğrafta bellek (OOM yok), decode süresi (önizlemede ilk gösterim gecikmesi) ve export süresi.
3. P3/HEIF renkleri sRGB dönüşümünden sonra makul; animasyonlu GIF/WebP'de ilk kare.
4. Still üzerinde scrub/oynatma: video oturumu açılmıyor, akıcı, ses yok; still → video geçişinde siyah kare
   süresi.
5. Kenar sürükleme: still sağa/sola uzar, komşuda durur; geri al/yinele.
6. Still bloğunda filmstrip döşemesi (görsel).
7. FIT/CUSTOM dönüşümlü still'in önizleme = export kadrajı (JSON'a elle yazılmış dönüşümle).

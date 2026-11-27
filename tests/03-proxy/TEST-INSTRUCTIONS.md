# TEST-INSTRUCTIONS — GPU proxy (Transformer path), 2026-11-28 device fix

Sahibin sabah cihaz testi için talimat. Bu daldaki düzeltmeler (altı bulgu):

1. **Wrong thread**: `Transformer.start/cancel/getProgress/removeAllListeners` Media3
   1.5.1'de looper doğrulamasından geçiyor (`verifyApplicationThread`,
   Transformer.java ~1631). Cihazda `Create proxy` → `ritim-proxy: failed
   reason=Transformer is accessed on the wrong thread` (23:52, 3 deneme).
   Düzeltme: tüm korunmuş çağrılar artık `Handler(thread.looper).post {}`
   ile proxy-transformer HandlerThread'ine POST ediliyor; await/progress
   döngüsü engine thread'inde kalıyor. Bir start post'unun reddi/dead
   looper dürüst Failed olarak raporlanıyor (sonsuz kilit yok).
2. **99 % clamp**: Media3'in yüzdesi çalışma sırasında asla 100 olmaz
   (ExoPlayerAssetLoader.getProgress -> `Math.min(percent, 99)`). Tamamlanan
   her build "short build" diye düşerdi; düzeltme: Ok dönüşünden önce son
   `onProgress(frames, frames)` adımı adapter'den gidiyor.
3. **Portre geometrisi**: `Presentation.createForHeight(1080)` + portre
   ScaleAndRotate kısa kenarı 608/304 seviyesine düşürüyordu; düzeltme:
   `Presentation.createForWidthAndHeight(hedefW, hedefH,
   LAYOUT_SCALE_TO_FIT)` — hedef CPU yoluyla birebir aynı sayı
   (`ProxyGpuSpec.gpuOutputSize` = `ProxyDownscale.outputSize`).
4. **EACCES /proc/self/fd** (sahibin staging logu + ikinci dış analiz):
   Media3 FileDataSource, `file:///proc/self/fd/<n>` URI'sini YOL olarak
   RandomAccessFile ile yeniden açıyor; scoped storage bunu reddediyor
   (`EACCES: /proc/self/fd/149`, Media3 hata kodu
   `ERROR_CODE_IO_NO_PERMISSION`). Düzeltme: fd kontratı KORUNARAK bayt
   artık doğrudan tanımlayıcıdan okunuyor — Media3'ün kendi
   `FileDescriptorDataSource`'u (FileInputStream + lseek, yol yok, seek
   korumalı), özel `DataSource.Factory` -> `DefaultMediaSourceFactory` ->
   `ExoPlayerAssetLoader.Factory` -> `setAssetLoaderFactory` zinciriyle.
   MediaItem URI'si artık inert bir etiket (`file:///ritim-proxy-source`).
5. **Rotasyon swap** (telefon kliplerinin ÇOĞU): Media3 GL hattına DECODED,
   dik kareyi veriyor (90/270'te eksenler swap); geometri artık DİK
   eksenlerden hesaplanıyor (`orientationDeg % 180 != 0` → swap) —
   dikey çekilip 3840x2160+rotation 90 olarak saklanan klip 1080x1920
   proxy ister, 608x1080 değil.
6. **fd sızıntısı + poll kilidi + fallback bit derinliği**: Main10 probu
   artık fd açılmadan ÖNCE (erken dönüş fd bırakmıyor); poll round-trip
   dead looper'da false döner (exception ATMaz) → latch anında boşalıyor
   + await'in kendi 500 ms deadlinesı var (sonsuz kilit yok); 10-bit
   kararı `settings.bitDepth > 8 && kaynak > 8` (fallback yeniden
   kuyruklansa 8-bit H.264'e DÜŞEBİLİYOR).

Klipsler (brifin kendi seçkisi):
- `VID_20261124_175141.mp4` — Mi-Log 4K 10-bit 60p (ana vaka)
- `VID_20261124_175209_8K.mp4` — 8K 30p
- bir MCRAW (encoded yolu değil; bu test yalnızca encoded klibi kapsar)

Adımlar (sahip, cihazda):
1. APK'yı kur (süpervizörün verdiği `app-debug.apk`, bu dal).
2. Uygulamayı aç, bir 4K60 Mi-Log klip seç, `Create proxy`'ye dokun.
3. Bekle: bildirimde kare sayısı 0/N'den N/N'e yürümelidir (99 %'ta
   takılıp kalmamalı) ve build **Ready** ile bitmeli — Failed değil.
4. Oynat: proxy akıcı, renk doğru (10-bit log görünümü), kısa kenar 1080.
5. Portre klibiyle tekrarla (dikey çekilmiş bir klip): çıktı 1080x1920
   civarı olmalı, kısa kenar 1080 (304/608 gibi bir değer YOK).
6. İptal testi: build sırasında iptal et — temiz şekilde vazgeçmeli
   (3 sn kilit yok).

Başarısızsa ne yazılacak (logcat):
- Yine `Transformer is accessed on the wrong thread` → 1. düzeltme
  yetersiz; tam logcat satırı + hangi adımda.
- Yine `EACCES` / `ERROR_CODE_IO_NO_PERMISSION` → 4. düzeltme yetersiz;
  tam istisna satırı (hangi /proc/self/fd numarası, hangi DataSource).
- "short build" / "the encode ended after X of Y frames" → 2. düzeltme
  yetersiz; X ve Y değerleriyle birlikte.
- Çıktı boyutu yanlış (ffprobe) → 3./5. düzeltme; ffprobe çıktısını
  aynen (rotasyonlu klipse rotation bilgisini de).
- Başka bir `ritim-proxy: failed reason=...` satırı → reason metni aynen
  (h264-fallback adayı işaretliyse onunla birlikte).

ffprobe komutları (proxy dosyasını bilgisayara çekip):
```
# proxy cache: filesDir/cache/proxies (ProxyDirs — filesDir, cacheDir değil)
adb shell ls -R /storage/emulated/0/Android/data/com.ritim.ritimcraw/files/cache/proxies/
adb pull /storage/emulated/0/Android/data/com.ritim.ritimcraw/files/cache/proxies/ <hedef>
ffprobe -v error -select_streams v:0 -show_entries \
  stream=width,height,codec_name,pix_fmt,r_frame_rate,nb_frames \
  -of default=noprint_wrappers=1 <proxy.mp4>
ffprobe -v error -count_packets -select_streams v:0 \
  -show_entries stream=nb_read_packets -of csv=p=0 <proxy.mp4>
```
Beklenen: `codec_name=hevc`, `pix_fmt=yuv420p10le` (10-bit kaynakta),
`width/height` = CPU yolu geometrisi (portrede 1080x1920),
`nb_read_packets` = kaynağın kare sayısı.

DÜRÜST NOT — H.264 FALLBACK BU SÜRÜMDE KABLOSUZ: başarısız bir 10-bit
HEVC build'i kuyruk kaydına "h264-fallback candidate" işaretini taşır ama
bu işareti okuyup kuyruğa yeni bir build atan taraf HENÜZ KODLU DEĞİL
(AppNav/ProxyRuntime'da okuyan yok). Sahip cihazda 10-bit HEVC encoder'i
olmayan bir durum görürse: proxy Failed olarak görünür (bildirimde neden
metniyle birlikte) ve bu beklenen bir davranıştır — 8-bit H.264'e otomatik
düşüş bu sürümde yok; manuel yeniden deneme aynı ayarları tekrar dener.

NOT (denetçi maddesi b): gece raporundaki ffprobe ölçümleri ÜRETİM
KANITI DEĞİLDİR — Transformer cihazda hiç başlamadı (wrong-thread
patlaması); o sayılar Mac üzerindeki MASAÜSTÜ REFERANS dönüşümüydü
(ffmpeg, aynı hedef boyut/bitrate). Tek gerçek üretim kanıtı bu
talimatın sabah cihaz koşusudur.

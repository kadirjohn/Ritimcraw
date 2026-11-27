# TEST-INSTRUCTIONS — GPU proxy (Transformer path), 2026-11-28 device fix

Sahibin sabah cihaz testi için talimat. Bu daldaki düzeltmeler (üç bulgu):

1. **Wrong thread**: `Transformer.start/cancel/getProgress/removeAllListeners` Media3
   1.5.1'de looper doğrulamasından geçiyor (`verifyApplicationThread`,
   Transformer.java ~1631). Cihazda `Create proxy` → `ritim-proxy: failed
   reason=Transformer is accessed on the wrong thread` (23:52, 3 deneme).
   Düzeltme: tüm korunmuş çağrılar artık `Handler(thread.looper).post {}`
   ile proxy-transformer HandlerThread'ine POST ediliyor; await/progress
   döngüsü engine thread'inde kalıyor.
2. **99 % clamp**: Media3'in yüzdesi çalışma sırasında asla 100 olmaz
   (ExoPlayerAssetLoader.getProgress -> `Math.min(percent, 99)`). Tamamlanan
   her build "short build" diye düşerdi; düzeltme: Ok dönüşünden önce son
   `onProgress(frames, frames)` adımı adapter'den gidiyor.
3. **Portre geometrisi**: `Presentation.createForHeight(1080)` + portre
   ScaleAndRotate kısa kenarı 608/304 seviyesine düşürüyordu; düzeltme:
   `Presentation.createForWidthAndHeight(hedefW, hedefH,
   LAYOUT_SCALE_TO_FIT)` — hedef CPU yoluyla birebir aynı sayı
   (`ProxyGpuSpec.gpuOutputSize` = `ProxyDownscale.outputSize`).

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
- "short build" / "the encode ended after X of Y frames" → 2. düzeltme
  yetersiz; X ve Y değerleriyle birlikte.
- Çıktı boyutu yanlış (ffprobe) → 3. düzeltme; ffprobe çıktısını aynen.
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

NOT (denetçi maddesi b): gece raporundaki ffprobe ölçümleri ÜRETİM
KANITI DEĞİLDİR — Transformer cihazda hiç başlamadı (wrong-thread
patlaması); o sayılar Mac üzerindeki MASAÜSTÜ REFERANS dönüşümüydü
(ffmpeg, aynı hedef boyut/bitrate). Tek gerçek üretim kanıtı bu
talimatın sabah cihaz koşusudur.

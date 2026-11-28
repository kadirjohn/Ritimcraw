# TEST-INSTRUCTIONS — GPU proxy (Transformer path), 2026-11-28 device fix

Sahibin sabah cihaz testi için talimat. Bu daldaki düzeltmeler (en yeni
önce): MCRAW proxy GEOMETRİ düzeltmesi v2 (Bölüm B — denetçi RED'in
bulgusu: v1 kırpıyordu), MCRAW nötr develop proxy (Bölüm B), play/pause
renk (Bölüm C), önceki 6 GPU-proxy bulgusu (Bölüm A).

## BÖLÜM A — MP4 GPU proxy (önceki 6 bulgu, sabah testi BEKLEMEDE)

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

## BÖLÜM B — MCRAW nötr develop proxy (2026-11-28 gece, bu iş; GEOMETRİ DÜZELTMESİ v2)

**Ne değişti:** `.mcraw` klibinde `Create proxy` artık ÇALIŞIR (önce
MediaExtractor'a giren .mcraw OPEN_IO hatası veriyordu). Yeni yol:
CFA azaltma (hücre-hizalı binning, önizlemenin kendi yolu) → nötr GPU
develop (demosaic + as-shot WB, grade YOK) → sabit log-benzeri proxy
transferi (eğri v1 DEĞİŞMEDİ: linear 1.0 → code 0.5, linear 16.0 →
code 1.0) → 10-bit HEVC Main10 encoder Surface. Kare PTS'leri kaynakla
birebir.

**GEOMETRİ DÜZELTMESİ (denetçi RED, bu dalın 3. commit'i):** v1 build
TAM CFA'yı (örn. 4080x3060) küçük encoder yüzeyine 1:1 blit ediyordu —
oturumun blit'i "never resampled" tasarımı olduğundan kare KÖŞEDEN
KIRPILIYORDU (ölçeklenmiyordu). v2: azaltma develop'dan ÖNCE köprüde
yapılır (reduceCfaBinned, önizleme kuyruğunun kendi hücre-hizalı
matematiği — 2x2 Bayer deseni korunur) ve encoder yüzeyi AYNI
azaltılmış boyutta yapılandırılır; blit 1:1 kopya kalır. Eğri aynı,
sürüm alanı 2'ye çıktı → eski v1 proxyliler imza ile STALE (yeniden
üretilir).

Adımlar (sahip, cihazda):
1. Bir MCRAW klip aç, `Create proxy`'ye dokun. Build **Ready** olmalı.
   (Cihazda önceden v1 proxy üretildiyse imza değiştiğinden otomatik
   yeniden üretilir — eski dosya oynatılmaz.)
2. Oynat: akıcı olmalı; renk NÖTR bir develop görünümü (grade yok —
   pozlama slider'ı 0'da bırakılırsa orijinal pause karesine yakın).
3. **Kırpmama testi (yeni, kritik):** karenin KÖŞELERİ tam olmalı —
   vizörde görünen çerçeve kenarları (bir köşeye yakın bir nesneyle
   çekilmiş klip en iyisi) proxy oynatımında da EKSİKSİZ görünmeli.
   v1'de sağ/alt kenar kesik görünürdü.
4. **Grade canlılığı testi (kritik):** OYNATIRKEN pozlama slider'ını
   çekin — kare AYDINLANMALI/KARARMALI (proxy üzerinde grade canlı;
   oynatma sırasında sabit log görünümü KALMAMALI). Sonra DURAKLATIN:
   tam çözünürlüklü orijinal kare yine grade'li görünmeli (pause karesi
   orijinalden — sahip kuralı, değişmedi).
5. Duraklatıp bırakınca play/pause RENK TUTARLILIĞI (Bölüm C) aynı
   klipte de aranır.

Beklenen (ffprobe):
```
codec_name=hevc, pix_fmt=yuv420p10le, kısa kenar 1080'YE EŞİT VEYA
BİRAZ ALTINDA (binning hücre adımları: 3840x2160 → 1920x1080 TAM;
4080x3060 → 1360x1020 — hücre hizası 1080'yi biraz aşabilir altında
kalır, asla ÜSTÜNE çıkmaz; azaltma hiçbir zaman up-scale değil),
nb_read_packets = kaynağın kare sayısı
```
Portre (rotation 90): kayıt eksenlerinde 3840x2160 → azaltılmış sensör
ızgarası 1920x1080 → DİK çıktı 1080x1920 (kısa kenar 1080).

## BÖLÜM C — PLAY/PAUSE RENK TUTARSIZLIĞI (sahibin 02:3x bulgusu)

**Belirti:** MP4 Log klip PLAY'de LOG (graded değil), PAUSE'de graded.
**Kök neden (kod düzeyinde kanıtlandı):** ENCODED proxy'nin pikselleri
kaynağınkiler (Transformer KEEP_HDR tone-map yapmaz), AMA donanım
encoder kendi container color tag'lerini YAZAR — color anahtarı
verilmeyen HEVC encoder çıktıyı "SDR video" (COLOR_TRANSFER 3) olarak
etiketler. Oynatma `EncodedColorSpec.fromMediaFormat` bu tag'i
Rec.709OETF diye çözer → Mi-Log verisi YANLIŞ ters eğriyle "lineer"
yapılır → PLAY düz/graded-olmayan görünüm. PAUSE karesi orijinalin
session'ından geldiği için (ProxyPlaybackPolicy.sourceFor SETTLE →
ORIGINAL) doğru graded görünür → tutarsızlık.
**Düzeltme:** proxy'nin transferi ARTIK KAYNAĞIN kendi transferi
(proxy'nin pikselleri kaynağın — kod düzeyinde kök kural): oynatma
session'ı kaynağın ölçülmüş metadata transfer'ı ile açılıyor
("untagged" → MiLog pin'i; sdr-video → Rec709; st2084/hlg → kendi).
Pause-orijinal kuralı AYNEN kaldı (sahip kararı) — yalnız PLAY'deki
yanlış decode giderildi.

Adımlar (sahip, cihazda):
1. Mi-Log 4K60 klibi AÇIN (proxy'si hazır olsun; yoksa önce üretin).
2. OYNATIN: kare graded görünmeli — slider'ları oynatmadan once bile
   (grade nötrse bile log-DEĞİL, düz SDR-yumuşak görünüm; grade varsa
   grade'in görünümü).
3. DURAKLATIN: tam çözünürlüklü kare — PLAY'dekiyle AYNI grade görünümü
   (fark yalnız çözünürlük/netlikte olmalı, RENKTE değil).
4. POZLAMA slider'ını değiştirip tekrar oynatın-duraklatın: her iki durum
   da aynı anda aydınlanmalı/kararmalı; play'de "log gibi düz" geri
   dönmemeli.

Başarısızsa ne yazılacak (logcat):
- `ritim-proxy: failed ...` satırı → reason metni aynen.
- PLAY'de hâlâ log görünümü → Bölüm C düzeltmesi yetersiz;
  `ritim-trace`'te `encoded open: ... raw[standard=.. range=.. transfer=..]
  -> spec[matrix=.. transfer=..]` satırını alın (proxy açılışının kendi
  çözümlemesi) + hangi klip (Mi-Log mu, SDR-etiketli mi).
- MCRAW proxy build başarısız → `ritim-proxy: failed reason=...` aynen
  (h264-fallback adayı işaretliyse onunla).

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
ffprobe -v error -select_streams v:0 -show_entries \
  stream=color_transfer,color_range,color_primaries \
  -of default=noprint_wrappers=1 <proxy.mp4>
```
Beklenen: `codec_name=hevc`, `pix_fmt=yuv420p10le` (10-bit kaynakta),
`width/height` = azaltma planının DİK boyutları (portrede 1080x1920;
MCRAW kısa kenar 1080'ye eşit ya da binning hücresi kadar altında —
asla üstünde, Bölüm B), `nb_read_packets` = kaynağın kare sayısı.
`color_transfer` alanı
DEĞİŞEBİLİR (encoder'ın kendi yazdığı) — oynatma artık container
etiketine DEĞİL kaynağın ölçülmüş transfer'ine güveniyor (Bölüm C);
etiket yanlışsa bile görünüm doğru olmalı, etiket sadece bilgi.

DÜRÜST NOT — H.264 FALLBACK BU SÜRÜMDE KABLOSUZ: başarısız bir 10-bit
HEVC build'i kuyruk kaydına "h264-fallback candidate" işaretini taşır ama
bu işareti okuyup kuyruğa yeni bir build atan taraf HENÜZ KODLU DEĞİL
(AppNav/ProxyRuntime'da okuyan yok). Sahip cihazda 10-bit HEVC encoder'i
olmayan bir durum görürse: proxy Failed olarak görünür (bildirimde neden
metniyle birlikte) ve bu beklenen bir davranıştır — 8-bit H.264'e otomatik
düşüş bu sürümde yok; manuel yeniden deneme aynı ayarları tekrar dener.

DÜRÜST NOT — GÖRSEL DOĞRULAMA: bu gece ajanı görüntü/video KÖR (kural:
ekran görüntüsü yok, piksel yargısı yok). Yukarıdaki renk adımlarının
hepsi sahibin sabah cihaz turunun görsel onayına muhtaç; kod yalnız
sayısal parite (transfer ters eğrisi, exact inverse, JVM testleri)
kanıtı taşır. MCRAW proxy'nin cihaz hızı + ısı + Main10 varlığı da
"doğrulanmadı" — ölçüm listesi Bölüm B'de.

NOT (denetçi maddesi b): gece raporundaki ffprobe ölçümleri ÜRETİM
KANITI DEĞİLDİR — Transformer cihazda hiç başlamadı (wrong-thread
patlaması); o sayılar Mac üzerindeki MASAÜSTÜ REFERANS dönüşümüydü
(ffmpeg, aynı hedef boyut/bitrate). Tek gerçek üretim kanıtı bu
talimatın sabah cihaz koşusudur.

---

## BÖLÜM D — ENCODER PREWARM (perf-encoder-prewarm dalı, 2026-11-28 gece)

Ne yapıldı: uygulama açılışında ARKA PLANDA bir HEVC Main10 encoder
açılıp YAPILANDIRILIYOR (başlatılmıyor — start işin kendi adımı kalır,
Rawr'ın kuralı). İlk proxy build'i / export'u tam AYNI şekli istediğinde
codec'i hazır alır (create+configure ~70 ms kendi "preparing" fazından
gider); farklı şekil → dürüst miss, normal yol BİREBİR aynı. İş bitince
havuz aynı şekil için yeniden dolar (arka arkaya aynı şekil işlerde
kazanç). Tek slot — aynı anda en fazla 1 iş codec'i + 1 sıcak codec;
işin codec'i release olduktan SONRA doldurulur (2026-11-27 MCRAW codec
kaynak ölümü dersi: "Failed to query component interface for required
system resources: 6"). Kapı: `debug.ritim.prewarm 0` = kapat (yalnız
debug derlemede okur; release hep açık).

JVM tarafı: karar tablosu saf sınıfta (EncoderWarmupPolicy — hit/empty/
mismatch/expired, TTL 120 s, 11-alanlı exact kimlik: mime, boyutlar,
bitrate, fps, GOP, Main10 + RENK ETİKETLERİ (color-standard/range/
transfer) + bitrate mode; bir HLG/HDR10/CBR şekli SDR etiketli sıcak
girdiyi ASLA alamaz — dürüst mismatch + release, yanlış etiketli codec
kimseye verilmez) + 20 yeni test; Android tarafı ince adaptör (MediaCodec
yaşam döngüsü — cihaz ayağı).

Süpervizör REJECT düzeltmeleri (2026-11-28/29 gece, iki cihaz-patlayan
bulgu): (1) RENK KAYMASI — havuzun formatı artık 10-bit HEVC'te
BT709/LIMITED/SDR_VIDEO etiketlerini VE device-probe'lanan Main10
level'ını koyuyor (ProxyMcrawEncoder'ın kendi formatıyla alan-alan
birebir; etiketsiz Main10 = c2.qti.hevc.encoder bt2020/smpte2084
etiketler → oynatmada sahte BT.2020→Rec.709 matrisi, 9f95 cihaz dersi).
(2) ÇİFT CONFIGURE ÇÖKÜŞÜ — havuzdan alınan codec ZATEN configure'lu
gelir; export'un Surface modu ikinci configure'u artık ATLIYOR (MediaCodec
kuralı: configure yalnız Initialized state'te; ikincisi
IllegalStateException = surfaceInputUnavailable = temiz CPU restart,
prewarm'un amacının tersi). Cihaz turlarında `take hit` sonrası
`surfaceInputUnavailable` GÖRÜLMEMELİ — görülürse bu düzeltme geri
düşmüş demektir.

Sahip cihaz turu (ölçüm — bu bölümün ana amacı):
1. APK kur, uygulamayı AÇ, 10 sn bekle (sıcak codec'in arkada açılması
   için). `adb logcat -s ritim-prewarm` → `warm spec=hevc-1080x1920
   br=8400000 fps=30 kfi=0.5 m10` satırını görmen lazım (~1-2 sn içinde).
2. 30 fps bir MCRAW klip seç (yoksa 60p olur → miss beklenir), Create
   proxy. Logda: `take hit spec=... ageMs=...` (İLK proxy açılışı
   kısalır) YA DA `take miss reason=mismatch` (sonraki iş dolar, ikinci
   build hit alır).
3. Build bitince logda tekrar `warm spec=...` (refill) görünmeli.
4. AYNI klip türünden İKİNCİ bir proxy üret: bu kez `take hit` + küçük
   ageMs beklenir — ilk "preparing" fazı gözle görülür kısalmalı [~].
5. Export (10-bit HEVC Surface planı): aynı log deseni.
6. Kapı kapalı deneme: `adb shell setprop debug.ritim.prewarm 0` +
   uygulamayı yeniden aç → log sessiz (warm yok), proxy/export normal
   yoldan çalışır (hiçbir şey bozulmamalı).

Beklenen log sözlüğü (`adb logcat -s ritim-prewarm`):
- `warm spec=<şekil>` — arka planda codec açıldı+yapılandı
- `warm failed reason=<neden>` — açılış reddedildi (dürüst: sessiz
  düşüş, uygulama çalışmaya devam)
- `take hit spec=<şekil> ageMs=<ms>` — iş hazır codec'i aldı
- `take miss reason=empty|mismatch|expired spec=<şekil>` — dürüst miss
- `release reason=mismatch|expired|refill|clear|gate-off` — slot
  boşaltıldı (yanlış yapılandırılmış codec'i kimseye vermemek için)

Bozuksa ne yazılacak: yukarıdaki satırlardan hangisi görünmüyorsa o
adım çalışmıyor demektir; `take miss`'in reason'ı hangi eşleşme
alanının ayrıştığını söyler (bitrate/fps farklı → mismatch normal,
aynı klip türünde tekrar miss ise hata). Uygulama crash'iyse
`adb logcat -s AndroidRuntime` çıktısıyla birlikte rapora.

KOORDİNATÖR ölçümü: ilk proxy build'inin "preparing" süresi
`ritim-proxy` ilerleme satırlarının ilk-zaman damgasından; A/B = aynı
klipte prewarm açık (hit) vs kapalı (`setprop debug.ritim.prewarm 0`).
Doğrulanmayanlar: cihazda gerçek ms kazancı [~] (gece ajanı cihaza
dokunmaz); eşzamanlı codec limiti davranışı (refill, işin release'inden
SONRA koştuğu için tasarımda güvence, cihaz kanıtı yok).

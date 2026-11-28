# IMAGE_STAB_AUDIT — mevcut kod + Klipp `track.rs` denetimi (P0, brif madde 1)

Tarih: 2026-11-27 (gece ajanı). Dal: `feat-image-stabilization`. Girdi: brif
(`01 stabilization : frame-based no-gyro/IMPLEMENT-BRIEF.md`), araştırma
(`STTABILIZATION-RESEARCH-RESULTS.md` §0/§8/§10), `docs/IMAGE_STAB_PLAN.md`
(S0 tasarımı + §4.1/§4.1b ölçüm kayıtları), repoda `core/src/ImageStab*.cpp`,
`OpticalSync.cpp`, `Warp.cpp`, `Stabilization.cpp`, `jni_bridge.cpp` ve Klipp
`rust/src/track.rs` + `ColorTools.kt`/`LivePreview.kt`/`McpBridge.kt`.

Denetim sorusu (brif): dönüşüm yönü, matris birleştirme, ızgara, ileri-geri,
RANSAC, geçersiz piksel anlamı, kaynak geometrisi — mevcut vs eksik.

**Kısa sonuç:** S1–S3 çekirdeği (KLT + ileri-geri + RANSAC similarity + plan +
kırpma garantisi + 32 B/kare önbellek) zaten kodlu, belgeli ve testli
(`docs/IMAGE_STAB_PLAN.md` §4.1/§4.1b: 30 doctest vakası + gerçek klip
ölçümleri; masaüstü 0.36–0.37x gerçek zaman). Brifin P0 maddelerinden **MCRAW
kolunda** eksik olan: sahne-kesmesi/boşluk ayrımı, similarity başarısızken
öteleme fallback'i, UI (S5 hiç kodlanmamış: `showStabilization = MCRAW`,
görüntü motoru için sekme yok, debug bayrak kapısı yok) ve **MP4 kolu tamamen
yok** (analiz besleyicisi de, warp uygulaması da `EncodedMp4Session`'da yok).
Timeline export `renderFrame(..., null)` ile hâlâ stabilizasyonsuz.

---

## 1. Mevcut durum — satır referanslı tablo

| Brif P0 maddesi | Durum | Nerede (dosya:satır) | Not |
|---|---|---|---|
| KLT piramit + ileri-geri | VAR | `core/src/ImageStab.cpp:55` (lkLevel), `:118` (lkPyramid), `:445-457` (ileri+geri + `fbMax`) | 3 seviye, 16x16 pencere, ≤15 iter, FB eşiği 1 px; Klipp `track.rs:16-27` sabitleriyle aynı aile (Klipp 0.02 LK_EPS, burada 0.01 px) |
| Izgara köşeler (Shi-Tomasi) | VAR | `ImageStab.cpp:143-258` (pickCorners) | 12x8 hücre, hücre başı ≤3, ≤150 nokta; **eşikler göreceli** (`qualityRel`/`floorGradRel` `lumaScale`'e göre, `ImageStab.h:73-77`) — brifin "log klipte eşik" kaygısı karşılanmış |
| RANSAC similarity (2 nokta) + LSQ | VAR | `ImageStab.cpp:471-526` | 150 iterasyon, MSAC maliyeti, inlier eşiği 1.5 px, sabit tohum (determinizm; `ImageStab.h:21-24` sözleşme) |
| Uzamsal kapsama | VAR | `ImageStab.cpp:527-536` | 3x3 hücre doluluğu → `coverage`; durum eşiğine girer (`:538-541`) |
| Dönüşüm yönü / birleştirme | VAR, belgeli | `ImageStab.h:11-19` (kural), `ImageStabPlan.cpp:286-305` (`P_i = Δ_i ∘ P_{i-1}`) | Birim: yükseklik-normalize `(u,v)`; kare kaydı ÖNCEKİ→ŞİMDİ içerik hareketi; `simCompose` (`ImageStabPlan.cpp:12-19`) matris çarpımı sırasını tek yerde tutar |
| Kayıp çift: hız 2 kare tut | VAR | `ImageStabPlan.cpp:296-303` (plan), `ImageStab.cpp:782-797` (priorFromRecords) | Klipp `global_step`'in "last_ok yoksa ID öngörü" yerine 2-kare hız tutma; araştırmanın "long gap → dur" önerisi karşılanır |
| Güven: durum + bileşenler | KISMEN | `PairRecord` (`ImageStab.h:172-180`): inlierRatio8/coverage8/residualMilliPx; klip skoru `image_stab_measure`'da (`§4.1b` madde 7: 0.4·okFrac+0.25·medInlier+0.2·coverage+0.15·(1−resNorm), gerçek 3 klip: 0.99/0.93/0.73) | Formül C++ üretimde DEĞİL — yalnız ölçüm aracında; JNI `nativeImageStabProbe` bileşenleri döndürüyor (`jni_bridge.cpp:6282-6324`), UI sınıflaması (İyi/Orta/Zayıf/Kullanılamaz) yazılmamış |
| Sahne kesmesi / boşluk | YOK | — | `Lost` statüsü var ama KESME ile karışır: plan `Lost`'ı "hız tut" ile işler (`ImageStabPlan.cpp:296-303`), kesme boyunca yumuşatma BAĞIMSIZ DEĞİL (brifin ve plan §3.10 "kesmenin iki yanında bağımsız süzme" gereği). Sınırlı doku → `Lost` olur, ama flash/kesme tespiti (histogram farkı + inlier çöküşü) kodlanmamış |
| Öteleme fallback | YOK | — | Similarity fit başarısızsa `Lost` (hız tutma devreye girer). `OpticalSync.cpp:100-129`'da 2 geçişli SAD öteleme ARANMASI var (gyro sync için) ama `estimatePair`'e bağlı değil. Araştırma §1.1 "saf translation'a düşmek yanlış similarity'den iyidir" — kodlanmamış |
| Smooth/Lock planı | VAR | `ImageStabPlan.cpp:349-360` (Lock = aralık medyanı; Smooth = hız-uyarlamalı çift yönlü `:361-388`) | PTS tabanlı dt (`:265-281`); VFR/dayalı klip orta dt ile dolgu |
| KESİN kırpma koruması | VAR | `requiredZoom` (`ImageStabPlan.cpp:224-250`, kapalı formül), `coverageSlackPx` (`:252-255`, çalışma zamanı bileşiminin AYNISIYLA köşe testi), `composeWarpM` (`ImageStab.cpp` → `ImageStab.h:331-339` TEK tanım; JNI çözücü ve planner aynı fonksiyonu çağırır) | 5000 rastgele yürüyüşte `invalidSampleFrames == 0` (`plan §4.1`); 6 tur küçült-yeniden yumuşat + son çare kare başına `a=0` (`ImageStabPlan.cpp:386-460`) |
| Zoom limiti aşılırsa düzeltme azaltma | VAR | `aRaw` ikili arama (`:362-383`), `a_i = Gauss(rollingMin)` üst sınırı, `limitedFraction` istatistiği | Klipp'in 25 tur "yumuşat↔projekte" döngüsünün kapalı biçimli kardeşi |
| 32 B/kare önbelleği | VAR | `PairRecord` 32 bayt (`ImageStab.h:169-180`), serileştirme + CRC32 + atomik yazma (`ImageStab.cpp:700-790`), checkpoint/`analyzeSource` devamı (`ImageStabSource.cpp:22-115`) | 56 bayt başlık; `analysisVersion=1` yanlış sürüm = `BadVersion` → "analiz yok" (`ImageStabCache.kt:65-72` karşılığı) |
| İptal/devam/geçersizleme | VAR | JNI job slotları (`jni_bridge.cpp:6192-6216`), `ImageStabAnalysisService.kt:227-312` (duraklat: export/oynatma/termal, histeresisli), `ClipDeletion` analizi siler (`AppNav.kt:3150-3157`) | Slider/seek yeniden analiz ETMEZ: önbellek anahtarı `fingerprint+v1` (`ImageStabCache.kt:18-21`) |
| Ortak gri analiz görüntüsü | KISMEN (MCRAW) | `cfaToLuma` (`ImageStab.cpp:556-605`): black-level + 2x2 eş-ağırlık (R+2G+B)/4 + alan ort. + sqrt eğrisi, 640 uzun kenar | Brifin "CFA yeşil 2x2 ortalama"sının güçlendirilmiş hali (2 yeşili 1D dizmek yerine 4 örnek ortalaması — araştırma §5'in eleştirisi giderilmiş). **MP4 Y-düzlemi yolu YOK** |
| MP4 (encoded) kaynağı | YOK | `analyzeSource` yalnız `rawedit::Source` (MCRAW) okur (`ImageStabSource.cpp:24`); `EncodedSource.kt:1012` (renderFrame) Y düzlemini develop'e verir ama analiz beslemesi yok; `EncodedMp4Session.kt:31`: "Stabilization is not part of encoded v1: renderFrame ignores any gyro path" (`:145`) | Brif: "MP4 VE MCRAW'da çalışsın" — encoded besleyici + warp kancası gerekiyor |
| Preview = export aynı dönüşüm | VAR (MCRAW) | `WarpResolver.kt:65-121` (tek karar noktası), `ImageStabPlan` normalize uzayda çözülür; plan §4.1: 1280 vs 3840 geometri farkı < 1e-9 | Parite ≤1 LSB ölçümü: `GpuParityTest` ailesi mevcut; görüntü motoru vakaları A7 `ExportAbSweep`'e eklenmiş (`Mp4Exporter.kt:3086+`) |
| Timeline export | YOK | `TimelineMp4Exporter.kt:371-373`: `session.renderFrame(handle, f, grade, lutPath, null)` — gyroPath = null → hiçbir motor | Brif: "Timeline export'u image motorunda da" |
| Stabilize sekmesi (S5 UI) | YOK | `ClipEditorScreen.kt:469` `showStabilization = path == MCRAW`; `FrameStabilizeBody` (`:8007`) yalnız gyro gövdesi; `StabilizationGate.gyroWorkAllowed()` false → pasif toggle + "gyro duraklatıldı" notu (`:8030-8050`) | Brifin "genişlet" gereği: görüntü motoru gövdesi, güven göstergesi, analiz durumu, Yeniden analiz — hiçbiri kodlu değil |
| Bayrak varsayılan KAPALI + debug setprop | KISMEN | `FeatureFlags.kt:30` `IMAGE_STABILIZATION_ENABLED = false` (derleme sabiti); `debug.ritim.imagestab` ÖZELLİĞİ YOK (proxy deseni `FeatureFlags.kt:47-79`'da var, kopyalanabilir) | Debug cihazda açma kapısı yok — brifin `setprop debug.ritim.imagestab 1` maddesi karşılanmamış |
| Xiaomi ölçüm komut listesi | YOK | — | Bu denetimle birlikte TEST-INSTRUCTIONS.md'ye yazılacak (aşağıda) |

## 2. Klipp `track.rs` karşılaştırması (denetlenen özellikler)

Klipp `rust/src/track.rs` (2024 satır) — Ritimcraw portunun kaynak ailesi:

| Özellik | Klipp (`track.rs`) | Ritimcraw (`ImageStab.cpp`) | Fark |
|---|---|---|---|
| LK pencere/sezgi | `WIN=16`, `MAX_LEVELS=3`, `LK_ITERS=15`, `FB_MAX=1.0`, `prior` = son başarılı Sim (`:371-378`) | aynı aile (`ImageStab.h:78-83`); prior = son 2 kayıpta hız (`ImageStab.cpp:782`) | Eşdeğer; Ritimcraw'da ek: `minEig` luma ölçeğine göreceli (`:119-121`) |
| Shi-Tomasi | 7x7 (`DET_R=3`), `DET_REL=0.01` mutlak tabanlı (`:30-33`), `MARGIN=10` | 5x5 kutu (`pickCorners` `:143`), EŞİKKLER GÖRELİ (`qualityRel=0.02`, `floorGradRel=0.005`, `lumaScale`'e göre) | Ritimcraw daha iyi: log/karanlık klip eşik kayması yaşamaz (plan §4.1 kalibrasyonu) |
| Izgara | `G_COLS=12, G_ROWS=8, G_PER=3, G_MIN=12` (`:61-65`) | 12x8, hücre başı 3, ≤150; `okMinInliers=15` (`ImageStab.h:89`) | Eşdeğer |
| RANSAC | 2 nokta, `RANSAC_ITERS=150`, `INLIER_PX=1.5`, `SEED=0x9E3779B9` (`:27-28, 38`) | MSAC maliyetli 2 nokta, 150 iter, 1.5 px, xorshift64 sabit tohum (`:470-494`) | Eşdeğer; MSAC puanlaması Klipp'in ham inlier sayımından daha kararlı |
| Arka plan halkası / nesne-arka plan ayrımı | VAR (`BG_IN/BG_OUT/BG_DECAY...` `:43-58`, `isbg/age/dev` durum `:184-191`) — güç penceresi izleme için | YOK — stabilize kolu için gereksiz (tam kare ızgarası zaten arka plan ağırlıklı) | Bilinçli azaltma: stabilization `global_step`'te (`:367-395`) Klipp bile halkayı kullanmıyor |
| Toplam dönüşümü zincirleme | `anc` referans çerçevesi + her karede yeniden fit (`:189-192`) — sürüklenmeyi ölçer | `P_i = Δ_i ∘ P_{i-1}` zincirleme (`ImageStabPlan.cpp:286`) | Klipp'in "anahtar kareye yeniden fit" fikri drift'e dayanıklı; Ritimcraw'da ölçek birikmesi görüldü (plan §4.1b madde 3: yürüyüş klipsinde scale 1→22) — S11 açık maddesi, v1 dışı |
| Kilitli zoom çözümü | `solve()`: 14 adımlı ikili zoom + 25 tur projeksiyon-yumuşatma (`Grade.kt:1104-1138`), düz gauss | kapalı formül `requiredZoom` + Gauss(rollingMax) + hız sınırı + 6 tur düzeltme azaltma (`ImageStabPlan.cpp:362-460`) | Klipp"in döngüsü ile aynı garanti (köşe testi), daha az tur; 5000 yürüyüş testi kanıtlı |
| Ölçek kanalı | serbest (dx, dy, s, r; `TrackResult`) | serbest logS — aynı | her ikisi de parallax'ta ölçek biriktirebilir; araştırma §0/9 doğru: v1 sınırı |

`ColorTools.kt:1113-1170` (`StabService`): analiz koreografisi (progress
durumu, iptal, mesaj, zoom cap uyarısı) — S5 UI'sının alınacak deseni.
`McpBridge.kt:320-349`: otomatik test için stabilize op'u (Ritimcraw tarafında
karşılığı yok, gerek de yok). `LivePreview.kt:393-421`: hâlâ düzeltmesi
oynatma zinciriyle AYNI düzeltmeyi kullanır (preview=export paritesi emsali).

## 3. Eksiklerin listesi (bu dalda yapılacaklar)

1. **MP4 kolu**: encoded Y-düzlemi → 640'lık luma besleyicisi (MediaCodec
   decode, tam kare RGBA okuma YOK — yalnız Y düzlemi küçültmesi), analiz
   `analyzeSource`'ın encoded ikizi; warp'ı `developEncoded` sonrası CPU
   `warpFrame` kancası (rotasyondan önce — plan §3.5 kuralı).
2. **Sahne kesmesi/boşluk**: `Lost`'tan ayrı bir kesme bayrağı (inlier çöküşü
   + ani kare farkı) + plan tarafında kesme boyunca bağımsız yumuşatma.
3. **Öteleme fallback'i**: similarity fit başarısız/şüpheli olduğunda inlier
   üzerinde sağlam (RANSAC medyan) öteleme; yanlış similarity üretmemek için.
4. **Güven sınıflaması**: JNI probenun bileşenlerinden klip skoru C
   (formül plan §3.10, ağırlıklar §4.1b madde 7 ile aynı) → İyi/Orta/Zayıf/
   Kullanılamaz + neden; güvenilmez aralık uyarısı.
5. **S5 UI**: Stabilize sekmesi görüntü motoru gövdesi (Aç/Kapat, Strength,
   Smooth/Lock, Zoom limiti, analiz durumu %x→Hazır, güven, Yeniden analiz),
   `showStabilization` genişletme, en+tr, a11y.
6. **Debug kapısı**: `debug.ritim.imagestab` setprop deseni (yalnız debug
   okur; proxy bayrağının `resolveProxyEnabled` kuralı).
7. **Timeline export**: `TimelineMp4Exporter` frame döngüsünde
   `WarpResolver` + analiz hazırlığı.
8. **Xiaomi ölçüm komut listesi**: TEST-INSTRUCTIONS.md'ye sahibin cihazda
   koşacağı komutlar (süre/ısı/logcat etiketleri).

## 4. Yanlış stabilizasyon riskleri (brifin "hızdan önce" kuralı)

- Ölçek kanalı birikmesi (plan §4.1b): yürüyüş klipsinde yol bozulabiliyor;
  v1 zaten dürüst raporluyor (`limit%=100`, plan hiç düzeltme uygulamıyor) —
  yanlış stabilizasyon DEĞİL, hiç stabilizasyon değil. v1'de kabul, S11'de
  düzeltilecek.
- `Lost`'un kesme ile karışması: bir kesmede hız tutma 2 kare sürer, sonra
  durur — kesme ötesinde hedef yol sıfırlanmaz; düzeltme kesme sonrası
  birkaç kare kayabilir. Madde 3-2 (kesme bayrağı) bunu kapatır.
- Encoded'da kamera EIS'i zaten var olabilir: analiz EIS'li kaynağı ölçer,
  stabilization ekleme yapar — kabul (kullanıcı seçimi), cihaz testinde
  gözlemlenecek (TEST-INSTRUCTIONS'e not).

Denetim tamamlandı; kod bu belgeyle sıralanır (madde 1 → belge, 2 → kesme +
fallback + MP4 kolu, 3 → UI + bayrak + timeline, 4 → ölçüm listesi).

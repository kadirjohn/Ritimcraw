# EXPORT_BACKGROUND — arka plandaki export'un ömrü, CPU uyanıklığı ve süre sınırları

Dal `fix-export-background-rob`, taban main @ `b1138b73`. Brif: `09 wake lock :
export background robustness` (2026-11-28; sahibin gözlemi: export başlatıp
uygulamadan çıkacak, ekran kapanacak — arka plan servisi bunu sağlam taşımalı).

Bu doküman brifin 5. maddesi: servis ömrü, wake lock politikası, `onTimeout`
ve süreç ölümü davranışı — tek yerde, kod referanslarıyla.

---

## 1. Servis ömrü (mevcut mimari, değişmedi)

İki ince servis, aynı şekil:

- `ExportForegroundService` (app/src/main/java/com/ritim/ritimcraw/export/ExportForegroundService.kt)
- `ProxyForegroundService` (app/src/main/java/com/ritim/ritimcraw/proxy/ProxyForegroundService.kt)

Özellikler: `foregroundServiceType="dataSync"`, `START_NOT_STICKY`,
`android:exported="false"`. Kararların TÜMÜ JVM-test'li controller'da
(`ExportForegroundController` / `ProxyForegroundController`); servis sınıfı
yalnız framework çağrılarını yapar. Ömrü kuyruğun kendi durum geçişleri belirler:

- **Başlangıç**: iş RUNNING'a (proxy'de Building'e) döner dönmez
  `startForegroundService` (kuyruğun `foreground.start` kancası). Servis
  kendi `onStartCommand`'ında hemen `startForeground` yapar.
- **Bitiş**: terminal yazımdan hemen sonra `foreground.stop` → sink servise
  ACTION_STOP gönderir → servis `stopForeground(REMOVE)` + `stopSelf()`.
  **Servis işinden uzun yaşamaz** — savunmacı "eski işi önce durdur" yolu
  dahil (controller'ın `start` içindeki önceki-`stop`'u).
- Bildirim kanalı IMPORTANCE_LOW (sessiz): bildirim süreç önceliğinin görünür
  yüzü, rahatsız etme aracı değil.

## 2. Wake lock politikası (bu gece eklendi)

**Neden**: dataSync ön plan servisi SÜRECİ canlı tutar (OomAdjuster cached
durumuna taşıyıp donduramaz — 2026-11-14 bulgusu), ama CPU'yu uyku HALİNDEN
çıkarmaz. Ekran kapalıyken CPU derin uykuya dalabilir; uzun bir 4K/8K export
yavaşlar ya da durur. Wake lock süreç önceliğinin eksilen yarısıdır.

**Ne**:
- `PowerManager.PARTIAL_WAKE_LOCK`, etiketler `ritim:export` /
  `ritim:proxy` (koordinatör: `adb shell dumpsys power | grep ritim`).
- Manifest izni: `android.permission.WAKE_LOCK`.
- **Zaman sınırlı** `acquire(timeoutMs)` — ASLA süresiz acquire. Timeout
  GÜVENLİK AĞI'dır, durdurma mekanizması değil: normal yol terminal yazıda
  release; timeout yalnız kaybedilmiş bir release yolunu bitirir (süreç
- ölürse çekirdek fd ile birlikte kilidi zaten düşürür).

**Karar mimarisi** (kararlar yukarıda, framework aşağıda):
| Parça | Dosya | İş |
|---|---|---|
| durum→eylem tablosu | `export/WakePolicy.kt` → `WakePolicy` | IDLE→NONE, WORKING→ACQUIRE, TERMINAL→RELEASE |
| timeout matematiği | `export/WakePolicy.kt` → `WakeTimeoutPolicy` | kare sayısı × kötü-durum ms × 2.0 pay; tavan 3 saat; taban 10 dk |
| kilit durum makinesi | `export/AndroidWakeLock.kt` → `ServiceWakeLock` | tek acquire/iş; her yolda release; idempotent begin/end |
| PowerManager kenarı | `export/AndroidWakeLock.kt` → `AndroidWakeLock` | ince adaptör; her framework reddi yutulur (kilit iş verimi, doğruluk değil) |

**Zamanlama**: acquire, sink'in İLK gerçek kare-sayısı raporunda yapılır
(append'in `framesTotal`'u aynı çağrıyla gelir — timeout matematiği işin
KENDİ boyutundan hesaplanır); start anında değil (o anda kare sayısı henüz
bilinmez, -1 tahmini 10 dk tabana düşerdi — kısa).

**Release yolları** (brifin "her yolda release" maddesi):
1. Terminal `onStopped` (DONE / CANCELLED / FAILED / proxy Ready) — sink'in
   kendi `end()`'i;
2. Servisin `onTimeout`'ı — kilidi İLK bu bırakır (ölmekte olan servis CPU
   pinlememeli);
3. Servise gelen ACTION_STOP — sink yolu çalışmamışsa (geç/ikinci teslim)
   savunmacı `end()`;
4. `acquire(timeoutMs)`'ın kendisi — kaybedilmiş yollar için güvenlik ağı.

Tümü idempotent: `ServiceWakeLock.end()` controller katmanında held→false
olduktan sonra ikinci kez platform `release()` çağırmaz (çift release
önlendi); platforma hiç ulaşmayan bu ikinci end, PowerManager'ın zaten
uyarı-uurlu "already released" yoludur (asla hata değil).

**Proxy tarafında pil/ısı politikası** (brifin 3. maddesi — YENİ politika
EKLENMEDİ, yalnız dokümante): `ProxyRunPolicy` (proxy/ProxyRunPolicy.kt)
proxy üretiminin THERMAL/pil/öncelik kapısıdır (0.85/0.70 duraklatma-yavaşlama
merdiveni, %20 pil, export > oynatma > proxy önceliği). Export tarafında
bilinçli olarak böyle bir kap yok: export'un bitmesi için kullanıcının
beklemesi gerekir; ısı şişse bile politika işi durdurmaz. Wake lock her iki
tarafta da politika NE derse desin iş çalışırken tutulur (SLOW/PAUSE proxy'de
yine lock'suzdur — iş çalışmıyordur). Kararın gerekçesi: export'u
yarıda politika ile kesmek, kullanıcıya bozuk/staged olmayan dosya yerine
kuyrukta çöp bırakmaktır; süreç ölmüşse zaten `recoverInterrupted` var.

## 3. onTimeout — dataSync süre sınırı (bu gece eklendi)

**Kural**: Android 15+, `dataSync` tipi ön plan servislerine 24 saatte ~6
saat bütçe verir. Bütçe dolunca sistem `Service.onTimeout(startId, fgsType)`
çağırır; servis kısa sürede kendini durdurmazsa uygulama HATA ile öldürülür.
Bu uygulama minSdk 34 → `onTimeout(Int, Int)` overload'ı her cihazda var
(telefon Android 17).

**Temiz durdurma sırası** (iki serviste de aynı):
1. Wake lock release (İLK — ölmekte olan servis CPU'yu pinlemesin);
2. Process-geneli sinyal set edilir: `ExportTimeoutSignal` (export) /
   `ProxyTimeoutSignal` (proxy);
3. Bildirim "durduruldu" metnine döner (yeni dize:
   `exports_notification_stopped_timeout` / `proxy_notification_stopped_timeout`,
   en+tr);
4. `stopForeground(REMOVE)` + `stopSelf()`.

**İşin kaderi** (sinyalin kuyruk tarafı):
- **Export**: kuyruğun kare-sınırı kontrolü sinyali görür →
  `ExportTimeoutStop` fırlatır (cancel ile aynı COOPERATIVE şekil; motor
  iş parçacığı asla kesilmez) → iş FAILED olarak terminal duruma geçer,
  detay: `ExportTimeoutDetail.EXPORT` = *"stopped — Android's background
  time limit for exports was reached — recovery: Retry re-queues the same
  grade snapshot"* (sahibin Retry düğmesi aynı anlık görüntüyle yeniden
  kuyruğa koyar). Drain DURUR: servisi gitmiş bir kuyruk yeni işi
  önceliksiz başlatmamalı — kalan işler QUEUED kalır, sonraki drain
  (yeni enqueue/Retry kick'i) normal akar. Sinyal drain sonunda temizlenir.
- **Proxy**: monitor döngüsü sinyali 500 ms içinde görür →
  `requestCancel(PRIORITY)` → motor kare sınırında durur, iş ÖNDE yeniden
  kuyruğa girer (3.3 kuralı: devam YOK, sıfırdan başlar) → work loop
  park eder; sinyal park halindeyken temizlenir. Proxy tarafında
  kullanıcının Retry yapması gerekmez — sonraki oturumda kendiliğinden
  sürer.

**Saf çekirdek**: `ServiceTimeoutPolicy` (WakePolicy.kt) durum→eylem
tablosu (WORKING→MARK_AND_STOP, diğerleri→STOP_IDLE) JVM'de satır satır
pinli (WakePolicyTest).

## 4. Süreç ölümü davranışı (mevcut karar, değişmedi)

**Otomatik devam YOK** — brifin açık kararı (yalnız mesaj anlaşılır olsun):

- Export: süreç ölürse RUNNING satır bir sonraki drain'de
  `recoverInterrupted()` ile FAILED işaretlenir; detay
  `ExportQueue.INTERRUPTED_DETAIL` = *"interrupted — the app closed during
  this export — recovery: Retry re-queues the same grade snapshot"*.
  Sahip Retry'a basar; iş aynı grade anlık görüntüsüyle yeniden kuyruğa
  girer. (`START_NOT_STICKY`'nin nedeni de bu: ölü iş için hayalet
  bildirim göstermek yerine dürüst FAILED satırı.)
- Proxy: ölmüş bir build zaten asla yarım oynatılmaz (never-half kuralı);
  iş sonraki oturumda yeniden kuyruğa girer.
- Wake lock süreç ölümünde ÇEKİRDEK tarafından otomatik düşürülür (fd ile
  birlikte) — bu yolda sızıntı imkânsız; `acquire(timeoutMs)` tavanı
  in-process güvenlik ağıdır.

## 5. Test disiplini (bu gece kodlanan)

- **Sert sahte**: `StrictWakeLock` (app/src/test/.../engine/StrictFakes.kt)
  gerçek PowerManager kurallarını modeller: alınmadan release → HATA DEĞİL
  (platformun uyarı yolu; olay yine kaydedilir), pozitif-olmayan timeout →
  hata (süresiz tutma bug'ı), çift acquire → hata (referans-sayı tuzağı),
  SIZINTI (release edilmemiş acquire) → `leakedAcquires()` sayılır +
  `assertNoLeaks()` çağrı-izinde raporlanır.
- **WakePolicyTest** (16 vaka): tablolar satır satır; timeout matematiği
  (pay/tavan/taban); sert kurallar; GERÇEK `ServiceWakeLock` sert sahte
  üstünde; kuyruk entegrasyonu (DONE/FAILED/CANCELLED/timeout yollarının
  hepsi release — kanıt `assertNoLeaks`; timeout FAILED+detay; drain durur
  + sinyal temizlenir).
- **ProxyTimeoutSignalTest** (3 vaka): sinyal gidiş-dönüşü; proxy detay
  metni; proxy kilidinin timeout yolu (leak'suz).

## 6. Sahibin cihaz turu (koordinatör kurulumu)

TEST-INSTRUCTIONS.md (`/Users/kc4ca/Downloads/features to implement : bugs
noticed/tests/09 wake lock : export background robustness/`): uzun klip
export → %10'da Home + ekran kilidi 3–5 dk (şarjda VE şarjsız ayrı ayrı) →
ilerleme devam etmeli; bitince dosya oynatılır. Koordinatör ölçümleri:
`logcat -s ritim-export` + `adb shell dumpsys power | grep ritim` (wake
lock listesinde `ritim:export` görülmeli — ekran kilitliyken `held=true`;
export bitince listede OLMAMALI — release kanıtı).

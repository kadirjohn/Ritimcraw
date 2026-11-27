# HDR10 (PQ) export — P0 denetimi (BOARD 02, adım 1)

Tarih: 2026-11-28 (gece otonom turu). Dal `feat-hdr10-export`, taban
`main` @ `850b5868`. Bu belge BRİFİN 1. ADIMININ çıktısıdır: HDR10'u
main'in ÜZERİNE inşa etmeden önce mevcut kodun ne yaptığı, nerede
durduğu ve hangi çelişkilerin bu görevde çözülmesi gerektiği — her
iddia dosya:satır referansıyla (E2 planının kanıt sözlüğü: kod bu
worktree'de okundu = "doğrulandı"; cihaz davranışı = "doğrulanmadı").

## 0. Özet (8 madde)

1. **HLG zinciri main'de uçtan uca duruyor ve bu görev onu
   DEĞİŞTIRMEZ.** Planer kapısı → plan etiketleri → writer formatı →
   GPU/CPU DRT display katlanması → 10-bit GPU yüzeyi — her adımın
   yeri aşağıda; HDR10 bunların YANINA bir PQ kolu ekler (§2).
2. **E4'ün saf metadata modeli (HdrStaticMetadata) YALNIZCA 28-bayt
   big-endian blob üretir; Android'in `KEY_HDR_STATIC_INFO`
   sözleşmesi 25-bayt little-endian CTA-861.3 Type 1'dir.** E4'ün
   KDoc'u "MediaFormat ... bu 28 baytı taşır" DER — bu bir
   ÇELİŞKİDİR ve bu görevin 2. adımının kendisidir (§3).
3. **`HevcProfile.HDR10` main'de zaten eksiksiz bir sözleşme** —
   profile=4096 (Main10HDR10), transfer=6 (ST2084), BT2020/limited,
   `requiresHdrStaticInfo=true`, "hdr-editing" (API 33) kapısı
   (§4). Tüketeni yok: planer yalnız HLG'yi geçirir, HDR10 hâlâ
   `DYNAMIC_RANGE_UNAVAILABLE` duvarına çarpar.
4. **OpenDRT'de PQ YOK (açık karar K7):** `OpenDrtDisplay` üç
   değerlidir (SdrSrgb22/SdrRec1886/Hlg1000), OpenDrt.h:17 "PQ is
   not ported" der. PQ çıktı dönüşümü bu görevde EKLENİR; HLG kolunun
   tonaritmetiği paylaşılır, yalnız son EOTF aşaması değişir (§5).
5. **`KEY_HDR_STATIC_INFO` bu kod tabanında HİÇBİR YERDE
   setByteBuffer edilmez** (grep: yok). Writer'ın format kopyası
   `FormatSpec.values: Map<String, Number>` yalnız sayı taşır —
   bayt kanalı eklenmelidir (§6).
6. **MediaMuxer mdcv/clli kutuları hiçbir uygulama kodu tarafından
   YAZILMAZ/OKUNMAZ**: track formatı doğrudan codec'in
   `INFO_OUTPUT_FORMAT_CHANGED` çıktısından gelir. AOSP MPEG4Writer'ın
   (§2.2 araştırma) ×10000 min-luminance hatası bu yüzden ROM
   davranışıdır; cihaz koşusu olmadan doğrulanamaz (§7).
7. **Deneme-encode (trial) altyapısı HLG için genel şekildedir; HDR10
   için de kullanılabilir** — HevcTrialEncode/Cache/Runner profilden
   bağımsız karar katmanıdır; runner'ın decode-back kontrolü transfer
   int'ini okur, PQ (=6) için de aynı şekilde çalışır (§8).
8. **HLG baz dosyası**: cihazda üretilmiş HLG çıktısı bu turda
   ÇEKİLEMEZ (telefon yasak). Bu belge main'deki HLG yolunun referans
   SATIRLARINI kaydeder; gerçek dosya sahibin sabah turunda üretilir
   (§9).

## 1. Mevcut durum envanteri (doğrulandı, aksi belirtilmedikçe)

### 1.1 E2 — HLG planer kabuğu (hepsi main'de)

| Parça | Yer | Ne yapıyor |
|---|---|---|
| `ExportDynamicRange` enum | ExportSettings.kt:34 | `SDR, HLG, HDR10, DV` — HDR10 DEĞERİ VAR, seçilemez |
| Planer duvarı | ExportPlan.kt:308-342 | HLG: `hlgGate` yoksa → SDR + `DYNAMIC_RANGE_UNAVAILABLE`; HDR10/DV: koşulsuz aynı duvar (`:338-341`) |
| `ExportColorTags` | ExportPlan.kt:23-33 | sealed: `SDR` (1/2/3) ve `Hlg` (6/2/7) — Pq DALI YOK |
| `ExportContext` | ExportPlan.kt:42-47 | `tenBitPathAvailable` + `hlgGate: HevcProbeResult?` — HDR10 gate alanı YOK |
| `HLG_TRIAL_REQUIRED` | ExportPlan.kt:96-97, :316-324 | API-34 fallback'inin dürüst bilgisi; HDR10 benzeri yok |
| `verifyHlgTrial` | Mp4Exporter.kt:1526-1566 | plan `HLG_TRIAL_REQUIRED` taşıyorsa deneme koşar; ret → `fixHlgTrialRefused` → SDR |
| `fixHlgTrialRefused` | ExportPlanRun.kt:226-238 | TEK plan fix yuvası; HLG→SDR + rapor kaydı |
| `fixToEightBit` | ExportPlanRun.kt:188-213 | 10-bit yoksa: HLG planda ikili `TEN_BIT_UNAVAILABLE` + `DYNAMIC_RANGE_UNAVAILABLE` + SDR |

### 1.2 G4 — kapı ve prob katmanı

| Parça | Yer | Ne yapıyor |
|---|---|---|
| `HevcProfile.HDR10` | HevcProfile.kt:219-235 | TAM sözleşme: mime video/hevc, bitDepth 10, profile **4096** (Main10HDR10), level 16384 (MainTier L5), colorStandard 6 (BT2020), colorRange 2 (limited), colorTransfer **6** (ST2084/PQ), `requiresHdrStaticInfo = true`, gate `hdr-editing` API 33 |
| `HevcPreflight.decide` | HevcPreflight.kt:359-456 | codec-list → profile → feature (API guard önce) → size/rate; HLG ve HDR10 aynı sırayla |
| `HevcProbeSource.fromFacts` | HevcProbeSource.kt:58-82 | EncoderFacts'tan saf prob sonucu; `hdrEditingSupported` zaten ölçülüyor (`:68`), `hlgEditingSupported` API-35 guard'lı (`:79`) |
| `DeviceEncoderFacts.FEATURES` | DeviceEncoderFacts.kt:58-61 | "hdr-editing" + "hlg-editing" string sorgusu cihaz dökümünde ZATEN VAR |
| `HevcTrialEncode.decide` | HevcTrialEncode.kt | profilden bağımsız karar + pozitif-ret cache |

### 1.3 E1d — 10-bit GPU zinciri (HDR10'un da omurgası)

| Parça | Yer |
|---|---|
| `EglSession::open(..., tenBit)` — 10/10/10/2 QUERY filtreli seçim | GlesPipeline.cpp:160-223 (`:204-216` "Query, never assume") |
| `DevelopSession::probeTenBitConfig` | GlesDevelopSession.cpp:414-418 |
| JNI `nativeDevelopSessionOpenTenBit` / `nativeDevelopTenBitProbe` | jni_bridge.cpp:4248-4276 |
| Kotlin `GpuDevelop.openSessionTenBit/tenBitProbe` | Mp4Exporter.kt:628/:655 |
| Planer/düzeltme: `tenBitPathAvailable` + `fixToEightBit` | Mp4Exporter.kt:2037-2057, ExportPlanRun.kt:188 |

### 1.4 F1 — DRT (OpenDRT) iki tarafı

- **CPU:** `applyV2ChainCpu` (jni_bridge.cpp:1781-1811) — wire'ın
  `drtDisplay` ordinalını `OpenDrtDisplay`'e çevirir (**yalnız 0/1/2**
  — 3 yok, `:1803-1805`), core'un `bakedOpenDrtLut` tablosunu uygular.
- **GPU:** `drtFoldUniforms` (GpuDevelopPipeline.cpp:2916-2975) —
  Kotlin 77-slot pakinin SONUNA JNI'nin eklediği 6 spec float'ından
  (`kDrtPackSlots + 6 = kDrtUniformSlots`, GpuDevelopPipeline.h:453-456;
  ekleme: jni_bridge.cpp:5847-5853) `OpenDrtSpec` kurar, tabloyu
  BİR KEZ kurar (`bakedOpenDrtLut`, cache'li), 3D texture'a yükler.
- **Shader:** `GlesShaderSources.DEVELOP_FRAGMENT_TAIL_DRT`
  (GlesShaderSources.kt:3406-3460) — DI-encode + trilinear örnek; çıkış
  display kod değerleri, OETF YOK (`uOetf` bu varyanta hiç girmez).
- **Kotlin resolver ikizi:** `OpenDrtPacks.resolve`
  (OpenDrtPacks.kt:285-…) — Impl kurucusunun 1:1'i; `display == 2` →
  eotf=5, hdr=1, tsDsc=0.1, tnLp=1000 (`:288-311`). Parite testi:
  NodeChainWireTest.kt:420-492.
- **HLG fold (export):** `ExportChainFold.forHlg`
  (ExportChainFold.kt) — `SLOT_OUT_DISPLAY` = 2 (Hlg1000) yapar;
  `DISPLAY_HLG_1000 = 2` sabiti.

### 1.5 Writer/muxer (HDR10'un cihaz kanunu)

- `configureSurfaceVideoCodec`/`configureSessionSurfaceCodec`
  (MediaCodecMp4Writer.kt:361-478) — format `videoMediaFormat(p)` =
  `toMediaFormat(ExportFormats.video(p, surface))`.
- `toMediaFormat` (MediaCodecMp4Writer.kt:725-743) — `Map<String,
  Number>`'dan Int/Float yazar; **ByteBuffer set edemez** (`:739`
  bilinmeyen tip = throw).
- Drain: `INFO_OUTPUT_FORMAT_CHANGED` → `muxer.addTrack(codec.outputFormat)`
  (MediaCodecMp4Writer.kt:1153-1163) — muxer'a UYGULAMA tarafından
  başka HDR etiketi yazılmaz.
- Writer'ın kendi EGL'si 8-bit RGBA8888'dir (MediaCodecMp4Writer.kt:316-325);
  10-bit akış GPU develop oturumunun yüzeyinden gelir (session-owns-EGL).

## 2. HLG kod yolu (dokunulmayacak referans zincir)

Sahip talebi: HLG cihazda doğrulanmış (`arib-std-b67`, bt2020, Main10).
Bu görevin kuralı: **HLG satırı byte-identical kalır.** Zincir:

1. Ayar `dynamicRange = HLG` (ExportSettingsPanel.kt:728-759 seçici;
   HEVC + 10-bit + profile=null pinlemesi `:750-757`).
2. `Mp4Exporter.encode` probu: `hlgGate = HevcProbeSource.fromFacts(...)`
   (Mp4Exporter.kt:2064-2069; yalnız istek HLG ise ödenir).
3. Planer: `HevcPreflight.decide(HevcProfile.HLG, gate)` → Supported
   ise `eff` HEVC/Main10/10-bit, `colorTags = Hlg`, `hlgResolved = true`
   (ExportPlan.kt:308-333); API-34 fallback'te `HLG_TRIAL_REQUIRED`
   (INFO, `:316-324`).
4. `verifyHlgTrial` → `HevcTrialEncode.decide` (cache'li; ret =
   `fixHlgTrialRefused` → SDR, raporda).
5. `ExportFormats.video` plan etiketlerini yazar:
   BT2020(6)/limited(2)/HLG(7) (ExportFormat.kt:59-70). HLG'de
   `KEY_HDR_STATIC_INFO` ASLA yazılmaz (HLG sahne-referred;
   ExportFormat.kt:62-66 KDoc).
6. Writer: `configureVideo(verified)` + surface codec; format
   `KEY_COLOR_TRANSFER=7` → SPS/VUI.
7. DRT fold: `ExportChainFold.forHlg(chainWire, forceHlg)` →
   display=2 (Hlg1000) (Mp4Exporter.kt:2088-2090); GPU oturumu
   `OpenDrtPacks.resolve(display=2)` paketiyle DRT TAIL'i koşar;
   CPU kapısı aynı wire'ı `applyV2ChainCpu` ile uygular.
8. 10-bit: `openSessionTenBit` + RGBA1010102 EGL; yoksayılan
   durumda dürüst ret (TenBitUnavailable, midStream ayrımı).

HDR10 bu zincirin HER adımına paralel bir kol olacaktır: ayrı gate
alanı (`hdr10Gate` — HevcProbeResult zaten `hdrEditingSupported`
taşıyor, yani `fromFacts` AYNI probu doldurabilir), ayrı `ExportColorTags`
dalı (`Pq`: 6/2/6), ayrı fold (`forPq` → display=3, yeni PQ display
ordinalı; EKLENİR, mevcut 0/1/2 dokunulmaz), ayrı metadata kanalı
(KEY_HDR_STATIC_INFO). **HLG satırlarında tek karakterlik davranış
değişikliği bu görevin kapsamı dışındadır.**

## 3. P0 çelişki: 28-bayt BE mi, 25-bayt CTA LE mi?

**E4'ün modeli** (`HdrStaticMetadata.kt`, commit `6d10d243`, merge
`cfbeb9dc`):
- `STATIC_INFO_BYTES = 28` (`:83`), `staticInfoBytes(md, cll)` = 24-bayt
  `mdcv` BE + 4-bayt `clli` BE (`:327-331`).
- KDoc (`:23-27`) claim: "MediaFormat.KEY_HDR_STATIC_INFO ... carries
  is those 28 bytes back to back" — **ve `ST 2086 + CTA-861.3` maddeleri
  birleştirir.**

**Gerçek çelişki:** Android'in `KEY_HDR_STATIC_INFO` ("hdr-static-info")
sözleşmesi **CTA-861.3 HDR Static Metadata Block — Type 1**'dir:
**25 bayt**, LITTLE-ENDIAN, yapısı
(descriptor ID 1 bayt) + (R,G,B,WP x,y × 50000, 8×u16 LE) + (max
parl. u16 LE, 1 nit) + (min parl. u16 LE, 0.0001 nit) + (MaxCLL, MaxFALL
u16 LE, 1 nit) — araştırma §2.1 tablosu (HDR-RESEARCH-RESULTS.md) ve
AOSP `HDRStaticInfo` yapısı (kaynak [6], güven: yüksek) ile uyumlu.
E4'ün 24+4=28 baytlık big-endian bloğu **MP4 `mdcv`/`clli` KUTULARININ**
payload düzenidir (kutu başlıkları hariç), Android'in encoder'a
verilen ByteBuffer'ı DEĞİLDİR. E4 bunları karıştırmış: modelin
`mdcvBytes()/clliBytes()` KUTU/SEI tarafı için DOĞRU ve değerlidir;
`staticInfoBytes()` "KEY_HDR_STATIC_INFO budur" iddiası YANLIŞTIR.

**Bu görevde çözüm (brifin 2. ve 6. kararları):**
- E4 modeline DOKUNMAZ (HLG/başka tüketici yok; `staticInfoBytes`
  kullanıcıları sadece E4'ün kendi testleri — grep ile doğrulandı:
  üretici `HdrStaticMetadata`, tüketici `HdrStaticMetadataTest`).
- YENİ saf model: **`HdrStaticInfoCta`** (CTA-861.3 Type 1, 25 bayt
  LE) + tek kanonik modelden üç taşıyıcı: (a) 25-bayt LE blob
  (encoder), (b) mdcv/clli BE kutu payload'ları (bağımsız doğrulayıcı),
  (c) SEI payload'ları. mdcv/clli BE üretimi E4'ten ALINIR (aynı
  değer modeli paylaşır), tekrar türetilmez.
- Altın vektörler: min 0.005 nit → **kod 50** (0.005/0.0001); max 1000
  nit → **1000**; P3-D65 mastering primaries araştırma §2.1'in kendi
  örneği: R(34000,16000), G(13250,34500), B(7500,3000), W(15635,16450)
  — BT.2020 mastering için R(35400,14600), G(8500,39850), B(6550,2300).
- E4 KDoc'undaki "28 bayt = KEY_HDR_STATIC_INFO" cümlesi bu AUDIT ile
  kayıt altına alınır; modelin kendi dosyasında düzeltme ayrı commit'te
  (KDoc-only, davranış değişikliği yok).

**Birim notu (P0'ın ta kendisi):** CTA blob'unda min 0.0001-nit
birimlidir (0.005 → 50); MP4 `mdcv` kutusunda 0.0001-nit birimlidir
(0.005 → 50); AOSP MPEG4Writer'ın yazdığı `mdcv` min'i bir ×10000
çarpma hatası YAPABİLİR (0.005 → 500000 = 50 nit; araştırma §2.2,
ROM'da doğrulanmadı). Üç katmanın da bağımsız ayrıştırıcısıyla
doğrulanması bu görevin 6. adımıdır.

## 4. Planer/etiket tarafında HDR10 için eksikler (adım 4-5-8'in planı)

1. `ExportContext.hdr10Gate: HevcProbeResult?` — `fromFacts` zaten
   `hdrEditingSupported` üretir; HLG gibi yalnız istek HDR10 ise
   problanır (Maliyet: sıfır yeni cihaz sorgusu).
2. Planer HDR10 dalı: `decide(HevcProfile.HDR10, gate)` → Supported
   ise `eff` HEVC/10-bit/**profile=4096** + `colorTags = Pq(6/2/6)`;
   ret → `DYNAMIC_RANGE_UNAVAILABLE` + SDR fix (mevcut duvarın
   kuralı aynen). API-33 gate: HDR10'un feature'ı API 33'ten beri var
   (minSdk 34) — `trialEncodeRequired` gerekmez; FAKAT statik
   metadata + PQ transfer'ini encoder'ın gerçekten ürettiği cihazda
   kanıtlanmalıdır → deneme-encode (§8) `HDR10_TRIAL_REQUIRED` değil
   **koşulsuz trial** (HDR10 statik metadata taşır; yanlış metadata
   sessiz dosya üretir — brifin 8. kararı: sessiz fallback yok).
   Cihazda ilk koşuya kadar UI satırı [~] "cihazda doğrulanmadı"
   damgasıyla sunulur (§9/TEST-INSTRUCTIONS).
3. `ExportColorTags.Pq` — `HevcProfile.HDR10`'dan beslenir (aynen
   `Hlg`'nin HLG'den beslendiği gibi; sabitler asla yeniden
   türetilmez).
4. `ExportFormats.video`: Pq dalı ayrıca `KEY_HDR_STATIC_INFO`
   baytlarını taşımak zorundadır → `FormatSpec`'e bayt kanalı
   (ör. `byteValues: Map<String, ByteArray>`; `toMediaFormat`
   `setByteBuffer`) — karar haritada kalır (JVM testi anahtar
   isimleri + bayt içeriğini doğrular; MediaFormat kendisi cihaz).
5. `ExportChainFold.forPq` → display slot = 3 (yeni ordinal;
  OpenDrtDisplay'e Pq1000 eklenir; JNI/GPU mapper'a 3 durumu eklenir).
6. `Mp4Exporter.encode`: `hdr10Gate` fold'u + `forcePq` fold'u
   (HLG'nin `:2064-2090` satırlarının AYNASI, ayrı if dalı).

## 5. OpenDRT PQ kolu (adım 4'ün planı)

- **core:** `OpenDrtDisplay::Pq1000` eklenir (ordinal 3). Impl
  kurucusunda `hdr` bayrağı HLG ile AYNI olur (ton paylaşımı: tnLp=1000,
  tnSu=0, tsDsc=0.1 — HLG satırı `:252-267`), YANİ `eotf` yeni bir
  değer (6) alır; `applyXyz`'in sonunda (`:414-421`) hdr dalı
  2020/P3-limit matris + clamp'e KADAR HLG ile özdeş kalır, SON
  aşamada HLG inverse EOTF yerine **PQ inverse EOTF** uygulanır:
  mutlak nit (1.0 float = 10000 nit; araştırma §4.2: N =
  ((c1+c2·Y^m1)/(1+c3·Y^m1))^m2, Y=L/10000; m1=2610/16384, m2=2523/32,
  c1=3424/4096, c2=2413/128, c3=2392/128). **ÇİFT TRANSFER YASAK:**
  HLG kolu olduğu gibi kalır; PQ kolunda HLG inverse EOTF KOŞMAZ ve
  ek bir OOTF uygulanmaz (araştırma §4.1: DRT zaten görüntüyü
  oluşturuyor; ikinci dönüşüm = yanlış parlaklık).
- **Kotlin ikiz:** `OpenDrtPacks.resolve` display=3 → eotf=6, hdr=1;
  aynı ton sabitleri. `Bt2100Pq` saf eğri nesnesi (Bt2100Hlg'nin
  kardeşi) §4.2 vektörleriyle test edilir: 0.005→N=0.015076,
  0.1→0.062337, 1→0.149946, 10→0.299699, 100→0.508078,
  203→0.580689, 400→0.652579, 1000→0.751827, 4000→0.902572,
  10000→1.0 (araştırmanın kendi double hesabı; tolerans 1e-6).
- **GPU:** baked LUT rotası display'i tablodan aldığı için shader
  METNİ DEĞİŞMEZ; yalnız JNI/GPU mapper'a 3→Pq1000 durumu eklenir
  (jni_bridge.cpp:1803-1805 ve GpuDevelopPipeline.cpp:2924-2926 aynı
  üçlü haritayı büyütür — iki satır).

## 6. Writer formatı (5. maddeyle bağlantılı)

`toMediaFormat`'a bayt kanalı: `spec.byteValues` varsa
`f.setByteBuffer(k, ByteBuffer.wrap(bytes))`. Yalnız Pq planı taşır.
Deneme-encode (`MediaCodecHevcTrialRunner.trialFormat`) de aynı blob'u
set etmek zorundadır (encoder'ın kabulü prova edilir). JVM tarafında
bu kanal FormatSpec haritası olarak test edilir (anahtar dizesi
"hdr-static-info" + 25 bayt içeriği altın vektörle).

## 7. mdcv/clli doğrulama katmanı (adım 6'nın planı)

- **Ham kutu ayrıştırıcı** (yeni saf Kotlin, `Mp4Boxes`): ftyp/moov
  ağacını incelemek yerine hedefli tarama — moov→trak→mdia→minf→stbl→
  stsd→hvc1/hev1 altında `hvcC`, `colr` (nclx), `mdcv`, `clli`
  payload'larını okur; mdcv: 8×u16BE chrom + 2×u32BE
  max(24.8)/min(18.14); clli: 2×u16BE. Bilinmeyen yapı → dürüst
  hata, tahmin yok. Bu ayrıştırıcı TESTTE altın kutu baytlarıyla ve
  REGRESYONLA (min=50 ≠ 500000) doğrulanır.
- Cihaz koşusu (koordinatör, telefon yasak bende): export bitince
  çıkan dosyadan `Mp4Boxes` değerlerini oku; AOSP hatası varsa
  (min=500000) **box-farkında kayıtsız düzeltme** (mdcv min u32'si
  sabit boyutlu patch; parent boyutları değişmez; atomik yayın).
  Düzeltme kodu bu turda yazılır, KOŞULU cihaz koşusudur.
- HEVC SEI tarafı ayrı incelenir (137/144); ffprobe/trace_headers
  komutları TEST-INSTRUCTIONS'ta.

## 8. Deneme-encode'un HDR10'a uyarlanması

`HevcTrialEncode.decide` profilden bağımsız; `HevcTrialRunner.Request`
zaten `HevcProfile` taşır. HDR10 denemesi:
- Format: `HevcProfile.HDR10.mediaFormatEntries()` + "hdr-static-info"
  (25-bayt LE blob) + P010 buffer girişi (COLOR_FormatYUVP010; ramp
  P010 zaten `RampP010`'da var — ramp PQ kod değerleriyle
  sürülmeli: v=nit rampası yerine PQ N rampası, §4.2 vektörleri
  kod değerleri olarak).
- Decode-back: `ColorTags.of` transfer=6 (ST2084) + standard=6
  (BT2020) kontrolü — mevcut kontrol kodu profilden okuduğu için
  AYNI satır HDR10'u da doğrular (`MediaCodecHevcTrialRunner.kt:275-289`).
- Cihaz koşusu: SM8750 yoklaması (brif 5. adım) — PROB KODU
  yazılır (androidTest), KOŞULMAZ; koşu koordinatörün sabah turu.

## 9. HLG baz dosyası + doğrulanmayanlar

- Bu gece cihaz koşusu YASAK olduğundan HLG baz DOSYASI çekilemedi.
  Baz olarak bu belgenin §2 zinciri + main'in mevcut HLG testleri
  (HlgExportE2eTest, ExportPlannerHlgTest, HlgChainGpuDoorTest,
  Bt2100HlgTest, ExportChainFoldTest) kayda geçer; sahibin sabah
  turunda kısa bir HLG export'u çekilip ffprobe satırları
  (`color_transfer=arib-std-b67`, `color_primaries=bt2020`,
  `color_space=bt2020nc`, `pix_fmt=yuv420p10le`, `profile=Main 10`)
  TEST-INSTRUCTIONS'taki tabloya yazılır — HDR10 öncesi/sonrası
  Aynı dosyayla karşılaştırma için.
- **DOĞRULANMADI (cihaz):** c2.qti.hevc.encoder'ın Main10HDR10
  (4096) profili ilan etmesi; PQ transfer'ini SPS/VUI'ye yazması;
  KEY_HDR_STATIC_INFO 25-bayt blob'unu kabulü; SEI 137/144 üretimi;
  MediaMuxer mdcv/clli kutuları (ve ×10000 min hatası); 4K30 PQ
  throughput. Hepsi koordinatör cihaz turunun kalemleridir.

## 10. Bu görevin adım sırası (brif §Sıra ile birebir)

1. Bu belge (P0 denetim). ✔
2. `HdrStaticInfoCta` 25-bayt LE serializer + altın vektörler +
   mdcv/clli BE üretiminin tek modelden bağlanması + geçersiz/taşan
   durumlar (ayrı commit, testlerle).
3. 2 sn sentetik PQ androidTest (proL kodu; koşu cihazda) + Mac
   kendi PQ referans dosyamla ffprobe side_data ŞEKLİNİ oracle
   olarak sabitleme (teşhis).
4. OpenDRT Pq1000 (core + Kotlin ikiz + JNI/GPU mapper + rampa
   testleri + HLG/SDR regresyon).
5. SM8750 yoklama prob kodu (androidTest; koşma koordinatör).
6. `Mp4Boxes` ham ayrıştırıcı + mdcv min ×10000 regresyon + (koşulu
   cihazda) box-farkında finalize düzeltmesi.
7. GPU maxRGB reduction + MaxCLL/MaxFALL (tek geçiş, pre-encode).
8. UI: Dynamic range 3 seçenek + uyarılar (en+tr); HLG default
   DEĞİŞMEZ.
9. Oynatma matrisi tablosu (boş; sahibin turunda dolar).

Kapı: `gradle --offline :app:assembleDebug :app:testDebugUnitTest
--rerun` EXIT=0 (sayılar XML'den) + `tools/build-desktop.sh` EXIT=0
(tek beklenen: test_highlight_recovery "Failed as expected").

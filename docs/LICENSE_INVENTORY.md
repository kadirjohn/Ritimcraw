# Ritimcraw — Lisans Envanteri (Faz 0 / WP 0.4)

**Amaç:** APK'ya giren ve repoda bulunan üçüncü taraf bileşenlerin, port edilen kodun ve veri/varlıkların **envanteri + işaretlemesi**. Lisans kararı sahip tarafından **sona bırakıldı** (plan D13, §8 Q4); bu belge yalnızca o güne hazırlıktır.
**Hukuki sonuç içermez.** "GPL-3.0-or-later" gibi ifadeler, ilgili dosyanın başlığında/kaynağında **beyan edilen** lisans tanımlayıcısıdır; birleşik eserin yükümlülüklerine dair bir değerlendirme değildir.
**Taban:** dal `timeline-new-refresh`, commit `32536c8f`. **APK kanıtı:** 2 Aralık 2026'da `:app:assembleDebug` ile üretilen debug APK (`app-debug.apk`, 41.8 MB) içeriği + `librawedit_jni.so` üzerinde `strings` taraması; sembol tablosu soyulmuş olduğu için "APK'da var" kanıtı bu taramaya dayanır (§5).
**Adlandırma:** bu belgede yalnızca Ritimcraw vardır. Lisans envanteri gereği **üçüncü taraf bileşen ve satıcı adları** (OpenDRT, Media3, Material Symbols, vb.) yazılıdır. Sahibin başka bir uygulamasından port/uyarlama yapılan yerler, o uygulamanın adı yazılmadan **"kardeş proje"** olarak anılır; ad, ilgili dosya başlıklarında ve NOTICE'ta mevcuttur (dosya:satır verilmiştir).

---

## 0. Özet — işaretlenmesi gerekenler (önce bunlar)

| # | Bileşen | İşaret | APK'da mı | Nerede ayrıntı |
| --- | --- | --- | --- | --- |
| F1 | **OpenDRT v1.1.0 C++ portu** (`core/src/OpenDrt*.cpp`, `core/include/rawedit/OpenDrt*.h`; Kotlin/GLSL tarafında aynı sabitler) | **GPL-3.0-or-later** (kaynak: OpenDRT.dctl, Jed Smith; port zinciri kardeş projeden) — **paylaşım-aynı / copyleft** | **Evet** (`librawedit_jni.so` içinde OpenDRT sembolleri) | §2.1 |
| F2 | **Düğüm (node) matematiği portu** (`core/src/ColorModel.cpp`, `core/include/rawedit/ColorModel.h`) | kardeş projeden "port" (kardeş proje NOTICE'ta **GPL-3.0-only** olarak nitelenir); **NOTICE'ta kaydı YOK** | **Evet** (`applyNodes` .so'da) | §2.2 |
| F3 | Kardeş projeden "uyarlandı/kavram" notu taşıyan Kotlin dosyaları | beyana göre **kavram düzeyi** (kod kopyası değil); biri "adapted from" diyor | Evet (uygulama kodu) | §2.3 |
| F4 | Planlanan **film veri paketi** (Faz 6) | upstream: kod **GPL-3.0**, profil/LUT verisi **CC BY-SA 4.0** — **paylaşım-aynı** | **Hayır** (plan D13: hiçbir derlemeye gömülmez) | §6 |
| F5 | Belirsiz/doğrulanmamış: AgX look kaynakları, ACES CTL pin'i, Mi-Log/Samsung/Apple geliştirici paketlerinin yeniden dağıtım metni, gyroflow/telemetry-parser "referans" notu | lisans metni repoda **yok / doğrulanmadı** | Sabitler Evet; dosyalar Hayır | §2.4–2.8 |

Kalan bileşenlerin tamamı izin verici (Apache-2.0, MIT, BSD-3-Clause, SIL OFL 1.1; LLVM istisnalı Apache-2.0).

---

## 1. Proje lisansı ve belgelerin birbiriyle tutarlılığı

- Proje lisansı: **Apache-2.0** (`LICENSE`, 202 satır; `NOTICE`: "This project is licensed under the Apache License 2.0").
- `NOTICE` başlığı projeyi **"ritiMCRAW"** olarak adlandırır ("Copyright 2026 ritiMCRAW contributors"); uygulamanın adı **Ritimcraw** (`applicationId = com.kadirjohn.ritimcraw`, `app/build.gradle.kts`). Ad tutarsızlığı — karar sahibin.
- Üç ayrı kayıt vardır ve **birbirine uymaz**:

| Kayıt | Dosya | Girdi sayısı | Not |
| --- | --- | --- | --- |
| NOTICE | `NOTICE` | 13 numaralı madde + DisplayRate notu | en kapsamlı; Media3 var |
| Lisanslar ekranı | `app/src/main/java/com/ritim/ritimcraw/ui/settings/LicensesScreen.kt:30-43` | 12 satır | "NOTICE'ı yansıtır" der ama farklı |
| Manifest | `third_party/MANIFEST.md` | 7 vendored + eksikler | sürüm/commit/sha256 kaynağı |

NOTICE ↔ Lisanslar ekranı farkları: **Media3** NOTICE'ta var, ekranda **yok**; ekran ses DSP portu satırını (NOTICE madde 6'nın karşılığı) gösterir; bu satırın metni kullanıcıya görünen yerde sahibin başka bir projesinin adını taşıyor — adlandırma kuralıyla çelişir (`LicensesScreen.kt`, ses DSP satırı); **tinydng** ve **AudioFile** iki kayıtta da var ama APK'ya **derlenmiyor** (§3.1).
NOTICE'ta **hiç olmayan** ama repoda/APK'da etkisi olanlar: Samsung/Apple log materyalleri (`third_party/samsung-log/`), colour-science sabitleri (BSD-3-Clause), AgX look kaynakları, ColorModel portu (F2), LLVM libc++, AndroidX/Compose/Kotlin/Guava/kotlinx-coroutines çalışma zamanı kütüphaneleri, Plus Jakarta Sans'a ad ile atıf.

---

## 2. İşaretli bileşenler (copyleft / paylaşım-aynı / belirsiz)

### 2.1 F1 — OpenDRT C++ portu — **GPL-3.0-or-later**

- **Beyan (dosya başlığı).** `core/src/OpenDrt.cpp:1-11`: "line-by-line port of [kardeş projenin] Kotlin port'u (`engine/OpenDrt.kt`), itself a port of Jed Smith's **OpenDRT.dctl v1.1.0** (`https://github.com/jedypod/open-display-transform`, **GPL-3.0-or-later**)"; preset tabloları ve matrisler "script ile metin dönüşümüyle" Kotlin kaynağından çevrilmiş; **orijinal DCTL ile karşılaştırılmadı** (DCTL repoda yok). `core/include/rawedit/OpenDrt.h:1-12` aynı zinciri ve "OpenDRT is GPL-3.0-or-later; see NOTICE (owner decision K6: licensing is out of scope, the provenance is recorded)" notunu taşır.
- **NOTICE:** madde 5 ("OpenDRT v1.1.0 (GPLv3 or later), Jed Smith"): `core/src/OpenDrt.cpp`, `core/include/rawedit/OpenDrt.h` ve doğrulanmamış test vektörlerini anar; "OpenDRT is GPLv3 while this project is Apache-2.0; … licensing question out of scope for now (decision K6, docs/COLOR_MODEL_V2_PLAN.md §4.5 ve §12); … not legal advice".
- **Dosyalar (OpenDRT'ye doğrudan bağlı):** `core/src/OpenDrt.cpp` (554 satır), `core/src/OpenDrtAsync.cpp` (121), `core/include/rawedit/OpenDrt.h`, `core/include/rawedit/OpenDrtAsync.h`; çağıranlar `core/src/CubeExport.cpp`, `core/include/rawedit/ColorModel.h`, `app/src/main/cpp/gles/GpuDevelopPipeline.{h,cpp}` (GPU kuyruğunun "DRT varyantı", 77 float'lık uniform bloğu), `app/src/main/cpp/jni_bridge.cpp` (18 OpenDRT başvurusu). Kotlin tarafı **`engine/OpenDrtPacks.kt`**: "core'un `OpenDrt::Impl` yapıcısını Kotlin'e 1:1 taşır" (preset tabloları, tonescale sabitleri) — yani aynı sabitlerin ikinci bir kopyası Kotlin'de de var. Şema tarafı yalnızca parametre ordinalleri (`OpenDrtParamsV2`, `data/grade2/ClipGradeV2.kt`), tablo değil.
- **Git geçmişi:** ilk giriş `b7502380` (2026-11-23, "feat: add opendrt v1.1.0 cpu reference"); sonrası `4213ae7b` (2026-11-25, 3B LUT'a bake), `2428349b` (2026-11-25, GL iş parçacığı dışında bake), `4696e702` (2026-11-28, PQ1000 çıkış kolu).
- **Test verisi:** `core/tests/data/opendrt_*_sdr.txt` (772 satır) ve `opendrt_*_hlg.txt` (387; dosya adlarında kardeş projenin adı geçer) — kardeş projenin test kaynaklarından **verbatim alt kümeler** (NOTICE 5). Yalnızca masaüstü testlerinde; APK'ya girmez.
- **APK'da mı:** **Evet.** Debug APK'daki `librawedit_jni.so` içinde `applyOpenDrtBaked`, `bakedOpenDrtLut`, `OpenDrtAsyncBaker` mangled sembolleri ve 46 `OpenDrt` içeren dize bulundu (§5).
- **Karar durumu:** sahip lisans konusunu sona bıraktı (plan D13, memory K6). Araştırma §I "mevcut uygulama GPL portunu APK ile dağıtıyorsa lisans envanteri film işinden önce ele alınmalı" notunu düşer; bu belge o envanterdir.

### 2.2 F2 — Düğüm (node) matematiği portu — kardeş proje

- **Beyan.** `core/src/ColorModel.cpp:1-3`: "The node arithmetic is a port of [kardeş projenin] GradeNode (`engine/Grade.kt`: computeParams / apply / logCurve / primaries / Curve.table), N1 subset". `core/include/rawedit/ColorModel.h:16-27` aynı + sapmalar listesi (pivot varsayılanı, log-tekerlek bölge sınırları, LUT'un yönetilen bağı, hue/sat için luma ağırlıkları).
- **Lisans niteliği:** NOTICE (DisplayRate paragrafı) kardeş projeyi **GPL-3.0-only** olarak niteler (NOTICE'ın DisplayRate paragrafındaki açık ifade; ad burada yazılmadı). Sahibin notu: kardeş projeden **mantık düzeyinde** ödünç alınabilir, birebir kod kopyası GPL yükümlülüğü doğurur.
- **NOTICE kaydı yok** (madde 5 yalnız OpenDRT'yi anar, ColorModel'i anmaz).
- **Git:** `30c1a9af` (2026-11-23, "feat: add di/dwg glue and cpu node reference").
- **APK'da mı:** **Evet** (`applyNodes` .so'da 1 eşleşme; `ColorModel.cpp` `rawedit` statik kitaplığında, `core/CMakeLists.txt:46-`).
- **Kotlin karşılıkları:** `engine/NodeParcel.kt`, `engine/NodeChainWire.kt`, `ui/editor/NodeStrip.kt` ("adapted from [kardeş proje]'s NodeRow/NodeChip", `NodeStrip.kt:44`) — F3'e de girer.
- **Doğrulanmadı:** ColorModel portunun satır-satır mı yoksa kavram mı olduğu başlıkta "port" diye yazıyor; bunun ötesinde karşılaştırma yapılmadı.

### 2.3 F3 — Kardeş projeden "uyarlandı / kavram" notu taşıyan uygulama kodu

Kod yorumları kardeş projeye şu dosyalarda atıf yapar (ad bu belgede yazılmadı): `engine/{DisplayRate,EditorPreviewSession,ScrubFrameCache,ScrubFramesAndroid,ScrubFramesPolicy}.kt`, `export/{BitrateTable,CodecMeasurePlan,ExportSettings}.kt`, `export/hevc/DolbyVision84.kt`, `proxy/{ProxyGpuSpec,ProxyRunPolicy,ProxySignature,ProxySwitch,ProxyTransformerEncoder}.kt`, `ui/editor/{ClipEditorScreen,LutThumbGrid,LutThumbPlanner,NodeLutPage,NodeOutputOps,NodeOutputPage,NodeStrip}.kt`, `ui/timeline/{ClipFilmstrip,TimelineHaptics,TimelineScreen,TimelineSurface}.kt` (+ aynı konulu testler).

Sınıflama (yorum metninden; kod karşılaştırması **yapılmadı**):
- **Sayı/politika/kavram ödüncü** (bitrate tablosu, proxy bitrate/GOP sayıları, haptic kuralı `it > lo && it <= hi`, filmstrip kavramı, LUT küçük resim kararı): çoğunluk. Örn. `ui/timeline/TimelineHaptics.kt:11` "taken as a CONCEPT and ported onto Ritimcraw's own gesture layer"; `ClipFilmstrip.kt:19` "concept … borrows".
- **"adapted from"** diyen: `ui/editor/NodeStrip.kt:44` (NodeRow/NodeChip).
- **Açıkça kopyalanmadığı beyan edilen:** `DisplayRate.kt` (NOTICE sonu: "no code was copied", GPL-3.0-only/Apache farkı gerekçe).
- **Media3:** `proxy/ProxyTransformerEncoder.kt` yalnızca yayımlanmış Maven artefaktlarını kullanır; kardeş projenin vendored Media3 kopyasını **kullanmaz** (NOTICE 13).
Yani F3 bir **kod envanteri** değil, **inceleme listesidir**: hangi dosyada kopya kanıtı yok, hangisi "uyarlandı" diyor.

### 2.4 Ses DSP portları — MIT OR Apache-2.0 (izin verici; atıf kaydı)

NOTICE madde 6: bir iş alanında bulunan `audio-dsp` crate'inden **satır-satır C++ portu**; crate "written from the public standards" diye **clean-room** olduğunu belirtir (başlıklarda aynı). Port dosyaları: `core/src/Loudness.cpp`, `Resample.cpp`, `Dynamics.cpp`, `Ducking.cpp`, `AudioNormalize.cpp`, `AudioReshape.cpp` (+ `core/include/rawedit/{Loudness,Resample,Dynamics,Ducking,AudioFx}.h`). Hiçbir dosya verbatim **vendored değil**; `third_party/MANIFEST.md`'de kaydı yok (OpenDRT emsali).
- **Git:** `e4c18fc5` (2026-11-24, loudness), `7e86b82a` (2026-11-24, resampler), `e1beeb39` (2026-11-27, dynamics), `c0538ef6` (2026-11-27, ducking).
- **APK'da mı:** `Loudness` (26 dize), `StreamResampler` (5), `AudioNormalize`, `AudioReshape` evet; **`Ducking`/`Dynamics` dizeleri bulunmadı** (bağlanmamış kitaplık nesneleri bağlayıcı tarafından atılmış görünüyor — bkz. §5; kesin kanıt değil).
- **Doğrulanmadı:** crate'in lisans beyanı (Cargo.toml) **yerel bir yoldan** okunmuş (NOTICE 6); repoda kopyası yok.
- **Adlandırma notu:** NOTICE ve Lisanslar ekranı bu portu kardeş projenin/iş alanının adıyla anar; envanter yalnız "ses DSP portu" der.

### 2.5 Log/renk uzayı geliştirici paketleri ve sabitleri

| Materyal | Repoda | NOTICE | APK'da | Not |
| --- | --- | --- | --- | --- |
| Xiaomi Mi-Log geliştirici paketi (whitepaper PDF, `Mi-Log_to_ACES_AP0.dctl`, `Mi-LogTo709_3DLUT.cube`, ACES iş akışı PDF) | `third_party/xiaomi-milog/` (sha256 MANIFEST'te) | madde 4 | **dosyalar hayır**; **sabitler evet** (`core/src/Transfer.cpp:1-14`, "`mlog_to_lin()` of the DCTL"; `Transfer.h` provenance) | yeniden dağıtım "paketin kendi şartlarına göre"; **şart metni repoda yok — doğrulanmadı** |
| Samsung Log whitepaper + `SamsungLog_to_Rec709_3DLUT_v1.0.cube`; Apple Log 2 whitepaper | `third_party/samsung-log/` | **YOK** | dosyalar hayır; sabitler evet (`Transfer.cpp:33-`, "paper's printed precision") | MANIFEST satırları ("redistribution per pack/whitepaper terms") yanlış tabloda (Android NDK tablosunun altında) |
| Apple Log sabitleri (`apple_log_profile.py`, `CONSTANTS_APPLE_LOG_PROFILE`) | `core/src/Color.cpp:145-` yorum | **YOK** | sabitler evet | kaynak colour-science (BSD-3-Clause, aşağıda) |
| Blackmagic Wide Gamut Intermediate sabitleri/matrisi | `core/src/Color.cpp:5-6` yorum | **YOK** | sabitler evet | "dokümantasyondan"; metin/lisans repoda yok |

### 2.6 colour-science ve ACES CTL pin'leri

`core/src/Color.cpp:3-6`, `core/include/rawedit/Color.h:34-` : "colour-science pin `7ca0c87`, **BSD-3-Clause**, Copyright 2013 Colour Developers; ACES CTLs pin `79688e5` (D65 renk koordinatı)". Kod kopyası değil, **sabit/formül provenance'ı** (`spow` dahil). BSD-3-Clause atıf metni NOTICE'ta **yok**. ACES CTL deposunun lisans metni kodda anılmaz — **doğrulanmadı**.

### 2.7 AgX tonemap look'ları

`core/include/rawedit/Develop.h:137-165`, `core/src/Develop.cpp:455-`: AgX 2022 (Troy Sobotka), "Benjamin Wrensch'in **MIT lisanslı** minimal uygulaması" (iolite) üzerinden; look'lar "Sobotka config.ocio Punchy/Golden" ve "Blender AgX yapılandırması (EaryChow/AgX) Greyscale". Yalnızca Wrensch parçası için lisans (MIT) kodda belirtilir; **Sobotka AgX ve EaryChow AgX yapılandırmasının lisansı kodda yazmıyor — doğrulanmadı**. NOTICE'ta AgX kaydı **yok**.

### 2.8 Yön/IMU referansları (kod kopyası yok beyanı)

`core/src/Orientation.cpp:1-6`: "telemetry-parser `motioncam.rs` / `tags_impl.rs` / gyroflow `imu_transforms.rs` — **GPL/Apache REFERENCES, semantics only, no code copied**"; `core/include/rawedit/Orientation.h:27-`; `core/src/OrientationEstimate.cpp:185` ("gyroflow precedent … GPL — semantics only"). Beyana göre kopya yok; **kod karşılaştırması yapılmadı**. NOTICE'ta kaydı yok.

---

## 3. APK'ya giren bileşenler (tam liste)

### 3.1 Yerel (C++) — `librawedit_jni.so` (arm64-v8a)

`app/src/main/cpp/CMakeLists.txt` → `core/` (`rawedit` statik) + `third_party/` bileşenleri tek `.so`'ya bağlanır (`:20`).

| Bileşen | Lisans | Kaynak/sürüm | APK kanıtı | NOTICE |
| --- | --- | --- | --- | --- |
| **motioncam-decoder** | Apache-2.0 | `third_party/motioncam-decoder`, commit `b931ec0e2466…` (2026-10-15) — `Decoder.cpp`, `RawData.cpp`, `RawData_Legacy.cpp` (`core/CMakeLists.txt:14-20`) | `Decoder` dizeleri 28 | 1 |
| **nlohmann/json** (motioncam içinde, başlık) | MIT (Niels Lohmann) | `third_party/motioncam-decoder/thirdparty/nlohmann/` (`Decoder.hpp:22` #include; `core/src/Source.cpp`, `Gyro.cpp` kullanır) | `nlohmann` dizeleri 194 | 7 |
| **simde** (motioncam içinde, başlık) | MIT (SIMDe katkıcıları) | `…/thirdparty/simde/` (`RawData.cpp:6-7` #include) | başlık-yalnız; dize yok | 10 |
| **vqf** | MIT (Daniel Laidig) | `third_party/vqf`, commit `86ba56bd…` (verbatim `vqf.cpp/.hpp`) | `VQF/Vqf` dizeleri 61 | 3 |
| **rawedit çekirdeği** (kendi kod) | proje lisansı (Apache-2.0) — **ama** F1/F2 portları ve §2.4 portları bu kitaplığın içinde | `core/src/*.cpp` | — | — |
| **OpenDRT portu** | **GPL-3.0-or-later (F1)** | §2.1 | evet | 5 |
| **Düğüm portu** | **kardeş proje (F2)** | §2.2 | evet | **yok** |
| **Ses DSP portları** | MIT OR Apache-2.0 | §2.4 | kısmen | 6 |
| **LLVM libc++ / libc++abi** (NDK, statik) | Apache-2.0 WITH LLVM-exception | NDK `30.0.16248370`, CMake `4.1.2`; `ANDROID_STL` ayarı `build.gradle.kts`'te yok → varsayılan statik | `__ndk1` 2108 dize + `libc++abi` | **yok** |
| **Sonic** (float uyarlaması, WP 4.3) | Apache-2.0 | `third_party/sonic/Sonic.java` (commit `b93885dcb70a`, aynen) → `app/.../audio/sonic/SonicFloat.java` (float örnekler, yalnız zaman esnetme; lisans başlığı korunur) | Evet (Java/Kotlin) | NOTICE A17 |
| **FFmpeg 8.0.4 minimal** (WP 8.1: `libavformat.a`, `libavcodec.a`, `libavutil.a`; yalnız `prores_ks`, `pcm_s16le`, `pcm_s24le`, `mov`) | **LGPL-2.1-or-later** (statik bağlama; §7.2) | `third_party/ffmpeg-min` (tag `n8.0.4`, commit `254f19d92233`; `BUILD_INFO.txt`, `tools/build-ffmpeg-android.sh`) | WP 8.1'de hiçbir kod çağırmaz → bağlayıcı `.so`'ya üye almaz; WP 8.2'den itibaren evet | A18 |
| **LiteRT 2.4.1 çalışma zamanı** (WP 11.1: `libLiteRt.so`, `libLiteRtClGlAccelerator.so`; ayrı `.so`, ön derlenmiş, değiştirilmemiş) | Apache-2.0 (içinde TensorFlow Lite, Abseil, FlatBuffers, ruy: Apache-2.0; XNNPACK, cpuinfo: BSD) | `third_party/litert` (sürüm `v2.4.1`; URL + sha256 `BUILD_INFO.txt`'de; yalnız C API başlıkları) | APK'da ayrı `.so` (`lib/arm64-v8a/`); `librawedit_jni.so` onu yalnız ML kullanılınca `dlopen` ile açar | A19 |
| **OpenAPV 1.1.3.0** (WP 8.3: `liboapv.a`; yazılım APV kodlayıcısı, API 36+) | BSD-3-Clause | `third_party/openapv` (tag `v1.1.3.0`, commit `b4ff69856b4c`; `BUILD_INFO.txt`, `tools/build-openapv-android.sh`) | `librawedit_jni.so` içine statik bağlı (`apv/ApvSoftEncoder.cpp` çağırır) | A20 |
| `libandroidx.graphics.path.so` | Apache-2.0 | `androidx.graphics:graphics-path 1.0.1` (Compose bağımlılığı) | APK'da ayrı `.so` | yok |

**Vendored ama APK'ya derlenmeyen:** tinydng (`tiny_dng_writer.h`, MIT) ve AudioFile (`AudioFile.h`, MIT, Adam Stark) — `thirdparty/` dizininde, ama hiçbir derlenen `.cpp` onları `#include` etmiyor (grep; `core/src/DngWriter.cpp:70` tinydng'den yalnızca etiket yazımı notu). NOTICE (8, 9) ve Lisanslar ekranı onları listeliyor — **fazla kayıt**. İkisinin lisansı başlıklarında (MIT) taşınıyor; ayrı LICENSE dosyaları yok (nlohmann, simde, AudioFile, tinydng için de).

### 3.2 Gradle çalışma zamanı kütüphaneleri (`releaseRuntimeClasspath`, çözülmüş sürümler)

`./gradlew :app:dependencies --configuration releaseRuntimeClasspath` (94 artefakt). Tümü **Apache-2.0** (POM `<license>`: "The Apache Software License, Version 2.0" / "Apache-2.0"; Guava'nın POM'unda `<license>` öğesi yok, yukarı akış lisansı Apache-2.0).

| Grup | Çözülmüş sürüm (özet) | Doğrudan mı |
| --- | --- | --- |
| `androidx.compose.*` (ui, foundation, animation, runtime, material3, material-icons-core, material-ripple) | 1.7.0 (material3 1.3.0) — BOM `2024.09.00` | Doğrudan: ui, ui-graphics, ui-tooling-preview, material3, material-icons-core |
| `androidx.core:core(-ktx)` | 1.13.1 | doğrudan (ktx) |
| `androidx.activity:activity(-compose/-ktx)` | 1.8.2 | doğrudan |
| `androidx.lifecycle:*` | 2.8.3 | doğrudan (runtime-ktx) |
| `androidx.media3:media3-{transformer,effect,common}` + geçişli `container, database, datasource, decoder, exoplayer, extractor, muxer` | **1.5.1** | doğrudan: transformer, effect, common (NOTICE 13) |
| `androidx.{annotation, arch.core, autofill, collection, concurrent, customview, emoji2, exifinterface 1.3.6, graphics-path, interpolator, profileinstaller, savedstate, startup, tracing, versionedparcelable}` | çeşitli | geçişli |
| `com.google.guava:guava 33.3.1-android` (+ `failureaccess`, `listenablefuture`) | Apache-2.0 | geçişli (Media3) |
| `org.jetbrains.kotlin:kotlin-stdlib 2.0.21` (+ common/jdk7/jdk8) | Apache-2.0 | geçişli |
| `org.jetbrains.kotlinx:kotlinx-coroutines-{core,android} 1.7.3` | Apache-2.0 | geçişli |
| `org.jetbrains:annotations 23.0.0` | Apache-2.0 | geçişli |

Media3 efekt kitaplığı **APK varlıkları** da getirir: `assets/shaders/*.glsl` (19 GLSL dosyası; Media3 `effect` artefaktının paketi, Apache-2.0).
Debug-yalnız (debug APK'ya girer, release'e girmez): `androidx.compose.ui:ui-tooling`, `ui-test-manifest`.

### 3.3 Betikler, sabit veri, görsel varlıklar

| Varlık | Lisans | Yer | APK'da | Not |
| --- | --- | --- | --- | --- |
| **Material Symbols** vector drawable'ları (32/48 `ic_*.xml` yorumda "Material Symbols" der; bazıları "OFFICIAL … verbatim from Google Fonts") | Apache-2.0 (Google) | `app/src/main/res/drawable/ic_*.xml` | Evet | NOTICE 12; MANIFEST "Still missing: Material Symbols SVGs" satırı artık yanlış (vendored) |
| `androidx.compose.material:material-icons-core` | Apache-2.0 | Gradle | Evet | — |
| **Inter** (SIL OFL 1.1) | OFL 1.1 | WP 5.2: Inter Variable 4.1 `res/font/inter_variable.ttf` olarak paketlenir (başlık fontu, NOTICE A16). Önceki durum: font **dosyası yok**; yalnızca "A" harfi anahat'ı bir vektör yoluna çevrilmiş (`ui/components/RitimIcons.kt:244`, "autoThemeA") | türev anahat evet, font hayır | NOTICE 11 "Inter typeface" der; paketlenmiş bir yazı tipi dosyası yok (`SubtitleBurnIn.kt:31-36` "no Inter bundled" ve sistem sans'a düşer) |
| **Plus Jakarta Sans** (SemiBold Italic; OFL) | OFL 1.1 | `RitimcrawSplashOverlay.kt:380-396` `plus_jakarta_sans_semibold_italic` kaynağını **adıyla** arar; `res/font/` dizini **yok** → sistem sans'a düşer | **Hayır** (font dosyası yok) | NOTICE'ta yok; dosya eklenirse envantere girmeli |
| Launcher/splash ikonları | Ritimcraw kendi çalışması | `res/drawable/ic_launcher_*.xml`, `res/mipmap-*`, `docs/branding/icon` | Evet | — |
| Çeviriler (`values-tr`) | kendi | — | Evet | — |

---

## 4. APK'ya girmeyen ama repoda bulunanlar

| Bileşen | Lisans | Yer | Neden APK dışı |
| --- | --- | --- | --- |
| doctest 2.4.12 | MIT (Viktor Kirilov) | `third_party/doctest-2.4.12/doctest.h` | yalnız masaüstü C++ testleri (`core/CMakeLists.txt:134`) |
| JUnit 4.13.2 | EPL-1.0 | `libs.junit` (`testImplementation`) | birim test |
| androidx.test.ext:junit 1.1.5, espresso-core 3.7.0, compose ui-test-junit4 | Apache-2.0 | `androidTestImplementation` | cihaz testi |
| Mi-Log paketi dosyaları (PDF, DCTL, cube), Samsung/Apple belgeleri + Samsung cube | paket şartları (metin yok) | `third_party/xiaomi-milog/`, `third_party/samsung-log/` | referans; `app/src/main`'de `.cube/.dctl/.pdf` yok; **sabitler** kodda |
| OpenDRT referans vektörleri | GPL-3.0-or-later (OpenDRT türevi çıktı) / kardeş projenin test kaynağı | `core/tests/data/opendrt_*_{sdr,hlg}.txt` | test |
| `app/src/test/resources/data/hdr10/reference_hdr10_p3d65_1000nit_2s.mp4` | **kaynağı repoda kayıtlı değil** (commit `b27adbbd`: "committed x265 reference") | test kaynağı | birim test; üretim yöntemi/lisansı doğrulanmadı |
| Anonimleştirilmiş proje fixture'ları (WP 0.2) | Ritimcraw kendi (sentetik) | `app/src/test/resources/fixtures/project/` | test |
| AGP 8.13.2, Kotlin 2.0.21 derleyici, Gradle, NDK 30, CMake 4.1.2 | Apache-2.0 / araç zinciri lisansları | derleme zamanı | çıktıya yalnız libc++ (üstte) girer |

---

## 5. APK kanıtı (nasıl bakıldı)

- `./gradlew --offline :app:assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk` (41,838,941 bayt, 256 girdi).
- Yerel kitaplıklar: `lib/arm64-v8a/librawedit_jni.so` (2,061,808 bayt, stripped), `lib/arm64-v8a/libandroidx.graphics.path.so` (10,096). Yazı tipi, `.cube`, `.dctl`, `.pdf` **yok**; `assets/` yalnız Media3 GLSL.
- `strings -a librawedit_jni.so` taraması (dize sayıları): `OpenDrt` 46, `applyOpenDrt` 2, `applyNodes` 1, `Loudness` 26, `StreamResampler` 5, `AudioNormalize` 2, `AudioReshape` 1, `VQF/Vqf` 61, `nlohmann` 194, `Decoder` 28, `__ndk1` 2108 (+ `libc++abi`); `Ducking` 0, `Dynamics` 0; `simde` 0 (yalnız başlık/intrinsics).
- Sınırlar: sembol tablosu soyulmuş olduğundan "bu dosya derlendi mi" ile "bu kod yolu çalışıyor mu" ayrımı yapılamaz; `Compressor|Limiter` eşleşmeleri (37) ses `Dynamics` portundan mı başka bir yerden mi geldiği **doğrulanmadı**. **Release** APK (R8) ayrıca üretilmedi; envanter debug APK'ya dayanır.

---

## 6. Film (Faz 6) için seçenek notu (araştırma §I'den, **hukuki değerlendirme değil**)

Plan D12/D13: film **kodu/arayüzü** yazılır; **veri paketi hiçbir derlemeye gömülmez**; lisans yolu tüm fazlardan sonra sorulur (Q4).

| Seçenek | Not (araştırma §I özeti) |
| --- | --- |
| Açık kaynak spektral film simülasyonunun kod portunu APK içinde (JNI/kitaplık) birleştirmek | upstream kod **GPLv3**; birleşik eser ve dağıtılan binary için **GPLv3 koşulları** değerlendirilmeli — mevcut OpenDRT durumuyla (F1) aynı kategori |
| Ayrı CLI/modül | fiziksel ayrım tek başına yeterli sayılmaz (iletişim sınırı ve veri semantiği); **masaüstünde geliştirme zamanı bake aracı** APK'ya GPL kodu almamanın pratik yolu |
| Apache-2.0 çekirdek + **ayrı CC BY-SA varlık paketi** | upstream profil/LUT verisi **CC BY-SA 4.0**; atıf + lisans metni + değişiklik bilgisi; bake etmek ShareAlike'i kendiliğinden kaldırmaz; bağımsız varlık koleksiyonu uygulama kodunu CC BY-SA'ya taşımaz (bundle koşulları kontrol edilmeli) |
| Kendi ölçümü / uyumlu bağımsız veri | daha sade dağıtım; daha yüksek profil oluşturma/doğrulama maliyeti; hak sahipleri kaydı gerekir |

Bugünkü durum: F1 zaten APK'da (OpenDRT). Film verisi için sahibin ayrı kararı bekleniyor; bu belge bağımsızdır.

WP 6.1 (masaüstü film referansı, `docs/FILM_REFERENCE.md`): referansın kodu, profil/tablo verisi ve ürettiği golden çıktılar **yalnız geliştirme makinesinde** (`~/.ritimcraw-dev/film-ref/`), ayrı bir süreç olarak çalışır; repoya ve APK'ya girmez. Repoya giren `tools/film-ref/` yalnız Ritimcraw'ın kendi araçları, sentetik patch tanımı ve profil **hash'leridir** (veri değil). `FilmReferenceDataGuardTest` bunu her Android kapısında doğrular. F4'ün "APK'da mı?" sütunu değişmedi: **Hayır**.

WP 6.2 (film tabloları + `.rfp` paket biçimi + uygulama içi yükleyici, `docs/FILM_PACK_FORMAT.md`): üretilen tablolar ve paketler profil verisinden türediği için **veri lisansına tabi** sayılır ve yalnız yerelde durur (`~/.ritimcraw-dev/film-ref/tables|packs/`). Paket manifesti kaynak URL + commit ile lisans adlarını ve lisans **metinlerinin** SHA-256'sını taşır (WP 7.4'ten beri Lisanslar ekranında gösterilir). APK'ya yalnız Ritimcraw'ın kendi yükleyici kodu girer (veri yok); paket yalnız kullanıcının seçtiği dosyadan uygulama özel dizinine kopyalanır. Koruma testi `.rfp`/`.f16` dosyalarını repo ağacında yasaklar. F4'ün "APK'da mı?" sütunu değişmedi: **Hayır**.

---

## 7. Boşluk listesi (yalnız işaretleme; yapılacak iş değil)

1. `NOTICE`'ta olmayanlar: ColorModel portu (F2), Samsung/Apple log materyalleri, colour-science (BSD-3-Clause), AgX look kaynakları, libc++ (LLVM istisnası), AndroidX/Compose/Kotlin/Guava/coroutines, ACES CTL pin'i.
2. `LicensesScreen`'de olmayan: Media3; fazla olan: tinydng, AudioFile (derlenmiyor); kullanıcıya görünen metinde başka bir projenin adı (ses DSP satırı).
3. `NOTICE` madde 4 (Mi-Log) ve Samsung/Apple için **yeniden dağıtım şart metni repoda yok**.
4. Proje adı `NOTICE`'ta "ritiMCRAW", uygulamada Ritimcraw.
5. `third_party/MANIFEST.md`: Samsung/Apple satırları yanlış tabloda; "Material Symbols SVGs: still missing" satırı güncel değil; ses DSP portu için girdi yok (emsal OpenDRT; NOTICE'ta var).
6. `app/src/test/resources/data/hdr10/reference_hdr10_p3d65_1000nit_2s.mp4`: kaynak ve üretim lisansı kayıtlı değil.
7. Release APK'da (R8 açık) yerel kitaplık içeriği ayrıca doğrulanmadı.

### 7.1 WP 7.4 durumu (beyan düzeltmeleri; lisans değişikliği yok)

- 1, 2, 4: `NOTICE` yeniden düzenlendi — **A** (APK'da, 16 girdi: F2 düğüm portu, libc++, AndroidX/Compose/Media3/Guava/Kotlin, colour-science, AgX, log/gamut sabitleri eklendi), **B** (yalnız repoda: doctest, tinydng, AudioFile, Mi-Log/Samsung/Apple dosyaları, test vektörleri), **C** (film paketleri). Başlık **Ritimcraw**; kardeş proje adı NOTICE'tan ve kullanıcıya görünen metinden çıkarıldı ("sibling project"). Lisanslar ekranı A'yı birebir listeler (Media3 eklendi; tinydng/AudioFile/doctest çıktı); `LicensesNoticeConsistencyTest` korur. Ekran ayrıca "Yüklü film paketleri" bölümünü manifestten gösterir.
- Lisans metinleri: `licenses/` (GPL-3.0, MIT, BSD-3-Clause, OFL-1.1, LLVM istisnası); Apache-2.0 = kök `LICENSE`.
- 5: `third_party/MANIFEST.md` — Samsung/Apple satırları doğru tabloya taşındı, Material Symbols "eksik" satırı kaldırıldı, "port edildi, vendored değil" tablosu (A5–A7) eklendi.
- Düzeltme (§2.4): normalizasyon dinamik portunun **look-ahead limiter**'ını kullanır (`AudioNormalize.cpp`); yalnız compressor/gate ve ducking analizi uygulamadan çağrılmaz.
- Açık kalanlar: 3 (Mi-Log/Samsung/Apple şart metni repoda yok), 6 (HDR10 test videosu kaynağı), 7 (release APK taraması), AgX config ve ACES CTL lisanslarının doğrulanması. Lisans yolu: `docs/LICENSE_DECISION.md`.

### 7.2 WP 8.1 — FFmpeg (LGPL-2.1-or-later), statik bağlama yükümlülükleri

- **Ne:** FFmpeg 8.0.4'ün yalnız `libavformat`, `libavcodec`, `libavutil` kitaplıkları; bileşenler `prores_ks`, `pcm_s16le`, `pcm_s24le`, `mov` (+ configure'un bunlar için kendiliğinden seçtiği yardımcılar). `--enable-gpl`, `--enable-version3`, `--enable-nonfree` **yok**; betik `config.h`'de `CONFIG_GPL 0` ve lisans dizesi "LGPL version 2.1 or later" olmazsa durur. Kaynak değiştirilmedi. Tam configure satırı ve kitaplık sha256'ları `third_party/ffmpeg-min/BUILD_INFO.txt`'de; lisans metni `third_party/ffmpeg-min/LICENSE.LGPL`. NOTICE A18, Lisanslar ekranı aynı satır.
- **Statik bağlama (LGPL-2.1 §6) — dağıtılan her APK için sunulması gerekenler** (araştırma I bölümü; hukuki değerlendirme değil):
  1. O sürümdeki FFmpeg'in **tam kaynağı** (tag `n8.0.4`, commit `254f19d922331abe208bd4f0b7df0fb0d493fd4a`) ve onu aynen üreten betik (`tools/build-ffmpeg-android.sh`), ya da bunların en az üç yıl geçerli yazılı teklifi.
  2. Kullanıcının **değiştirilmiş bir FFmpeg ile yeniden bağlayabilmesi** için malzeme: ya Ritimcraw'ın yerel kaynakları + derleme dosyaları (APK sürümünün commit'indeki depo yeterli; `app/src/main/cpp/CMakeLists.txt` `third_party/ffmpeg-min`'i yer değiştirilebilir biçimde bağlar), ya da `librawedit_jni.so`'nun **nesne dosyaları** (`.o`/`rawedit` statik kitaplığı) ve bağlama komutu. Depo yayımlanmıyorsa nesne dosyaları sürüm varlıklarına eklenmelidir.
  3. Uygulama içinde FFmpeg'in LGPL altında kullanıldığının bildirimi (Lisanslar ekranı) ve LGPL metni; ürün adında "FFmpeg" geçmez.
  4. Kullanıcının uygulamayı değiştirmesini ve tersine mühendisliği hata ayıklama için yasaklayan bir koşul APK'ya/sürüm notlarına konmaz.
- **APK durumu (WP 8.1):** FFmpeg sembollerine henüz başvuru yok; statik kitaplıklardan hiçbir üye `librawedit_jni.so`'ya girmez, APK boyutu değişmez. WP 8.2 ProRes yazıcıyı eklediğinde kod girer (aynı kitaplıklarla yapılan bir bağlama denemesinde: kodlayıcı + muxer + AVIO ≈ 0.9 MB soyulmuş `.so`). O WP'de §5 `strings` kanıtı yenilenmeli.
- **Açık:** sürüm sürecinde (WP 12.x / `tools/make-release-manifest.sh`) 1 ve 2. maddelerin sürüm varlığı olarak nasıl eklendiği henüz tanımlı değil.

### 7.3 WP 11.1 — LiteRT 2.4.1 (Apache-2.0), ön derlenmiş çalışma zamanı

- **Ne:** `v2.4.1` sürümünün değiştirilmemiş `android_arm64/libLiteRt.so` ve `libLiteRtClGlAccelerator.so` dosyaları + C API başlıkları (`third_party/litert`; URL'ler ve sha256'lar `BUILD_INFO.txt`'de, lisans metni `third_party/litert/LICENSE`). APK'da ayrı `.so` olarak `lib/arm64-v8a/` altında; `librawedit_jni.so` onlara bağlanmaz, ML kullanılınca `dlopen` ile açar.
- **İçerik:** `libLiteRt.so` içinde statik olarak TensorFlow Lite, Abseil, FlatBuffers, ruy (Apache-2.0) ve XNNPACK, cpuinfo (BSD) var (ikili dizelerinden). NOTICE A19 ve Lisanslar ekranı aynı satır; BSD metni `licenses/BSD-3-Clause.txt`.
- **Model ağırlıkları APK'da yok** (D12); her indirilebilir modelin lisansı WP 11.2 paket manifestinde taşınır.

### 7.4 WP 8.3 — OpenAPV 1.1.3.0 (BSD-3-Clause), statik kitaplık

- **Ne:** OpenAPV kodlayıcı/çözücü kitaplığı (tag `v1.1.3.0`, commit `b4ff69856b4c3e8849df431ee3db54fd535f9bf3`), `tools/build-openapv-android.sh` ile değiştirilmemiş kaynaktan, NEON çekirdekleriyle, uygulamasız ve paylaşımlı kitaplıksız derlenir; hata ayıklama bilgisi soyulur. Repoda yalnız `include/oapv/oapv.h`, `lib/arm64-v8a/liboapv.a`, `BUILD_INFO.txt` (CMake satırı + sha256) ve `LICENSE`. Kaynaklar repo dışında (`~/.ritimcraw-dev/openapv`).
- **Yükümlülük:** BSD-3: telif bildirimi + koşullar + feragat metni ikili dağıtımla birlikte (NOTICE A20, Lisanslar ekranı aynı satır, metin `third_party/openapv/LICENSE`); Samsung adı onay/tanıtım için kullanılmaz. Kaynak sunma yükümlülüğü yok.
- **APK durumu:** `librawedit_jni.so`'ya statik bağlı (yazılım APV yolu `apv/ApvSoftEncoder.cpp` çağırır); `RITIM_HAVE_OPENAPV` kitaplık yoksa 0 olur ve yazılım yedeği kapanır.

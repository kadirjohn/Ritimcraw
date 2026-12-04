# Ritimcraw özellik genişletme araştırması

**3 Aralık 2026 · Android 14–17 · ARM64**

Ritimcraw için ana karar, **GLES hattını koruyup timeline, kaynak çözme ve GPU kompozisyonunu birbirinden bağımsız planlamak**. İki tam çözünürlüklü HDR akışında ilk sınırın hangi telefonda codec, hangi telefonda GPU veya termal bütçe olduğunu cihaz testi belirleyecek. APV donanım yolu, DCP’nin ileri etiketleri, 4K ML ve AVIF HDR için sonuç doğrulaması özellik seçiminden önce gelmeli.

Bağlam ekli araştırma tarifinden alındı. Performans rakamlarının yanında çalışma yükü ve cihaz belirtilmiştir. Bant genişliği ve bellek hesapları teoriktir. Rapor için fiziksel Android cihazında test yapılmadı. Buradaki mimari öneriler, kaynak seçimi, zaman eşleme, renk işlemleri, katman sırası ve grafik beyazının önizleme ile export arasında aynı olması koşulunu korur. Önizlemenin ekrana sunum hızı ve ekranın HDR kapasitesi ayrı değişkenlerdir.

## A. GPU altyapısı

### A1. Android’de ANGLE ve cihaz kapsamı

**Kısa cevap**

Android 15–17’de ANGLE sistemde bulunabilen bir GLES sağlayıcısıdır. Android 17’de bazı yeni cihazlarda varsayılan olmuş durumda. Eylül 2026 Android 17 yamasında **Pixel 11 Pro XL** üzerinde varsayılan ANGLE, **Pixel 10 Pro XL** üzerinde varsayılan yerel GLES bağımsız olarak gözlendi. [A-1] [A-2] [A-3]

**Ayrıntı**

| Cihaz veya sürüm | Doğrulanan durum |
| --- | --- |
| Android 14 | ANGLE, Android 10’dan beri geliştirici/debug veya sistem entegrasyonu yollarıyla kullanılabiliyor. Android 14 genelinde stok varsayılan olarak doğrulanmadı. |
| Android 15 ve 16 | Google’ın belgesinde Android 15’ten itibaren isteğe bağlı katman. Mevcut sistem paketi ve izin verdiği yapı üzerinde uygulama bazında test edilebilir. |
| Android 17 | AOSP, yeni çıkan bazı cihazlarda varsayılan GLES sağlayıcısının ANGLE olduğunu doğruluyor. Google’ın örneğindeki manifest tercihi `com.android.graphics.driver.prefer_angle`. OEM ve uygulama için fiilî seçimi çalışma anında doğrula. |
| Pixel 11 serisi | Seri için yaygın kullanım raporu var. Yayımlanan doğrudan log ve karşılaştırma Pixel 11 Pro XL’e ait. Diğer varyantların ayrı ölçümü doğrulanmadı. |
| Pixel 10 Pro XL, Pixel 9 | Pixel 10 Pro XL’in belirtilen Android 17 derlemesi yerel GLES kullanıyor. Pixel 9, AOSP geliştirici ayarı testinde geçiyor. Pixel 9 ailesinin güncel tüm derlemelerinde varsayılan sürücü doğrulanmadı. |
| Samsung Galaxy S25 Ultra, S26 Ultra, Z Flip7 | Stok yazılımda Ritimcraw gibi üçüncü taraf uygulamalar için varsayılan ANGLE doğrulanmadı. |
| Xiaomi 15 Ultra, 17 Ultra ve OnePlus 13, 15 | Stok HyperOS/OxygenOS derlemelerinde üçüncü taraf uygulamalar için varsayılan ANGLE doğrulanmadı. ROM ve OTA sürümüyle birlikte kontrol edilmeli. |

[A-1] [A-2] [A-3] [A-4]

Compute için oluşturulan bağlamın GLES 3.1 veya üstü olması gerekir. ANGLE’ın Vulkan arka ucu GLES 3.2’ye kadar uyumlu bir yol sunar, ancak cihazın Vulkan özellikleri hangi GLES sürümü ve uzantıların dışarı açıldığını belirler. `GL_EXT_color_buffer_half_float` veya ilgili float renk tamponu desteğiyle **RGBA16F offscreen FBO**, 10-bit pencereli EGL yüzeyinden ayrı sınanmalı. ANGLE izleyicisinde Android Vulkan için RGB10_A2 ve RGBA16F **EGLConfig** sorunu tarihsel olarak kayıtlı. Bu kayıt mevcut cihazlardaki offscreen FBO davranışını ölçmüyor. [A-4] [A-5] [A-6]

`SurfaceTexture` + `GL_TEXTURE_EXTERNAL_OES` MediaCodec çıkışı için Android’in belgelenmiş yolu. `AHardwareBuffer` için GLES’te `eglGetNativeClientBufferANDROID` → `eglCreateImageKHR(EGL_NATIVE_BUFFER_ANDROID)` → uygun texture hedefi kullanılır. YUV/OES örnekleme, RGBA16F’e yazma ve compute içinde storage image olarak erişim ayrı özelliklerdir. Biçim/usage çiftini, renk dönüşümünü ve fence davranışını doğrulamak gerekir. Pixel 11 Pro XL’de ANGLE altında oyunlarda kare süresi sıçramaları ölçüldü. Aynı cihazlarda MediaCodec → OES, FP16 FBO veya compute için aktarılabilir yüzde kayıp **doğrulanmadı**. [A-2] [A-5] [A-7] [A-8]

**Ritimcraw için öneri**

Tanı ekranına `GL_VENDOR`, `GL_RENDERER`, `GL_VERSION`, EGL/GL uzantıları ve OS/ROM build’i ekle. Soğuk ve sıcak çalıştırmada dört kısa test yap: RGBA16F FBO yaz/oku, compute image/SSBO + bellek bariyeri, 10-bit MediaCodec → OES gri ve renk rampası, AHB import + fence ve yeniden kullanım. Sonuçları renderer + OS build’e göre sakla. İlk cihazlar Xiaomi 15 Ultra, Xiaomi 17 Ultra/S26 Ultra, Dimensity 9500 cihazı, Z Flip7 ve Pixel 10/11 olmalı. [A-1] [A-5] [A-7] [A-8]

**Güven seviyesi** Orta. Platform politikası ve belirtilen Pixel ölçümleri güçlü. Diğer OEM’lerin paket ve build bazında varsayılan seçimi açık.

**Kaynaklar** [A-1] [A-2] [A-3] [A-4] [A-5] [A-6] [A-7] [A-8]

### A2. GLES veya Vulkan kararı

**Kısa cevap**

F1 ve F4 için mevcut GLES çekirdeğinde çok girişli kompozisyon ekle. Vulkan arka ucunu ancak cihaz ölçümleri ortak GL yolunda çözülemeyen bir darboğaz veya tekrarlanabilir doğruluk sorunu gösterirse değerlendir. [A-1] [A-8] [A-9] [A-10]

**Ayrıntı**

| Ölçüt | Mevcut GLES 3.x | Yerel Vulkan |
| --- | --- | --- |
| Geliştirme maliyeti | İki girişli fragment pass, FBO havuzu, zaman damgalı texture kuyruğu ve mevcut shader’lar. | Shader portu, descriptor’lar, queue/layout geçişleri, harici bellek ve semaphore/fence yönetimi, yeniden cihaz doğrulaması. |
| Sürücü kararlılığı | Bilinen çalışan yol kullanılabilir. OEM GLES ve ANGLE ayrı test hedefleri. | Daha açık senkronizasyon ve kaynak yönetimi. Android Vulkan sürücüleri ve uzantı farkları cihaz testi gerektirir. |
| MediaCodec ile CPU kopyasız alışveriş | Decode Surface → OES → GLES, GLES → encoder input Surface. YUV→RGB ve RGB→YUV işlemleri veya GPU resolve yine gerçekleşebilir. | Decoder Surface’a AHB tüketicisi bağlanıp `VK_ANDROID_external_memory_android_hardware_buffer` ile import edilebilir. Harici YUV formatı için sampler/YCbCr ve fence kontrolü. Encoder tarafında `ANativeWindow` yüzey yetenekleri ve üretici yolu ayrıca doğrulanır. |
| 10-bit HDR encoder yüzeyi | `COLOR_FormatSurface`, ardından `createInputSurface()`, recordable EGLConfig ve RGB 10:10:10 + A2. Hedef transfer/tag’ler açık seçilir. | `VkSurfaceKHR` üzerinde 10-bit format ve hedef renk uzayı destekleniyorsa dene. AHB import ve 10-bit swapchain kabiliyeti, encoder’ın o buffer’ı kabul edeceğini tek başına göstermez. |
| Somut risk | OES dönüşümünde renk/range, GL sürücüsüyle EGLConfig uyumu ve çoklu codec kaynak sınırı. | Aynı codec kaynak sınırına ek olarak encode yüzeyi ve senkronizasyon entegrasyonu. |

[A-7] [A-8] [A-9] [A-10] [A-11]

Android CDD’nin 10-bit HDR düzenleme hattı koşulları ve `CodecCapabilities.FEATURE_HdrEditing` iyi ön filtrelerdir. Gerçek yol `eglChooseConfig`, `eglCreateWindowSurface`, geçerli renk/range değerleriyle örnek encode ve decode-back ile doğrulanmalı. GLES çalışması RGBA16F’te kalır. Son düğüm çıkış transfer eğrisini bir kez uygular, encoder girişine 10-bit nicemler ve BT.2020, HLG/PQ, range ve gerekiyorsa HDR statik metadata’yı tutarlı iletir. P010/YUV byte-buffer ve 10-bit RGB Surface farklı yeteneklerdir. [A-6] [A-9] [A-10] [A-11]

**Ritimcraw için öneri**

Kliplerin kaynak dönüşümü, renk ve geometri çıkışlarını zaman damgalı scene-linear texture olarak sun. Geçiş/blend pass’i bu iki çıkışı okur. Proje geneli renk ve DRT birleşik sonuçtan çalışır. Çıkış Surface hedefi değişse bile aynı shader parametreleri, sampling ve frame-time kullanılır. Export’ta encoder’ı ayrı ön test et. [A-8] [A-9] [A-10]

F1 geçişlerini aynı iki girişli op üzerinden tanımla. Crossfade ve siyaha/beyaza dissolve için lineer mix, flash/additive için ayrı ışık eğrisi, wipe/iris/luma wipe için yönlü, radyal veya luma maskesi, push için iki girişin koordinat dönüşümü. Blur ve whip pan ek örnekleme bütçesi taşır. Timeline’da geçiş uzunluğu, iki klibin kullanılabilir trim payı ve geçiş eğrisi açık olmalı. [A-9] [A-12] [D-1]

**Güven seviyesi** Yüksek. Mimari karar mevcut GLES hattı ve belgelenmiş encoder arabirimiyle uyumlu. Tek tek cihazların EGL/codec kombinasyonu ölçülmeli.

**Kaynaklar** [A-1] [A-6] [A-7] [A-8] [A-9] [A-10] [A-11]

### A3. 4K RGBA16F blend maliyeti

**Kısa cevap**

3840×2160’da iki RGBA16F okuma ve bir RGBA16F yazma, her texel bir kez harici belleğe gidiyorsa **199,07 MB/kare** ve **11,94 GB/s @ 60 fps** yapar. Tek basit pass 4K60 için makul bir hedef. Decode, RAW develop ve DRT ile birlikte uçtan uca 4K60 doğrulanmadı. [A-12]–[A-17]

**Ayrıntı**

RGBA16F piksel başına 8 bayt, bir UHD texture **66,36 MB / 63,28 MiB**. Tek pass 497,66 milyon çıktı pikseli/s ve nominal 995,33 milyon giriş örneği/s ister. Dört 1:1 giriş + bir çıktı **19,91 GB/s** yapar. Sonuç doğrudan 4 baytlık RGB10A2 hedefe yazılırsa iki girişli karşılık **9,95 GB/s**. Bu bir trafik modeli. Cache, framebuffer sıkıştırması ve tile belleği harici trafiği düşürebilir. Ölçekleme, dağınık örnekleme, yüklenmiş önceki framebuffer, ek geçici pass’ler ve ortak bellek trafiği artırabilir. [A-6] [A-12]

| GPU ailesi | Yayımlanan bellek bilgisi ve 199 MB için aritmetik |
| --- | --- |
| Adreno 750 · Snapdragon 8 Gen 3 | İkincil donanım tablosunda yaklaşık 76,8 GB/s tepe. Salt bölme ≈2,59 ms. |
| Adreno 830 · Snapdragon 8 Elite | Qualcomm ürün özeti LPDDR5X’i 5.300 MHz’e kadar listeliyor. DDR aktarım ve 64-bit veriyolu varsayımıyla ≈84,8 GB/s, salt bölme ≈2,35 ms. Gerçek cihaz süresi doğrulanmadı. [A-18] |
| Adreno 840 · Snapdragon 8 Elite Gen 5 | İkincil veri yaklaşık 84,8 GB/s tepe. Salt bölme ≈2,35 ms. |
| Immortalis-G925 MC12 / Mali-G1 Ultra MC12 · Dimensity 9400/9500 | MediaTek her iki platform için LPDDR5X 10.667 MT/s sınıfını listeliyor. 64-bit varsayımıyla ≈85,3 GB/s, salt bölme ≈2,33 ms. |
| Xclipse 950 · Exynos 2500 ve PowerVR DXT-48-1536 · Tensor G5 | LPDDR5X. Exynos 2500 için ikincil veriler yaklaşık 68–77 GB/s arasında ve kaynak birimlerinde tutarsızlık var. Tensor G5’in telefon düzeyinde sürdürülen GPU bant genişliği ve her iki GPU’nun gerçek 4K FP16 pass süresi doğrulanmadı. [A-17] |

[A-13]–[A-17]

GLES pass’ine fiilen 25–40 GB/s ayrıldığı varsayılırsa 199 MB için **5,0–8,0 ms** aritmetik senaryo elde edilir. 60 fps toplam bütçesi **16,67 ms**. Çok örnekli blur/whip geçişi veya iki demosaic+NR zinciri bu bütçeyi farklı ölçekte etkiler. [A-12]–[A-17]

**Ritimcraw için öneri**

Simple blend’i önce tek fullscreen pass ve önceden ayrılmış texture’larla ölç. İki FP16 girdi → FP16 çıktı, bilinear transformlu iki girdi ve dört girişli PiP koşullarını ayır. GPU timer query kullanılabiliyorsa disjoint örneklerini ayıkla. Adreno/Mali sistem izinde harici trafik, GPU zamanında p50/p95 ve en az 10 dakikada sunulamayan kare sayısını kaydet. Blur için düşük çözünürlükte ara buffer kullanacaksan aynı efekt tanımına ve örnekleme düzenine önizleme/export’ta sadık kal. [A-12]

**Güven seviyesi** Orta. Bayt hesabı kesin. Gerçek cihaz süreleri, etkin bellek hızı ve termal davranış henüz ölçülmedi.

**Kaynaklar** [A-6] [A-12] [A-13] [A-14] [A-15] [A-16] [A-17]

#### A kaynakları

- [A-1] Android Developers, *Use Vulkan for graphics*, Android 15+ ANGLE ve API 37 manifest tercihi. Erişim 3 Aralık 2026.
- [A-2] Android Authority, Pixel 11 Pro XL ve Pixel 10 Pro XL karşılaştırması. Eylül 2026.
- [A-3] AOSP Settings, ANGLE onay diyaloğu ve Android 17’de yeni cihaz varsayılanı. 2026 commit’i.
- [A-4] Google ANGLE, Android geliştirici kurulumu ve Vulkan uzantıları. Erişim 3 Aralık 2026. [Uzantı dökümü](https://github.com/google/angle/blob/main/doc/ExtensionSupport.md)
- [A-5] Khronos Vulkanised, *Vulkan on Android*, ANGLE GLES 3.2. 2026.
- [A-6] Khronos, `GL_EXT_color_buffer_half_float` spesifikasyonu. Erişim 3 Aralık 2026. [ANGLE RGB10_A2 / RGBA16F EGLConfig kaydı, 2019](https://issues.angleproject.org/42262698)
- [A-7] Android `SurfaceTexture` API referansı. Erişim 3 Aralık 2026. [Khronos EGL_ANDROID_get_native_client_buffer](https://github.com/KhronosGroup/EGL-Registry/blob/main/extensions/ANDROID/EGL_ANDROID_get_native_client_buffer.txt)
- [A-8] Khronos, `VK_ANDROID_external_memory_android_hardware_buffer`. Erişim 3 Aralık 2026.
- [A-9] Android `MediaCodec` API referansı. Erişim 3 Aralık 2026. [Android CodecCapabilities](https://developer.android.com/reference/android/media/MediaCodecInfo.CodecCapabilities)
- [A-10] Android 16 CDD, §2.2.7.1 ve §5.12, HDR düzenleme ve video performansı. 2025 sürümü.
- [A-11] Khronos, `EGL_ANDROID_recordable` spesifikasyonu. Erişim 3 Aralık 2026.
- [A-12] Android Developers, *Analyze texture memory bandwidth usage*, Adreno ve Mali sayaçları. Erişim 3 Aralık 2026.
- [A-13] Qualcomm, Snapdragon 8 Elite Gen 5 ürün bilgileri. 2025–2026.
- [A-14] HMC Tech, 8 Gen 3 / 8 Elite Gen 5 bellek tablosu. İkincil kaynak, erişim 3 Aralık 2026.
- [A-15] MediaTek, Dimensity 9400 ve 9500 ürün özellikleri. 2024 ve 2025. [Dimensity 9400](https://www.mediatek.com/products/smartphones/mediatek-dimensity-9400)
- [A-16] Notebookcheck, Adreno 840 platform tanımı. Erişim 3 Aralık 2026.
- [A-17] NanoReview, Exynos 2500 / Tensor G5 SoC ve GPU bilgisi. İkincil kaynak, erişim 3 Aralık 2026. [HMC Exynos 2500 ikincil bellek tablosu](https://hmc-tech.com/cpus/samsung-exynos-2500)
- [A-18] Qualcomm, Snapdragon 8 Elite ürün özeti, LPDDR5X bellek frekansı. Erişim 3 Aralık 2026.

[A-1]: https://developer.android.com/games/develop/vulkan/overview#about_angle
[A-2]: https://www.androidauthority.com/pixel-11-angle-gpu-test-gaming-problem-3712446/
[A-3]: https://android.googlesource.com/platform/packages/apps/Settings/+/a80b3dc13bf85e1188ba9cfba2bd2d1cfa80adbf
[A-4]: https://github.com/google/angle/blob/main/doc/DevSetupAndroid.md
[A-5]: https://vulkan.org/user/pages/09.events/vulkanised-2026/1200-Ian-Elliot-Vulkan%20on%20Android.pptx.pdf
[A-6]: https://registry.khronos.org/OpenGL/extensions/EXT/EXT_color_buffer_half_float.txt
[A-7]: https://developer.android.com/reference/android/graphics/SurfaceTexture
[A-8]: https://docs.vulkan.org/refpages/latest/refpages/source/VK_ANDROID_external_memory_android_hardware_buffer.html
[A-9]: https://developer.android.com/reference/android/media/MediaCodec
[A-10]: https://source.android.com/docs/compatibility/16/android-16-cdd
[A-11]: https://registry.khronos.org/EGL/extensions/ANDROID/EGL_ANDROID_recordable.txt
[A-12]: https://developer.android.com/agi/sys-trace/texture-memory-bw
[A-13]: https://www.qualcomm.com/smartphones/products/8-series/snapdragon-8-elite-gen-5
[A-14]: https://hmc-tech.com/cpus/qualcomm-snapdragon-8-elite-gen-5-vs-qualcomm-snapdragon-8-gen-3
[A-15]: https://www.mediatek.com/products/smartphones/mediatek-dimensity-9500
[A-16]: https://www.notebookcheck.net/Qualcomm-Snapdragon-8-Elite-Gen-5-Processor-Benchmarks-and-Specs.1123169.0.html
[A-17]: https://nanoreview.net/en/soc-compare/samsung-exynos-2500-vs-google-tensor-g5
[A-18]: https://docs.qualcomm.com/doc/87-83196-1/87-83196-1_REV_A_Snapdragon_8_Elite_Mobile_Platform_Product_Brief.pdf

## B. Eşzamanlı decode

### B1. Codec kapasitesi ve gerçek eşzamanlılık

**Kısa cevap**

`getMaxSupportedInstances()` bir üst sınır ipucu, `PerformancePoint` bir codec için piksel/blok hızı kapsamıdır. Hedef SoC’lerden hiçbirinde aynı anda **2× UHD HEVC Main10 60 fps** için cihaz, codec adı, build ve ölçüm birlikte doğrulanmadı. **4×1080p30 SDR** için medya performans sınıfı daha güçlü bir başlangıç noktasıdır. [B-1]–[B-6]

**Ayrıntı**

`VideoCapabilities.getSupportedPerformancePoints()` API 29’dur. `covers(MediaFormat)` veya `covers(PerformancePoint)` çözünürlük ve fps kapsamını kontrol eder. Noktaları farklı decoder oturumları için toplayarak kaynak rezervasyonu yapılamaz. `null` bilgi sunulmadığını, boş liste garanti edilen nokta bulunmadığını ifade edebilir. `getSupportedFrameRatesFor()` formatın limitidir. `getAchievableFrameRatesFor()` sunuluyorsa eldeki ölçümün tek oturum koşulunu bildirir ve cihaz durumu değişebilir. AndroidX #693 ve #2856, bazı cihazlarda düşük/uyumsuz ilan edilen noktaların akış seçimini etkilediğini gösteriyor. #2856, özellikle Android 15’e yükseltilen cihazlardaki **secure** decoder noktalarını belgeliyor. [B-1] [B-2] [B-5]

| İş yükü | Kamuya açık kanıt |
| --- | --- |
| 2× UHD60 10-bit HEVC | Adreno 750/830/840’lı Snapdragon 8 Gen 3/Elite/Elite Gen 5, Dimensity 9400/9500, Exynos 2500 ve Tensor G4/G5 için tam iş yükü doğrulanmadı. Dimensity 9500 teknik sayfası tek akışta 8K60 10-bit decode listeler. Tek akış spesifikasyonu iki instance koşulunu kurmaz. |
| UHD30 HDR eşzamanlı decode + encode | Android 16 CDD’de **MPC 35** beyan eden el cihazları için üç 10-bit UHD30 oturumu, bunların en fazla biri encoder. Android 17 ekinde MPC’ye göre eşzamanlı HDR transcode ve tek akış UHD60 şartları ayrı tablolar. |
| Dört 1080p kaynak | MPC 35’in SDR decoder şartı, HEVC dahil 3×1080p30 + 3×UHD30 yükü içeriyor. Dört 1080p30 SDR için güçlü kapasite göstergesi. Belirli dört 1080p60/Main10 oturumu ve decode+grade+encode birleşik yükü doğrulanmadı. |

[B-3] [B-4] [B-6]

**Ritimcraw için öneri**

`Build.VERSION.MEDIA_PERFORMANCE_CLASS`, decoder’ın canonical adı, profil/level, yüzey tipi, bit derinliği ve GPU yüküyle birlikte bir cihaz profili tut. 2×UHD30 Main10, 2×UHD60 Main10, 4×1080p30 SDR ve 4×1080p60’ı ayrı ölç. Geçiş decode’unda PTS’leri ve render teslimini say. Export’ta birlikte encoder da çalışsın. Xiaomi 15 Ultra’da 8 Elite profili, 17 Ultra ve S26 Ultra’da aynı nesil SoC’nin ayrı OEM profilleri olarak başlasın. [B-1]–[B-6]

**Güven seviyesi** Yüksek. API ve CDD sınırları açık. İstenen iş yüklerine ait model bazlı performans doğrulanmadı.

**Kaynaklar** [B-1] [B-2] [B-3] [B-4] [B-5] [B-6]

### B2. Decoder havuzu, pre-roll ve Media3 referansı

**Kısa cevap**

Oturumları sınırlı bir havuzda bütçele. Geçiş zamanından önce ikinci klibin önceki sync örneğinden decode başlat. İki klibin frame/PTS’i hazır olunca ortak timeline saatine göre birleştir. [B-7]–[B-11]

**Ayrıntı**

- `MediaExtractor.seekTo(..., SEEK_TO_PREVIOUS_SYNC)` ile hedef klibin decode başlangıcını bul. Trim girişinden önceki kareleri referans için işle. Kompozitöre ulaşan ilk geçerli kareyi PTS ile kabul et. Pre-roll süresini GOP mesafesi + ölçülen p95 configure/start → ilk geçerli kare + kontrollü güvenlik payı olarak ayarla. Bir codec’i yalnız uyumlu format ve Surface koşulları sağlandığında yeniden kullan. [B-7] [B-8]
- `MediaFormat.KEY_PRIORITY=0` etkileşimli ana oynatma için, `1` best-effort işler için kullanılabilir. `KEY_OPERATING_RATE` fps cinsinden codec’e beklenen çalışma hızını bildirir. Hızlandırılmış scrub/pre-roll için ayrı tahmin kullan. Dört oturuma birden yüksek talep bildirmenin kaynak tahsisine etkisini ölç. [B-8] [B-9]
- `MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE` (**1100**) durumunda aday oturumu kapat, bekleyen ön yükleme/boşta codec’i bırak ve sınırlı tekrar yap. `ERROR_RECLAIMED` (**1101**) sonrası geri alınan oturum serbest bırakılıp yeniden oluşturulur. `isTransient()` ve `isRecoverable()` sınıfları ayrıca kaydedilir. Kuyruklar codec çağrılarından ayrılır. Başarısız pre-roll ana klibi kilitlememeli. [B-7]
- Media3’te `Composition`, kendi içinde ardışık `EditedMediaItemSequence` girdilerini aynı zaman çizelgesine koyar. Video girişleri `MultipleInputVideoGraph.Factory` ile bağlanabilir. `DefaultVideoCompositor` giriş texture’larını PTS ve renk bilgisiyle alır. İlk kaydedilen akış çıkış PTS ve boyutunu belirler. Kompozitör ikincil kareleri birincil akışın zamanına göre eşleştirir ve kuyruk geri basıncını yönetir. `VideoCompositorSettings` / `OverlaySettings` katman yerleşimini, çıkış boyutunu ve alfa davranışını ayrı tanımlar. `CompositionPlayer` tek uygulama Looper’ından çağrılır. [B-10] [B-11]

**Ritimcraw için öneri**

F1 için iki video oturumu, F4 için ölçümle artan bir bütçe ve export encoder’ına ayrılan kapasite kullan. Havuz anahtarına MIME, profil, bit derinliği, boyut, renk ve Surface türünü koy. Texture kuyruğuna klip sürümü ve source PTS ekle, seek sonrası eski kareleri reddet. Önizleme, aynı kare sırasını koruyarak geçici olarak daha yavaş oynatılabilir. Export aynı kareleri koruyarak sırayla decode edip önbelleğe alabilir. Görünmeyen PiP katmanlarını zamanlamadan çıkar. [B-7]–[B-11]

**Güven seviyesi** Yüksek.

**Kaynaklar** [B-7] [B-8] [B-9] [B-10] [B-11]

### B3. Long-GOP reverse ve scrub

**Kısa cevap**

Önceki erişim noktasından ileri decode et, geçerli kareleri PTS ile tut ve bunları geriye doğru sun. Sık reverse ve interaktif scrub için intra-only proxy veya daha kısa bağımlılık zinciri ayrı bir medya türevi olabilir. [B-7] [B-8] [B-12]

**Ayrıntı**

Her GOP için önceki IDR/uygun random-access noktasına seek sonrası decode sırada ilerler, gösterim PTS’ine göre sunulur. HEVC açık GOP/CRA ve leading picture’lar için bağımlılık ve geçerli PTS aralığını kontrol et. `SurfaceTexture` üzerinde son görüntü tutulur. Reverse için decode çıktısı yeni bir dokuya alınıp saklanmalı veya erişim sırası farklı bir buffer yoluyla çözülmeli. Codec çıkış buffer’larını uzun süre elde tutmak kuyruğu durdurabilir. Scrub’da en yeni hedefi birleştir, aynı GOP içinde ileri yönde mümkünse mevcut decoder’ı sürdür. Android 14+ `BUFFER_FLAG_DECODE_ONLY` ara örneklerin referans olarak çözülüp görüntü olarak çıkmamasına yardımcı olur. [B-7] [B-8] [B-12]

| 2 saniye × 60 fps, UHD | Ham kare başına | 120 kare |
| --- | ---: | ---: |
| RGBA16F | 66,36 MB | 7,96 GB |
| P010 4:2:0, sıkı dizilim | 24,88 MB | 2,99 GB |
| 1080p 8-bit NV12 | 3,11 MB | 373 MB |

DPB, satır hizalaması, diğer girişler ve GL geçici belleği tabloda hariçtir. 120 kareyi yalnızca gerçek zaman hızında çözmek 2 saniye bekletir. GOP örnekleme ve kuyruk kapasitesi aynı anda ilk kare gecikmesini ve bellek tavanını belirler. Intra-only proxy için bit hızı kurulum kararıdır. Örneğin **100 Mb/s ≈ 750 MB/dakika** salt video. Media3’ün scrub stratejisi coalescing, decode-only ve gereksiz flush’ı önlemeyi belgeler. [B-7] [B-8] [B-12]

**Ritimcraw için öneri**

Bir önceki erişim noktası + küçük LRU kare penceresiyle başla. Bellek tavanı aşılırsa GOP parçalarını yeniden çöz veya zaman çizelgesi için intraframe proxy hazırla. Formatları renk/PTS ile eşleştir. Proxy orijinalden farklı sonuç veriyorsa onu ayrı bir hızlı taslak modu olarak açıkça göster. Normal önizleme ve export aynı kaynak/efekt/zaman eşlemesini kullanır. Export için başlangıç/son kare, seek ve B-frame yeniden sıralama testleri ekle. [B-7] [B-12]

**Güven seviyesi** Yüksek.

**Kaynaklar** [B-7] [B-8] [B-12]

#### B kaynakları

- [B-1] Android `MediaCodecInfo.CodecCapabilities`. API 23 instance sınırı ve codec özellikleri. Erişim 3 Aralık 2026.
- [B-2] Android `VideoCapabilities.PerformancePoint`, API 29. Erişim 3 Aralık 2026. [VideoCapabilities](https://developer.android.com/reference/android/media/MediaCodecInfo.VideoCapabilities)
- [B-3] Android 16 CDD, §2.2.7.1, MPC 35. 2025.
- [B-4] Android 17 CDD, MPC supplemental §5.1/H-1-2, H-1-15 ve H-1-19. 2026.
- [B-5] AndroidX Media #2856, API 35’e yükselen cihazlarda secure performans noktaları. 2025. [AndroidX Media #693, 2023](https://github.com/androidx/media/issues/693)
- [B-6] MediaTek Dimensity 9500 ürün sayfası. 2025, erişim 3 Aralık 2026.
- [B-7] Android `MediaCodec.CodecException`. Erişim 3 Aralık 2026. [MediaCodec yaşam döngüsü](https://developer.android.com/reference/android/media/MediaCodec)
- [B-8] Android `MediaExtractor` seek API. Erişim 3 Aralık 2026.
- [B-9] Android `MediaFormat`, `KEY_PRIORITY` ve `KEY_OPERATING_RATE`. Erişim 3 Aralık 2026.
- [B-10] Android Media3, *Preview Edits with CompositionPlayer*. Erişim 3 Aralık 2026.
- [B-11] Media3 `DefaultVideoCompositor`. Erişim 3 Aralık 2026. [Composition](https://developer.android.com/reference/androidx/media3/transformer/Composition)
- [B-12] Android Media3, *Scrubbing mode*. Erişim 3 Aralık 2026.

[B-1]: https://developer.android.com/reference/android/media/MediaCodecInfo.CodecCapabilities
[B-2]: https://developer.android.com/reference/android/media/MediaCodecInfo.VideoCapabilities.PerformancePoint
[B-3]: https://source.android.com/docs/compatibility/16/android-16-cdd
[B-4]: https://source.android.com/docs/compatibility/17/mpc
[B-5]: https://github.com/androidx/media/issues/2856
[B-6]: https://www.mediatek.com/products/smartphones/mediatek-dimensity-9500
[B-7]: https://developer.android.com/reference/android/media/MediaCodec.CodecException
[B-8]: https://developer.android.com/reference/android/media/MediaExtractor
[B-9]: https://developer.android.com/reference/android/media/MediaFormat
[B-10]: https://developer.android.com/media/media3/transformer/compositionplayer
[B-11]: https://developer.android.com/reference/androidx/media3/effect/DefaultVideoCompositor
[B-12]: https://developer.android.com/media/media3/exoplayer/scrubbing


## C. Hız ve zaman yeniden eşleme

### C1. Pitch koruyan ses esnetme

**Kısa cevap**

Sonic konuşma ve düşük CPU maliyeti için, Rubber Band R3 müzik ve karmaşık materyal için başlangıç adayları. SoundTouch müzikte CPU/kalite dengesini denemeye değer. 0,25× ve 4× uçlarında bütün seçenekler içerik bazında kalite ve süre testi gerektirir. [C-1]–[C-4]

**Ayrıntı**

| Kütüphane | Algoritma ve girdi | 0,25×–4× kalite ve CPU | ARM64 ve lisans |
| --- | --- | --- | --- |
| Sonic / Media3 Sonic | Konuşmanın periyoduna dayalı zaman alanı işleme. `SonicAudioProcessor.setSpeed()` ve `setPitch(1f)`. | Konuşmayı 2× üzeri hızlandırma tasarım odağı. Uzun yavaşlatmada yankı, karmaşık müzik ve vurucularda artefakt dinle. İlk denenmesi gereken düşük maliyetli seçenek. | C ve Java uygulaması, Apache-2.0. Media3 Java işlemcisinde ayrı ölçülmüş NEON yolu doğrulanmadı. |
| SoundTouch 2.4 ailesi | WSOLA benzeri örtüşme araması, `setTempo()`, PCM float/short. `SEQUENCE_MS`, `SEEKWINDOW_MS`, `OVERLAP_MS`. | Konuşma ve müzik. Quick-seek CPU’yu azaltır ve kaliteyi etkileyebilir. Çok düşük tempoda tekrar/yankı, kısa vuruşlarda geçişleri ölç. Belge yaklaşık 100 ms algoritmik gecikme bildirir, ayarlara bağlıdır. | C++/Android. Upstream belgesi ARM’de NEON ile otomatik vektörleştirmeyi bildirir. LGPL-2.1 veya ticari lisans. |
| Rubber Band 4.0.0 | `RubberBandStretcher` R2/Faster veya R3/Finer. Real-time `setTimeRatio()`, offline `setKeyFrameMap()` ve study/process. | R3 zengin müzikte daha iyi aday, daha ağır CPU maliyeti. R2 daha hafif. Streaming başlangıç padding’i, start delay ve çıktı sayısı dikkate alınmalı. 0,25× oynatma için time ratio 4. | C++ ARM64’te derlenebilir. FFT/resampler yapılandırması optimizasyonu etkiler. Ortak bir Android ARM64 NEON benchmark’ı doğrulanmadı. GPL-2.0-or-later veya ticari lisans. |

[C-1] [C-2] [C-3] [C-4]

`SonicAudioProcessor` tek hız/pitch işleyicisidir. Media3’ün `SpeedChangingAudioProcessor(SpeedProvider)` katmanı `getSpeed(inputTimeUs)` ve `getNextSpeedChangeTimeUs(inputTimeUs)` ile hız aralıklarını belirler ve süre eşlemesini sunar. Bu arayüz parça parça sabit hızlar içindir. Sürekli rampayı yeterince sık ve kontrollü örneklenen hız değişimlerine dönüştürmek gerekir. Media3 1.9.0, düzenleme için A/V birlikte `EditedMediaItem.Builder.setSpeed(SpeedProvider)` yolunu ekledi. Uç noktalarda çok sık değişim, gecikme ve transient etkisi için dinleme testi gerektirir. [C-4] [C-5] [C-6]

**Ritimcraw için öneri**

Klip başına PCM decode sonrası ve miks öncesi esnet. İlk sürümde Sonic’i sabit hız ve bölümlü rampa için kullan. Aynı işleyici, rampanın başlangıç durumu, segment sınırları ve örnek sayısı her iki çıkışta ortak olsun. 48 kHz stereo testlerinde konuşma, davul, bas ve stereo müziği 0,25×, 0,5×, 1,5×, 2×, 4× ile dinle. Geçiş sınırında klik, net örnek sayısı ve p95 işlem süresi ölç. Müzik alternatifi için SoundTouch ve R3’ü aynı testte karşılaştır. Sıfır hızda ses için varsayılan sessizlik, reverse ses için ayrı ürün davranışı tanımla. [C-1]–[C-6]

**Güven seviyesi** Yüksek API ve lisanslar için. Aynı cihaz/ayar ile üçünün uç hız kalite ve CPU karşılaştırması doğrulanmadı.

**Kaynaklar** [C-1] [C-2] [C-3] [C-4] [C-5] [C-6]

### C2. Frame blending ve hareket telafili ara kare

**Kısa cevap**

Nearest, sabit hız ve rampanın deterministik varsayılanı olsun. Frame blending ayrı kalite seçeneği olarak ucuzdur. Hareket telafili ML interpolasyonu ilk sürümde önceden hesaplanan bir kalite seçeneği olarak daha uygulanabilir. Hedef cihazların 4K HDR/RAW iş yükünde gerçek zaman doğrulanmadı. [C-7]–[C-11]

**Ayrıntı**

| Yol | Yayımlanan sonuç ve sınırı | Lisans / uygunluk |
| --- | --- | --- |
| Nearest veya iki komşu kare blend | PTS’e göre seçim deterministik. Frame blending’de iki doku okunur, hareketli kenarlarda çift görüntü oluşabilir. Kesimde komşu klibe geçme. | Mevcut GLES. Blend’i scene-linear ve aynı zaman fonksiyonuyla uygula. |
| Practical-RIFE 4.25 / 4.25.lite | RIFE’nin ilk projesi RTX 2080 Ti’da 720p 2× için 30+ fps bildiriyor. Bu masaüstü referansı. Android Vulkan+ncnn uygulama yazısında 1080p yaklaşık 4,0–4,2 üretilen kare/s raporlanmış. Aynı telefon modeli/derlemesiyle tekrar ve 4K ölçüm doğrulanmadı. | Practical-RIFE, kodu ve projede açıkça listelenen indirmeleri MIT altında sunuyor. `rife-ncnn-vulkan` ayrı MIT uygulaması. Paketlenen ağırlığın kökenini doğrula. |
| ANVIL-S, INT8 | 1080p NPU forward-pass SD 8 Gen 3’te **12,8 ms**, SD 8 Gen 2’de **15,5 ms**. SD 8 Gen 3’te uçtan uca **28,4 ms medyan / kare çifti**, 30 dakikada çiftlerin %94,9’u 33,3 ms altında. Dimensity 9300 ve 9400+ için yalnız inference **24,4 / 25,5 ms**. | Makale preprint, yayımlanan ağırlıklar model kartında MIT. Demo H.264 hareket vektörlerini yeniden kullanıyor. Aynı yolun RAW, HEVC, P010 veya 4K HDR için sonuçları doğrulanmadı. |

[C-7]–[C-11]

ANVIL’in aynı testinde RIFE, SD 8 Gen 3 NPU’da ancak **360p** için 14,7 ms olarak listeleniyor. İki NPU süresi farklı çözünürlükler için. Oyunların üretici frame-generation seçenekleri de RAW/HDR kurgu benchmark’ı olarak kullanılamaz. Ara kare kalite testine sahne kesimi, occlusion, whip pan, küçük metin, rolling shutter, flaş ve farklı pozlama ekle. HDR için sRGB/INT8 girdiyi doğrudan renk çıkışı yapmak yerine model tahmininden akış/maske alıp lineer FP16 kaynak kareleri warp etme yolunu dene. [C-7]–[C-11]

**Ritimcraw için öneri**

İlk sürümde nearest ve linear frame blend. Optical-flow kalite modu seçilirse sahne kesiminde fallback ve GOP/trim sınırı kuralı koy. Akış/ara kareyi klip, source PTS çifti, interpolasyon katsayısı, çözünürlük ve model sürümüyle önceden hesapla. Seçili kalite modunda aynı ara kareler preview/export’a verilir. Önce 1080p ve offline export süresini ölç. 4K için süre, bellek ve HDR renk hatası doğrulanınca aç. [C-7]–[C-11]

**Güven seviyesi** Orta. ANVIL’in ölçümü ayrıntılı, Ritimcraw kaynak türleri ve 4K performansı açık.

**Kaynaklar** [C-7] [C-8] [C-9] [C-10] [C-11]

### C3. Timeline zamanından kaynak zamanına

**Kısa cevap**

Hız, timeline ekseninde tanımlıysa kaynak ilerlemesi signed speed eğrisinin integralidir. Tek eşleme, video PTS seçimini ve ses örnek bütçesini birlikte yönetir. [C-6] [C-12]

**Ayrıntı**

- Yerel timeline zamanı $t$, kaynak zamanı $s$ ve hız $v$ için $s(t)=s_0+\int_0^t v(u)\,du$. Sabit hızda $s_0+vt$. Reverse’da $v<0$ ve uygun başlangıç $s_0$. Freeze’de $v=0$. Hız noktaları kaynak zamanı eksenindeyse pozitif monoton parçada $dt/ds=1/v(s)$ ile ters eşleme gerekir. [C-6] [C-12]
- Doğrusal hız rampasının alanı trapez, parça parça sabit hızın alanı dikdörtgendir. Parametrik Bézier’de yatay koordinat timeline ise önce $x(u)=t$ çözülür. Parça alanı $\int_0^u y(w)x'(w)\,dw$. Monoton $x$, monoton veya yön değiştirebilen $s$ parçaları ve segment başı kümülatif alan saklanır. [C-12]
- Örneğin 24000/1001 fps’te $i$ numaralı çıktı karesinin başlangıcı $i\cdot1001/24000$, merkez örnekleme için $(i+0{,}5)\cdot1001/24000$. Örnekleme kuralını sabitle, zamanı rasyonel olarak üret ve kaynağa eşledikten sonra CFR indeksine veya VFR PTS komşularına tek kez yuvarla. Tamsayı µs’yi her karede biriktirmek yerine mutlak rasyonel saatten dönüştür. Kaynak trim aralığını yarı açık tut. [C-12]
- Ses bloğunun kaynak sınırlarını aynı fonksiyondan al. 48 kHz için çıktı sayısını iki mutlak zamanın örnek indeksleri farkından üret. Esnetici gecikmesini ve flush kuyruğunu telafi et. Son sample sayısını hedef süreye bağla. OTIO `LinearTimeWarp.time_scalar`, `FreezeFrame` ve genel `TimeEffect` serileştirmesine örnek verir. Ritimcraw Bézier eğrisi için kendi eğri şeması gerekir. [C-4] [C-6] [C-12]

**Ritimcraw için öneri**

JSON’a eğrinin timeline veya kaynak ekseni, clip in/out, zaman bazının kesri, anahtarlar ve interpolation türünü kaydet. Testlerde 23,976/29,97, VFR, sıfırdan geçen hız, reverse ve çok uzun timeline kullan. Bir ses darbesi ile görsel flaşın çıkıştaki zaman farkını ölç ve rastgele seek’te aynı kareyi doğrula. [C-6] [C-12]

**Güven seviyesi** Yüksek.

**Kaynaklar** [C-4] [C-6] [C-12]

#### C kaynakları

- [C-1] Waywardgeek, libsonic kaynak ve Apache-2.0 lisansı. Erişim 3 Aralık 2026. [Algoritma ve konuşma örnekleri](https://github.com/waywardgeek/sonic/tree/master/samples)
- [C-2] SoundTouch upstream README, 2.4.0, algoritma, gecikme, ARM ve lisans. Erişim 3 Aralık 2026.
- [C-3] Breakfast Quay, Rubber Band Library 4.0.0 API. 2024, erişim 3 Aralık 2026. [Lisans ve dağıtım](https://www.breakfastquay.com/rubberband/)
- [C-4] AndroidX Media3, `SonicAudioProcessor`. Erişim 3 Aralık 2026.
- [C-5] AndroidX Media3, `SpeedChangingAudioProcessor` ve `SpeedProvider`. Erişim 3 Aralık 2026. [SpeedProvider](https://developer.android.com/reference/androidx/media3/common/audio/SpeedProvider)
- [C-6] Android Developers Blog, Media3 1.9.0, düzenlemede hız API’si. 2025.
- [C-7] Huang vd., RIFE ECCV 2022. [Practical-RIFE ağırlıkları ve MIT lisansı, 2024](https://github.com/hzwer/Practical-RIFE)
- [C-8] nihui, RIFE ncnn Vulkan uygulaması, MIT. Erişim 3 Aralık 2026.
- [C-9] Allen Kuo, Android Vulkan+ncnn+RIFE uygulama ve ölçüm notları. 2026.
- [C-10] Shibo Liu, ANVIL, arXiv:2603.26835 ve cihaz ölçüm tablosu. 27 Mart 2026. [Preprint](https://arxiv.org/abs/2603.26835)
- [C-11] ANVIL model kartı, MIT ve dağıtım koşulları. 2026.
- [C-12] Academy Software Foundation, OpenTimelineIO 0.15.0 `TimeEffect` / `LinearTimeWarp` referansı. Erişim 3 Aralık 2026. [Serileştirme şeması](https://github.com/AcademySoftwareFoundation/OpenTimelineIO/blob/main/docs/tutorials/otio-serialized-schema.md)

[C-1]: https://github.com/waywardgeek/sonic
[C-2]: https://www.surina.net/soundtouch/readme.html
[C-3]: https://www.breakfastquay.com/rubberband/code-doc/index.html
[C-4]: https://developer.android.com/reference/androidx/media3/common/audio/SonicAudioProcessor
[C-5]: https://developer.android.com/reference/androidx/media3/common/audio/SpeedChangingAudioProcessor
[C-6]: https://developer.android.com/blog/posts/media3-whats-new
[C-7]: https://github.com/Soooda/RIFE
[C-8]: https://github.com/nihui/rife-ncnn-vulkan
[C-9]: https://allenkuo.medium.com/building-a-high-performance-ai-frame-interpolation-pipeline-on-android-with-vulkan-ncnn-rife-8f279cef51cd
[C-10]: https://nihildigit.dev/anvil/
[C-11]: https://huggingface.co/NihilDigit/anvil
[C-12]: https://opentimelineio.readthedocs.io/en/v0.15/api/python/opentimelineio.schema.html

## D. Kompozisyon ve blend

### D1. Scene-linear ve sanatsal blend uzayları

**Kısa cevap**

Normal kompoziti ve ışık toplamayı ortak scene-linear RGB’de yap. Screen, overlay, soft light ve W3C’nin hue/saturation/color/luminosity ailesi için tanımlanmış, sürümlenmiş bir renk alanı ve beyaz seviyesi seç. Formüllerin görünümü seçilen sayısal alana bağlı. [D-1]–[D-3]

**Ayrıntı**

- Premultiplied katmanlar için source-over, $c_o=c_s+(1-\alpha_s)c_b$ ve $\alpha_o=\alpha_s+(1-\alpha_s)\alpha_b$. Sanatsal blend fonksiyonu $B(C_b,C_s)$ düz (straight) renkleri alır. Kesişim terimi $\alpha_s\alpha_b B$ olur. Dolayısıyla $c_o=(1-\alpha_s)c_b+\alpha_s(1-\alpha_b)C_s+\alpha_s\alpha_b B$. Sıfır alfada güvenli sıfır renk, grup opaklığında RGB ve alfaya aynı çarpan. [D-1]
- Normal, scene-linear crossfade ve ışık ekleme HDR’de 1 üstünü korur. `plus-lighter` Porter–Duff işlemi ile bir sanatsal Add modunun yarı saydam davranışı ayrıdır. Editörün hangisini sunduğu belirgin olmalı. Multiply’ın sonucu hangi değerin beyaz/identity sayıldığına bağlı. Difference mutlak kanal farkıdır, lineer uygulama ile display kodlu görünüm farklıdır. [D-1] [D-2]
- Screen $b+s-bs$ için $b=s=2$ sonucu **0**, overlay’in yüksek dalı $1-2(1-b)(1-s)$ için **−1**. W3C blend sonucunu seçili renk aralığına sınırlar. 0–1 görünümü isteyen modları tanımlı bounded görünüm alanında uygula. Gamut/range ve aralığa sığmayan piksellere uygulanacak eşleme belgelenmeli. PQ/HLG veya scene log kod değerlerini doğrudan bu formüllere vermek farklı eşik ve kontrast üretir. [D-1]
- W3C nonseparable `Lum` ağırlıkları 0,30/0,59/0,11 ve `ClipColor` ile tanımlanmış. Bu semantik korunacaksa referans renk uzayıyla birlikte kullan. Scene geniş gamut luma için o uzayın XYZ Y katsayıları ve açıkça tanımlanmış farklı bir mod gerekir. After Effects, blend için lineer çalışma alanı veya `Blend Colors Using 1.0 Gamma` ayarı sunuyor, 32 bpc projeleri 1 üstü ve 0 altı değerleri taşıyabiliyor. Bu ayarlar farklı görünüm seçeneklerinin varlığını gösterir. [D-1] [D-2] [D-3]

**Ritimcraw için öneri**

F4’te önce Normal ve Linear Add. Ardından W3C uyumlu sanatsal modları, referans SDR görünümlü bounded renk alanı ve tanımlı alfa kompozitiyle ekle. Görünüm tabanlı katmanı son DRT sonrası grafik koluna yerleştirme, veya scene katmanı için HDR’ye nasıl geri dönüleceğini ayrı sürümlenmiş renk politikasıyla tanımlama seçeneklerinden birini ürün olarak sabitle. Log depolamadan çıkar, blend için lineere veya seçilen görünüm alanına geç, sonra gereken aşamaya dön. Golden karelere 0 alfa, premultiplied kenar, 1 üstü parlak plakalar ve doygun BT.2020 renkleri koy. [D-1]–[D-3]

**Güven seviyesi** Yüksek.

**Kaynaklar** [D-1] [D-2] [D-3]

### D2. HDR grafik ve metin beyazı

**Kısa cevap**

Broadcast uyumlu bir başlangıç için HDR grafik beyazını **203 cd/m²** hedefle. Bu, PQ sinyalinde yaklaşık **%58**, nominal 1.000 cd/m² referans HLG ekranda **%75 HLG**. Basit SDR preset’i için 100 cd/m² referans beyazı ayrı seçilebilir. [D-4] [D-5]

**Ayrıntı**

| Çıkış | Referans grafik beyazı | Uygulama |
| --- | --- | --- |
| SDR Rec.709 | 100 cd/m² mastering varsayımı | Grafik beyazı göreli 1.0. Seçilen SDR ekran transferini uygula. |
| HDR10/PQ BT.2020 | 203 cd/m² | ST 2084 ters EOTF ile yaklaşık 0,581, 10-bit narrow yaklaşık 573. |
| HLG BT.2020 | Referans 1.000 cd/m² ekran üzerinde ≈203 cd/m² | Nominal HLG sinyali 0,75, 10-bit narrow 721. Ekran tepe parlaklığı ve sistem gamma’sıyla görünüm değişir. |

[D-4] [D-5]

sRGB başlık rengini önce lineere ve çıktı primaries’ine getir, göreli beyazı hedef luminance’a ölçekle. Scene video DRT’den çıktıktan sonra başlıkları display-linear alanda alpha-composite et. En sonda tek transfer encode ve range nicemlemesi yap. HLG display-linear parlaklığını kodlarken seçilen referans OOTF’yi hesaba kat. Proje klipleriyle birlikte ışığa/renk düzenlemeye tepki vermesi istenen grafik için ayrı scene katmanı tanımlanabilir. [D-4] [D-5]

**Ritimcraw için öneri**

Başlık rengini göreli ve hedef bağımsız kaydet. 203 nit HDR grafik beyazını tek proje ayarından preview/export’a ver. SDR için kendi DRT preset’ini seç. Küçük beyaz glyph, opak renkli şekil, yarı saydam kenar ve HDR highlight üzerindeki gölgeyi kadranda ölç. HLG ve PQ için metadata ile decoded pixel değerini birlikte kontrol et. [D-4] [D-5]

**Güven seviyesi** Yüksek. Rakamlar referans üretim koşullarına ait, telefon paneli aynı cd/m²’yi garanti etmez.

**Kaynaklar** [D-4] [D-5]

#### D kaynakları

- [D-1] W3C, *Compositing and Blending Level 1*, 21 Mart 2024 Candidate Recommendation Draft, §5 ve §10.
- [D-2] Adobe, *Managing color in After Effects*, lineer gamma blend. 2026.
- [D-3] Adobe, *After Effects color basics*, 32-bpc aralık. Erişim 3 Aralık 2026.
- [D-4] ITU-R BT.2408-9, HDR üretim kılavuzu, Mart 2026. [BT.2408-8, §2.1 ve §5, Kasım 2024](https://www.itu.int/dms_pub/itu-r/opb/rep/R-REP-BT.2408-8-2024-PDF-E.pdf)
- [D-5] ITU-R BT.2100, PQ ve HLG transfer fonksiyonları. [BT.2100-3, Şubat 2025](https://www.itu.int/rec/R-REC-BT.2100)

[D-1]: https://www.w3.org/TR/compositing-1/
[D-2]: https://helpx.adobe.com/after-effects/desktop/adjust-colors/color-management/color-management.html
[D-3]: https://helpx.adobe.com/after-effects/desktop/adjust-colors/color-basics/color-basics.html
[D-4]: https://www.itu.int/pub/R-REP-BT.2408-9-2026
[D-5]: https://www.itu.int/rec/R-REC-BT.2100

## E. Animasyonlu metin

### E1. Canvas, atlas ve HardwareBuffer

**Kısa cevap**

Varsayılan yol, Android `StaticLayout` ile şekillendirip **metin sınırlarına kırpılmış** sprite’ı cache’lemek. Fade, kayma, ölçek ve blur aynı texture üzerinde GL efektleridir. Yoğun dinamik metinde HardwareBufferRenderer’ı ölç. MSDF’yi yüksek sayıda tekrar kullanılan vektör glif ve büyük ölçek aralığı için değerlendir. [E-1]–[E-5]

**Ayrıntı**

| Yol | 4K export maliyeti | Tipografi |
| --- | --- | --- |
| `StaticLayout` → CPU `Canvas` → bitmap texture | Her karede bütün UHD RGBA8’i yüklemek **33,18 MB/kare**, 60 fps’te **1,99 GB/s** upload. Sadece upload hesabı. 3.840×512 ile **7,86 MB/kare**. Layout/atlas cache’i ve yeniden kullanım maliyeti önemli ölçüde düşürür. | Android şekillendirme, bidi, font fallback, birleşik karakterler ve sistem emoji desteği. Variable font eksenleri Android font API’leriyle. |
| SDF / MSDF glif atlası | Atlas ilk üretim/yükleme ve glyph quad’ları. Her karede değişen konum/alpha düşük yük. Font, glyph ID, eksen kombinasyonu ve boyut aralığı cache’i etkiler. | Harf başına Unicode atlası ligatür, bağlam ve bidi’yi çözmez. `TextShaper` / HarfBuzz + gerçek glyph ID, pozisyon ve font örneği gerekir. Renkli emoji için RGBA sprite/fallback tut. |
| `HardwareBufferRenderer` + `RenderNode` | API 34’ten itibaren display list GPU tarafından verilen `HardwareBuffer`’a çizilir. CPU bitmap upload’ı kalkabilir. AHB/EGL import, GPU işi, tampon sayısı ve fence beklemesi kalır. Tam UHD RGBA8 çift tampon ≈66,36 MB. | Android Canvas/Skia şekillendirmesi korunur. Donanım Canvas’ta kullanılan efekt, alfa ve renk alanı gerçek EGL import yolunda test edilmeli. |

[E-1]–[E-5]

`RenderNode.beginRecording()` → `HardwareBufferRenderer.setContentRoot()` → `obtainRenderRequest()` → `RenderRequest.draw(...)` ve `RenderResult.getFence()` API 34 yoludur. AHB’nin GPU render + sample usage kombinasyonunu doğrula. Tüketici hazır fence’i bekler, üretici de GL örneklemesi bitene kadar buffer’ı yeniden yazmaz. `HardwareRenderer.setSurface()` bir Surface kuyruğuna çizer. Doğrudan verilen AHB için `HardwareBufferRenderer` kullanılır. [E-2] [E-3]

**Ritimcraw için öneri**

Metni layout değişince rasterleştir. Sprite sınırlarını gölge/blur payıyla genişlet ve lineer alpha kompozitini D2’deki grafik kolunda yap. Daktiloda bütün paragrafı şekillendirip reveal maskesi kullan. Gerçek karakter başı bağımsız hareket için glif kümelerine göre pre-render ya da atlas oluştur. Ölçüme Türkçe `İıŞşĞğ`, Arapça/İbranice, karma LTR/RTL, aile/ten rengi emoji ve variable font `wght` animasyonu koy. Aynı export’u farklı cihazlarda birebir üretmek gerekiyorsa sürümlenmiş font ve fallback stratejisi kullan. [E-1]–[E-6]

**Güven seviyesi** Yüksek API ve bant hesabı için. Aynı cihazda üç render yolunun p95 maliyeti doğrulanmadı.

**Kaynaklar** [E-1] [E-2] [E-3] [E-4] [E-5] [E-6]

### E2. Grafem kümesi ve görsel animasyon

**Kısa cevap**

API 24’ten beri `android.icu.text.BreakIterator.getCharacterInstance(Locale)` kullan. `setText()`, `first()`, `next()`, `DONE` ile UTF-16 ofsetlerinden görünür karakter kümeleri elde edilir. [E-6] [E-7]

**Ayrıntı**

UAX #29’un extended grapheme kuralları birleşen işaretleri, emoji modifier, flag regional indicator ve ZWJ aile dizilerini hesaba katar. Örneğin `I\u0307` ile birleşik işaret, `👍🏽`, `🇹🇷`, `👨‍👩‍👧‍👦` için animasyon birimlerini platformda test et. Grapheme sınırı metindeki mantıksal ofsettir. Basılı glyph, ligatür ve bidi’nin görsel sırası şekillendirme sonucuna bağlıdır. Bir glyph birkaç mantıksal kümeyi kapsıyorsa görünürlüğü cluster grubu veya mask üzerinden ele al. Yeni Unicode verisi, cihazın ICU sürümüyle değişebilir. [E-4] [E-6] [E-7]

**Ritimcraw için öneri**

Tam layout’ı bir kez hesapla, daktiloda mantıksal sıralı grafem sınırlarını zaman anahtarına dönüştür ve mevcut layout geometrisinde maskele. RTL reveal yönünü ve ligatür davranışını açık seç. Proje taşınabilirliği önemliyse hesaplanan grafem ofsetleri ve layout/font sürüm bilgisini sakla, metin değişince yeniden hesapla. [E-4] [E-6] [E-7]

**Güven seviyesi** Yüksek.

**Kaynaklar** [E-4] [E-6] [E-7]

#### E kaynakları

- [E-1] Android `StaticLayout` ve Canvas metin yerleşimi. Erişim 3 Aralık 2026.
- [E-2] Android `HardwareBufferRenderer`, API 34. Erişim 3 Aralık 2026.
- [E-3] Android `HardwareBufferRenderer.RenderResult`, `getFence()`. Erişim 3 Aralık 2026. [HardwareBuffer API](https://developer.android.com/reference/android/hardware/HardwareBuffer)
- [E-4] Android `TextShaper` / `PositionedGlyphs`. Erişim 3 Aralık 2026. [PositionedGlyphs](https://developer.android.com/reference/android/graphics/text/PositionedGlyphs)
- [E-5] Viktor Chlumský, MSDF generator ve atlas generator, MIT. Erişim 3 Aralık 2026. [Atlas generator](https://github.com/Chlumsky/msdf-atlas-gen)
- [E-6] Android ICU `BreakIterator`. API 24+, erişim 3 Aralık 2026.
- [E-7] Unicode, UAX #29 *Unicode Text Segmentation*, extended grapheme clusters. Erişim 3 Aralık 2026.

[E-1]: https://developer.android.com/reference/android/text/StaticLayout
[E-2]: https://developer.android.com/reference/android/graphics/HardwareBufferRenderer
[E-3]: https://developer.android.com/reference/android/graphics/HardwareBufferRenderer.RenderResult
[E-4]: https://developer.android.com/reference/android/text/TextShaper
[E-5]: https://github.com/Chlumsky/msdfgen
[E-6]: https://developer.android.com/reference/android/icu/text/BreakIterator
[E-7]: https://www.unicode.org/reports/tr29/


## F. DCP kamera profili

### F1. Referans matematik ve işlem sırası

**Kısa cevap**

DCP önce kamera renk karakterizasyonu, ardından isteğe bağlı look ve render davranışı sağlar. İki aydınlatıcı **ters CCT** ile, üç aydınlatıcı SDK’de **ölçeklenmiş ters CCT ve tint** uzaklığıyla karışır. Referans işlem, kamera RGB → XYZ D50 → **lineer ProPhoto/RIMM** → HueSatMap → gain/pozlama → LookTable → ToneCurve → RGBTables → çıkış uzayı sırasını gösterir. [F-1]–[F-5]

**Ayrıntı**

1. **Kamera verisini hazırla.** RAW IFD doğrusal örneklerine ulaş, `LinearizationTable`, sensör `BlackLevel` / `WhiteLevel` ve uygun RAW opcode’larını işle. Bayer için demosaic ile kamera RGB üret. `DefaultBlackRender` ayrı bir render tercihi. `0 = Auto`, `1 = None` ile flare/shadow black-point varsayılanını belirler. Sensör black-level düzeltmesi her iki durumda kaynak geliştirmede kalır. [F-1] [F-4]
2. **Aydınlatıcı ve ağırlık.** `CalibrationIlluminant1/2/3` ve custom aydınlatıcı için `IlluminantData1/2/3` değerlerini çöz. İki aydınlatıcı için $m=1/T$ al. Uçlarda en yakın aydınlatıcı, arada $w_1=(m-m_2)/(m_1-m_2)$, $w_2=1-w_1$. `ColorMatrix`, varsa `ForwardMatrix`, `ReductionMatrix`, uyumlu `CameraCalibration` ve HueSatMap tabloları aynı aydınlatıcı ağırlıklarını izler. Üçlü profilde üç beyaz noktası ayrı, üç `ColorMatrix` gerekli. ForwardMatrix, ReductionMatrix ve HueSatMap aileleri ayrı ayrı ya üçlü tam set ya da eksik ailenin hiç olmaması kuralına uyar. [F-1] [F-2]
3. **Üçlü ağırlık.** `dng_temperature(xy)` ile her ışık ve seçili beyaz için sıcaklık/tint hesapla. SDK’nin `CalculateTripleIlluminantWeights` yolu $p=(\mathrm{tint}/200,\min(1500/T,1))$ ile çalışır. Her ışık için $u_i=1/(\|p-p_i\|^2+10^{-8})$. Normalize et, `SmoothStep` uygula, küçük katkıları $\operatorname{clamp}((u_i-0{,}02)/0{,}98,0,1)$ ile bastır ve tekrar normalize et. Son ağırlıklarla matris ve tablo düğümleri karışır. [F-1] [F-2] [F-3]
4. **Beyaz noktası çöz.** DNG `AsShotWhiteXY` doğrudan veriyorsa onu kullan. Kamera neutral’dan $M(xy)=AB\cdot CC(xy)\cdot CM(xy)$ kur. $AB$ diyagonal `AnalogBalance`. `CameraCalibrationSignature` ve `ProfileCalibrationSignature` uyuştuğunda uygun kamera kalibrasyonu, diğer durumda birim $CC$ kullan. Seçilen (xy) için $XYZ=\mathrm{inv}(M)\,n$ ve $xy=\mathrm{XYZtoXY}(XYZ)$ ile yinele. (n) kamera neutral’ı, kare olmayan matrislerde uygun pseudo-inverse. SDK `NeutralToXY` 30 tura kadar, $|\Delta x|+|\Delta y|<10^{-7}$ yakınsama ve son iki tahminin ortalamasıyla salınım fallback’i kullanıyor. CCT/tint, her (xy) tahmininden hesaplanır. [F-1]–[F-3]
5. **Camera RGB → PCS.** ForwardMatrix varsa $n_{ref}=(AB\cdot CC)^{-1}n$ ve $CameraToXYZ_{D50}=FM\cdot\operatorname{diag}(n_{ref})^{-1}\cdot(AB\cdot CC)^{-1}$. ForwardMatrix’in birim beyazı XYZ D50’a eşlenir. Üç kanalda forward matrisi yoksa önce $M^{-1}$, ardından seçili beyazdan D50’a lineer Bradford adaptasyonu. (n>3) için ReductionMatrix/pseudo-inverse kurallarını uygula. SDK beyaz/PCS matrislerini ayrıca normalize eder. Camera2 white balance gains ile aynı düzeltmeyi iki kez yapma. [F-1] [F-2] [F-3] [F-6]
6. **Hue/Sat düzeltmesi.** XYZ D50’dan ProPhoto primaries ile lineer RGB’ye. `ProfileHueSatMapDims` ve `Data1/2/3` ağırlıklandırılır, okunan Hue/Sat/Value düğümü hue shift (derece), saturation scale ve value scale üretir. `ProfileHueSatMapEncoding` varsayılan 0 lineer, 1 sRGB değer eğrisi. Standardın belirtilen HDR overrange davranışı F2’de. `dng_render` bir ara XYZ dönüşümü yapmadan sonraki adımları lineer ProPhoto koordinatında sürdürebilir. [F-1] [F-4] [F-5]
7. **Pozlama ve profile gain.** Nominal başlangıç pozlaması, kaynak `BaselineExposure` + DCP `BaselineExposureOffset` EV toplamı, saf kazanç olarak $2^{EV}$. `DefaultBlackRender` render sırasında siyah noktasına ilişkin tercih verir. SDK örnek pipeline’ında HueSatMap’ten sonra gain-map seçilir, sonra exposure ramp ve LookTable gelir. PGTM’nin giriş ağırlığına baseline kazancını katarak gain-map lookup sonucunu korur. Reference `dng_render` pozlama, shadow ve tone eğrisi etkileşimlerini içerir. DRT öncesi scene EV uygulaması ile o örnek renderin birebir davranışını ayrı doğrula. [F-1] [F-4]
8. **LookTable, ToneCurve, RGBTables.** `ProfileLookTableDims/Data` tek kreatif HSV tablosu. `ProfileLookTableEncoding` LookTable’ın bağımsız V eğrisidir. SDK’de LookTable exposure ramp sonrasında, `ProfileToneCurve` öncesinde. Eğri doğrusal giriş/çıkış düğümleriyle spline’a çevrilir. Referans `RefBaselineRGBTone` uç kanallara eğriyi uygular ve orta kanalı göreli konumuna göre eşler. Bağımsız üç kanal gamma’sı farklı sonuç verir. Varsa `RGBTables` tone sonrasında, son renk uzayı dönüşümünden önce çalışır. [F-1] [F-4] [F-5]

| İleri etiket | Sürüm, işlev ve sahada durum |
| --- | --- |
| `ProfileGainTableMap` **52525** | **DNG 1.6**. Raw IFD’de konum ve lineer parlaklığa bağlı ortak RGB kazancı. Apple kendi ProRAW render tarifinde kullanımını belgeliyor. |
| `ProfileGainTableMap2` **52544** | **DNG 1.7**. Genişletilmiş gain map, ek encoding/gamma seçenekleri. Öncelik seçilen Camera Profile IFD → IFD 0 → Raw IFD’de eski PGTM. Pozisyona ve ağırlıklı RGB/min/max girdisine göre kazanç. |
| `RGBTables` **52543** | **DNG 1.6**. RGB→RGB tabloları, semantic mask ile bölgesel uygulama ve bileştirme. Ürüne/preset’e göre etkisi değişir. Kasım 2026 çevresinde Adobe Community’de Lightroom Classic 15.6 / ACR 18.7’nin harici profilde `RGBTables` ve `ProfileGainTableMap2` etkisini uygulamadığına dair sonuçlu bir kullanıcı raporu var. Genel yaygınlık ve uygulama kapsamı **doğrulanmadı**. |

[F-1] [F-4] [F-7] [F-8]

**Ritimcraw için öneri**

Dosyayı profil kimliği, aydınlatıcılar, matrisler, kalibrasyon imzası ve ayrı görünüm etiketlerine ayrıştır. İlk milestone için matris/WB, 2 ve 3 aydınlatıcı, HueSatMap ve isteğe bağlı EV. LookTable/ToneCurve için açık profil görünümü seçeneği. Desteklenmeyen `RGBTables` / PGTM2 varsa hangi etiketin etkisinin eksik olduğunu kullanıcıya belirt. CCT uçları, nötrler, `Signature` uyuşmazlığı ve HDR profilleri için Adobe DNG SDK örnek renderin ara değerleriyle golden test yap. [F-1]–[F-5]

**Güven seviyesi** Yüksek spesifikasyon ve AOSP’ye aktarılan SDK 1.7.1 sırası için. Masaüstü ürünlerinin tüm etiketleri aynı biçimde uygulaması doğrulanmadı.

**Kaynaklar** [F-1] [F-2] [F-3] [F-4] [F-5] [F-6] [F-7] [F-8]

### F2. HSV araması veya RGB 3D LUT

**Kısa cevap**

Normatif DCP eşleşmesi için shader’da HSV tablosu araması. RGB 3D LUT, profili belirli aydınlatıcı, domain ve işlem sırasına bake eden performans optimizasyonu olarak kullanılabilir. [F-1] [F-3] [F-5]

**Ayrıntı**

- Hue çevrimseldir. Dereceyi normalize et ve $H$ bölme varsa indeks $H\cdot h$, son komşu ilk düğüm olur. Saturation/value için $S-1$, $V-1$ ölçeği ve uç düğüm clamp’i. Dosyadaki değer/hue/saturation saklama sırasını açık dönüştür. Texture sampling’de hücre merkezleri ve wrap ekseni ayrı ayarlanır. [F-1] [F-5]
- `ValueDivisions=1` iken H/S bilinear arama. V’ye göre indeks sabit, bulunan `ValueScale` etkisi kalır. 2D tabloda gamma kodlu V indeksi yoktur. Sıfır saturation ve nötr renk fixture’larını referansla karşılaştır. [F-1] [F-5]
- Encoding 1 bulunan 3D tabloda **V** için sRGB eğrisi uygula, onunla ara, `ValueScale`’i kodlu V’ye uygula ve ters eğriyle geri dön. RGB primaries ProPhoto kalır. DNG HDR profili ve birden çok V bölmesi için SDK, HSV’den önce RGB kanallarına overrange encode ve HSV’den sonra tersini uygular. SDR tablo clamp kuralı ve HDR 2D/3D davranışı ayrı test edilmeli. [F-1] [F-5]
- RGB bake, düz bir 0–1 grid ile HDR’nin daha yüksek değerlerini kapsamaz. Profil değişimi, WB/tint, look ile pozlama sırası ve gamut sınırı cache anahtarına girmeli. 33³ ve 65³ LUT’ları, direct HSV’ye karşı ColorChecker, koyu/doygun rampalar, hue seam ve uç beyaz noktalarında hata/maliyetle karşılaştır. [F-1] [F-4] [F-5]

**Ritimcraw için öneri**

SDK uyumlu direct HSV yolunu doğruluk referansı yap. CPU’da WB’ye göre düğüm değerlerini bir kez karıştır, aynı cache girdisini preview ve export’ta kullan. 3D LUT seçeneği eklenirse domain ve checksum projeye yazılsın. İki yöntem arasında aynı projede sessiz geçiş olmasın. [F-1] [F-5]

**Güven seviyesi** Yüksek.

**Kaynaklar** [F-1] [F-3] [F-4] [F-5]

### F3. Telefon RAW’ı ve DCP’yi birleştirme

**Kısa cevap**

Aynı fiziksel kamera ve çekim moduna ait geçerli DCP seçilince profilin renk matris ailesini kullan. RAW dosyanın sensör ölçüleri ve kamera neutral’ı kullanılmaya devam eder. Varsayılan scene-referred yol matris + HueSatMap, kreatif LookTable/ToneCurve ise ayrı bir görünüm seçeneği. [F-1] [F-6] [F-9]–[F-11]

**Ayrıntı**

Camera2’de `SENSOR_COLOR_TRANSFORM1/2` XYZ→referans kamera, `SENSOR_CALIBRATION_TRANSFORM1/2` referans→`gerçek sensör` ve `SENSOR_FORWARD_MATRIX1/2` beyaz dengeli referans kamera→XYZ D50. `SENSOR_NEUTRAL_COLOR_POINT` veya kaydedilen `AsShotNeutral`/WB, kaynak için seçili beyazı tanımlar. Özel DCP ile `ColorMatrix` ve `ForwardMatrix` bir kalibrasyon seti halinde değişir. Mevcut Camera2 dönüşümünün üzerine DCP matrisi zincirleme, renk dönüşümünü iki kez uygulamış olur. Kamera kalibrasyonunu yalnız imzalar uyumluysa birleştir. Bayer desen, crop, black/white, gain/noise ve lens düzeltmesi çekimin metadata’sıdır. [F-1] [F-6]

DCamProf (GPL-3.0) ColorChecker ölçüsü, aydınlatıcı spektrumu/beyazı ve lens-sensör eşleşmesiyle profil üretebilir. DNG Profile Editor Adobe’nin eski ayrı aracı. dcpTool (GPLv2) DCP↔XML ve inceleme için açık kaynak bir araç. RawTherapee, DCP’nin ToneCurve/LookTable/EV öğelerini ayrı kontrol eder ve otomatik eşlenen bazı profiller sunar. Adobe’nin kamera listesinde Xiaomi 15 Ultra ve 17 Ultra’nın fiziksel kameraları için DNG desteği var. Hazır profiller için RAW editörünün paketlediği DCP’lere ve kurulu Adobe Camera Raw/DNG Converter’ın kullanıcı veya sistem `CameraProfiles` klasörlerine bakılabilir. Bu lenslerin bağımsız DCP varlığı ve bir stok DNG profilinin MotionCam moduyla uyumu ayrı doğrulama gerektirir. Xiaomi 15 Ultra’nın 1×/3×/4×, remosaic veya DCG modlarına ait genel, lisansı doğrulanmış DCP koleksiyonu bulunamadı. [F-7] [F-9]–[F-11]

**Ritimcraw için öneri**

Fiziksel kamera ID’si, model, lens ve modla eşleme yap. Aynı telefonun farklı lensleri için ColorChecker çekimi ve ayrı profiller oluştur. Gündüz ve A ışığıyla çift aydınlatıcı iyi başlangıç. Profil look’unu seçen kullanıcıya LookTable ve ToneCurve’ün film emülasyonu/DRT ile nasıl birleştiğini görünür kıl. Scene-linear değeri tahmin eden teknik profil kullanırken kreatif kontrastı proje grade/DRT’de tut. [F-1] [F-6] [F-9]–[F-11]

**Güven seviyesi** Yüksek entegrasyon için. Belirli telefon ve çekim modları için hazır profil bulunabilirliği düşük güvenli.

**Kaynaklar** [F-1] [F-6] [F-7] [F-9] [F-10] [F-11]

#### F kaynakları

- [F-1] Adobe *Digital Negative (DNG) Specification* **1.7.1.0**, Eylül 2023, s. 62–65, 71–76, 86–88 ve 99–104. [ISO 12234-4:2026 standard kaydı](https://www.iso.org/standard/86123.html)
- [F-2] AOSP’ye aktarılan Adobe DNG SDK **1.7.1** değişikliği, `dng_color_spec.cpp`, `dng_camera_profile.cpp`, `CalculateTripleIlluminantWeights`. 2025 commit’i.
- [F-3] AOSP Adobe SDK `dng_color_spec.cpp`, neutral→xy, Bradford ve forward-matrix yolu. Erişim 3 Aralık 2026.
- [F-4] AOSP Adobe SDK **1.7.1** `dng_render.cpp`, referans render sırası ve PGTM önceliği. 2025 commit’i.
- [F-5] AOSP Adobe SDK **1.7.1** `dng_reference.cpp`, `RefBaselineHueSatMap` ve `RefBaselineRGBTone`. 2025 commit’i.
- [F-6] Android Camera2 `CameraCharacteristics`, sensör transform anahtarları. Erişim 3 Aralık 2026.
- [F-7] Adobe DNG kaynak sayfası, **SDK 1.7.1 Build 2802**, 10 Kasım 2026. [Apple WWDC21, ProRAW render etiketleri ve ProfileGainTableMap](https://developer.apple.com/videos/play/wwdc2021/10160/)
- [F-8] Adobe Community, Lightroom Classic 15.6 / Camera Raw 18.7 kullanıcı raporu. 2026, erişim 3 Aralık 2026.
- [F-9] DCamProf kamera karakterizasyonu. Erişim 3 Aralık 2026. [Kaynak depo, GPL-3.0](https://github.com/Beep6581/dcamprof) · [dcpTool](https://sourceforge.net/projects/dcptool/)
- [F-10] RawPedia, DCP ve renk yönetimi seçenekleri. Erişim 3 Aralık 2026.
- [F-11] Adobe Camera Raw desteklenen kameralar. 2026, erişim 3 Aralık 2026.

[F-1]: https://helpx.adobe.com/content/dam/help/en/camera-raw/digital-negative/jcr_content/root/content/flex/items/position/position-par/download_section_733958301/download-1/DNG_Spec_1_7_1_0.pdf
[F-2]: https://android.googlesource.com/platform/external/dng_sdk/+/de700ad461e35af50b28b861943a0b0753b10929%5E!/
[F-3]: https://android.googlesource.com/platform/external/dng_sdk/+/master/source/dng_color_spec.cpp
[F-4]: https://android.googlesource.com/platform/external/dng_sdk/+/de700ad461e35af50b28b861943a0b0753b10929/source/dng_render.cpp
[F-5]: https://android.googlesource.com/platform/external/dng_sdk/+/de700ad461e35af50b28b861943a0b0753b10929/source/dng_reference.cpp
[F-6]: https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics
[F-7]: https://www.adobe.com/support/downloads/dng/dng_sdk.html
[F-8]: https://community.adobe.com/bug-reports-674/p-lightroom-classic-15-6-camera-raw-18-7-ignore-rgbtables-and-profilegaintablemap2-in-camera-profiles-1651808
[F-9]: https://rawtherapee.com/mirror/dcamprof/camera-profiling.html
[F-10]: https://rawpedia.pixls.us/color_management/
[F-11]: https://helpx.adobe.com/camera-raw/desktop/dng-and-file-formats/camera-raw-plug-supported-cameras.html

## G. DNG ve CinemaDNG dizisi

### G1. Sıkıştırma, kaynaklar ve decoder

**Kısa cevap**

İlk kapsam **uncompressed + lossless JPEG**, CFA ve LinearRaw, hem tile hem strip. Lossy JPEG ve JPEG XL ayrı destek düzeyleri olmalı. Her sıkıştırma için hedef Android ARM64 telefonlarda eşdeğer 4K decode ms/kare ölçümü **doğrulanmadı**. [G-1]–[G-8]

**Ayrıntı**

| Veri | Görüldüğü kaynak | Android ARM64 decoder adayı | 4K süre / sınır |
| --- | --- | --- | --- |
| `Compression=1` | MotionCam’in Uncompressed DNG export’u, kamera/çevirici çıktıları. 8–16 bit paketli/16-bit container örneklerini ayır. | LibRaw, RawSpeed veya mevcut TIFF/RAW okuma katmanı. | Sıkıştırma açma yok. Strip/tile okuma ve bit açma ölçülür. UHD 16-bit için örneğin fiilî 500 MB/s okuma ≈33,2 ms/kare salt I/O. |
| `Compression=7` lossless Huffman JPEG (LJ92) | MotionCam’in lossless modu, eski Blackmagic CinemaDNG iş akışları. Ürün preset’inin tam bitstream’i örnek dosyada `Compression` ve JPEG SOF ile teyit edilir. | LibRaw, RawSpeed, Adobe DNG SDK referansı. libjpeg-turbo 3.x lossless JPEG ayrıca aday, DNG tile geometrisi ve predictor uyumu fixture ister. | Yayımlanmış karşılaştırılabilir Android 4K süre doğrulanmadı. |
| `Compression=34892` lossy JPEG | DNG 1.4+ lossy DNG dönüştürücü yolu. Eski Blackmagic URSA Mini Pro, lossless yanında RAW 3:1/4:1 seçenekleri veriyor. O preset’lerin dosya içi tag değerlerini örnekle doğrula. SIGMA fp L farklı bit derinlikli CinemaDNG kaydediyor. | LibRaw/RawSpeed, libjpeg ile derlendiğinde. Spec’in LinearRaw/PhotometricMask, depolanan örnek derinliği ve lineerleştirme kuralları kontrol edilir. | Android 4K süre doğrulanmadı. |
| `Compression=52546` JPEG XL | DNG 1.7+ dönüştürücüleri ve bazı ProRAW tek kare çıktıları. JXL kullanan yaygın CinemaDNG çekim modu doğrulanmadı. | DNG SDK 1.7/1.7.1 + libjxl, veya LibRaw’un `USE_DNGSDK` entegrasyonu. libjxl tek başına TIFF, RAW metadata ve tüm tile düzenini ayrıştırmaz. | Android 4K kare başı süre doğrulanmadı. |
| `Compression=8` Deflate | Float/ileri DNG ve mask/depth gibi IFD’ler. | LibRaw + zlib veya DNG SDK. | 4K süre doğrulanmadı. |

[G-1]–[G-8]

LJ92’de JPEG akışının SOF boyutu ve bileşen sayısı strip/tile geometrisinden farklı olabilir. Toplam örnek sayısı tutmalı ve renk fazı korunmalı. Adobe 1.7.1.0, JPEG XL için 8–16 bit tamsayı ve 16-bit float, destekli `PhotometricInterpretation` ve tek/üç düzlem şartlarını tarif ediyor. Her karenin IFD ofset ve byte-count sınırlarını doğrula, edge tile padding’i crop’la ve RAW IFD’yi preview JPEG’den ayır. Legacy lossless JPEG dosyalarında DNG backward version ve 16-bit legacy uyum notları önemli. [G-1] [G-2] [G-3]

**Ritimcraw için öneri**

Önce örnek koleksiyonla MotionCam uncompressed/lossless, SIGMA fp L ve eski Blackmagic klipleri doğrula. Zamanı üç aşamada ayır: open/read, sıkıştırma ve bit açma, GPU develop. 24/30/60 fps kare bütçeleri sırasıyla 41,67/33,33/16,67 ms. DNG decoder benchmark’ını 4K gerçek örnek, dosya yapısı, sıkıştırma oranı, çekirdek sayısı ve soğuk/sıcak ölçümle kaydet. ProRAW LinearRaw/JXL ve lossy varyant kapsamı ayrı açılabilir. [G-1]–[G-8]

**Güven seviyesi** Yüksek biçim ve decoder seçenekleri için. Cihaz süresi düşük güvenli.

**Kaynaklar** [G-1] [G-2] [G-3] [G-4] [G-5] [G-6] [G-7] [G-8]

### G2. Dizi sırası, timecode ve WAV

**Kısa cevap**

Numaralı DNG’leri bir klip olarak indeksle. Varsa `TimeCodes`, `FrameRate` ve `ReelName` ile doğrula. WAV için BWF `bext.TimeReference` ve aynı saat tabanı varsa tam eşleme yapılabilir. Sesin dosya adı, senkronu tek başına kurmaz. [G-9] [G-10] [G-11]

**Ayrıntı**

| Metadata | Anlamı ve kullanım |
| --- | --- |
| `TimeCodes` **51043 / 0xC763** | IFD0, 8 baytlık SMPTE timecode kayıtları dizisi. BCD saat/dakika/saniye/kare, drop-frame ve gerekirse high-frame-rate bayraklarını uygun timecode tabanıyla çöz. Birden çok kayıt varsa seçilen zaman kaynağını sakla. |
| `FrameRate` **51044 / 0xC764** | IFD0, signed rational TIFF alanı. FPS için pozitif geçerli kesir iste, ör. 24000/1001. Drop-frame numaralandırmasını timecode bitinden ayrı yorumla. |
| `ReelName` **51081 / 0xC789** | İsteğe bağlı dizi/reel adı. Kaynak URI ve klip grubu ile birlikte kimlik sinyali olarak kullan. |
| BWF `bext.TimeReference` | Sample rate üzerinden, gece yarısından ilk sample’a 64-bit örnek sayısı. Aynı gün ve timecode clock doğrulandığında $t_{audio}=TimeReference/F_s$. BWF olmayan WAV için doğrulanmış kullanıcı offset’i veya aynı klibin üretici eşleme kuralları. |

[G-9] [G-10] [G-11]

Klasör adı, ortak dosya öneki ve artan kare numarası pratik indeksleme sinyalleridir. Doğal sayısal sırala, karışık reel/çözünürlük veya tekrarları ayrı göster. Geçerli timecode ve file index arasında çelişki olduğunda saklanan metadata’yı ve tercih edilen temeli göster. Aynı saat alanında ses offset’i, ses başlangıç saniyesi eksi ilk görüntü timecode saniyesidir. Nominal timecode rate, gerçek fps ve drop-frame dönüşümü birlikte gerekir. 24 saat rollover ve değişen day metadata’sını ele al. Frame numarası atlıyorsa ortadaki slotu korumak bir editör davranışı kararıdır. Kullanıcıya kayıp kare, trim ve yeniden numaralandırma ayrı gösterilir. Adobe’nin 1.1.0.0 özgün PDF bağlantısından tam dosya adı zorunlulukları doğrulanmadı. [G-9]–[G-11]

**Ritimcraw için öneri**

Klasör import’unda baş/son ve örnek kare metadata’sını oku, isteğe bağlı tam doğrulama arka planda devam etsin. Çakışma/boşlukları indeksle. Varsayılan gap davranışını zaman koruyan explicit missing-frame slot olarak kaydet, hold/black gibi render davranışını timeline ile birlikte sürümle. BWF yoksa aynı stem + süre sadece eşleme önerisi, başlangıç offset’i oynatmada doğrulanabilir olmalı. [G-9]–[G-11]

**Güven seviyesi** Orta. Tag ve BWF anlamları doğrulandı. Eski CinemaDNG PDF’sinin dosya adı ve paketleme ayrıntıları açık.

**Kaynaklar** [G-9] [G-10] [G-11]

### G3. SAF ile 10.000+ dosya ve sürekli throughput

**Kısa cevap**

`ACTION_OPEN_DOCUMENT_TREE` ile klasör izni al. `DocumentsContract.buildChildDocumentsUriUsingTree()` ve tek projeksiyonlu `ContentResolver.query()` ile indeksle. `ParcelFileDescriptor` üzerinden native okuma ve sınırlı prefetch kullan. 4K60 sıkıştırmasız 16-bit Bayer için ≈**995 MB/s payload** gerekir. [G-12]–[G-16]

**Ayrıntı**

- İzni `takePersistableUriPermission()` ile kalıcı al. Sorgu projection’ı `COLUMN_DOCUMENT_ID`, `COLUMN_DISPLAY_NAME`, `COLUMN_MIME_TYPE`, gerekliyse `COLUMN_SIZE` / `COLUMN_LAST_MODIFIED`. URI’yi `buildDocumentUriUsingTree()` ile oluştur. Her dosyada `DocumentFile.getName()`, `exists()` veya ayrı metadata sorgusu Binder maliyetini katlayabilir. Cursor pencereleme sağlar. `QUERY_ARG_LIMIT`/offset provider’ın desteklediği ve uyguladığını bildirdiği ölçüde opsiyonel. Genel SAF pagination taahhüdü doğrulanmadı. [G-12] [G-13] [G-15]
- `openFileDescriptor(uri,"r")` → JNI’ye kontrollü FD → `pread`/seekable stream. FD sahipliğini dup/detach politikasına göre kapat. Provider pipe/socket verebilir. Seek gerektiren TIFF için non-seekable girdiyi sınırlı yerel cache’e al. Content URI’den gerçek path üretmeye çalışma. `MANAGE_EXTERNAL_STORAGE` geniş bir özel izin, seçilen klasör erişimi için gerekmiyor. [G-12]–[G-14]
- Klasör listelemesi, açma/kapatma, sıkıştırma açma ve GPU birbirinden farklı darboğazlar. Notebookcheck AndroBench 256 KB sıralı okumada Xiaomi 17 Ultra **3.988 MB/s**, Xiaomi 15 Ultra **4.110 MB/s** ölçmüş. Ayrı DNG dosyaları ve SAF provider ile aynı hız doğrulanmadı. Soğuk cache ve harici USB/cloud provider ayrıca ölçülmeli. [G-13] [G-16]

| UHD Bayer veri düzeni | MB/kare | 24 fps | 30 fps | 60 fps |
| --- | ---: | ---: | ---: | ---: |
| 12-bit packed, 1 örnek/piksel | 12,44 | 299 MB/s | 373 MB/s | 746 MB/s |
| 16-bit kap, 1 örnek/piksel | 16,59 | 398 MB/s | 498 MB/s | 995 MB/s |
| Ortalama 6 MB sıkıştırılmış dosya, örnek senaryo | 6,00 | 144 MB/s | 180 MB/s | 360 MB/s |

Hesap ses, TIFF metadata/thumbnail, dosya açma ve decode’u hariç tutar. Bir tüketici en az 1 kare bütçesi hızla ilerlemeli. Ardışık ön okuma bir ya da birkaç kareyi gizleyebilir, sürdürülen throughput eksikliğini kapatamaz. [G-1] [G-12] [G-13]

**Ritimcraw için öneri**

Tek, iptal edilebilir indeksleme ve zaman sırasına göre sınırlı prefetch. 10.000 dosyada index ilk sonuç/tamamlanma, open p95, MB/s, decode p95 ve art arda playback drop sayısını ölç. İç depolama, USB SSD ve cloud provider ayrı profil. Disk veya decoder frame bütçesini aşınca uygulama cache’ine zamanlı aktarım seçeneği yararlı. [G-12]–[G-16]

**Güven seviyesi** Yüksek API ve payload hesabı için. Cihaza özgü SAF throughput’u doğrulanmadı.

**Kaynaklar** [G-12] [G-13] [G-14] [G-15] [G-16]

#### G kaynakları

- [G-1] Adobe DNG **1.7.1.0**, Eylül 2023, *Compression* ve *Compatibility Issues* bölümleri.
- [G-2] RawSpeed `DngDecoder.cpp`, sıkıştırma switch’i ve tile/strip parsing. Erişim 3 Aralık 2026.
- [G-3] LibRaw, Adobe DNG SDK entegrasyon notları ve 1.7/1.7.1 JPEG XL. Erişim 3 Aralık 2026. [Apple ProRAW/JPEG XL doğrulaması, LibRaw #716, 2025](https://github.com/LibRaw/LibRaw/issues/716)
- [G-4] MotionCam kullanıcı kılavuzu, *Export DNG*, 27 Kasım 2025.
- [G-5] SIGMA fp L kullanıcı kılavuzu, CinemaDNG kayıt ve bit derinliği, 2023.
- [G-6] Blackmagic URSA Mini Pro teknik özellikleri, eski CinemaDNG RAW lossless/3:1/4:1. 2017.
- [G-7] Adobe DNG Converter CLI specification, 16.0+, `-lossy` ve `-jxl`. Erişim 3 Aralık 2026.
- [G-8] libjpeg-turbo, 3.x lossless JPEG desteği ve bit derinlikleri. Erişim 3 Aralık 2026.
- [G-9] AgID, CinemaDNG biçimi ve **Adobe CinemaDNG Image Data Format Specification 1.1.0.0** (2011) referansı. 2020. [ExifTool CinemaDNG tag dizini, erişim 3 Aralık 2026](https://exiftool.org/TagNames/EXIF.html)
- [G-10] DNG Rust crate, CinemaDNG 1.1 kaynaklı TimeCodes / FrameRate / ReelName tag açıklamaları. Erişim 3 Aralık 2026.
- [G-11] EBU Tech 3285 v2, BWF `bext` ve TimeReference. Mayıs 2011.
- [G-12] Android SAF rehberi. Erişim 3 Aralık 2026. [DocumentsContract](https://developer.android.com/reference/android/provider/DocumentsContract) · [DocumentsProvider](https://developer.android.com/reference/android/provider/DocumentsProvider)
- [G-13] Android `ContentResolver`, projection, query arguments ve FD modu. Erişim 3 Aralık 2026.
- [G-14] Android, *Manage all files on a storage device*. Erişim 3 Aralık 2026.
- [G-15] Stack Overflow, `DocumentFile` vs `DocumentsContract` toplu sorgu deneyimleri. Erişim 3 Aralık 2026.
- [G-16] Notebookcheck Xiaomi 17 Ultra ve 15 Ultra, AndroBench 256 KB sıralı okuma tablosu. 2026.

[G-1]: https://helpx.adobe.com/content/dam/help/en/camera-raw/digital-negative/jcr_content/root/content/flex/items/position/position-par/download_section_733958301/download-1/DNG_Spec_1_7_1_0.pdf
[G-2]: https://github.com/darktable-org/rawspeed/blob/develop/src/librawspeed/decoders/DngDecoder.cpp
[G-3]: https://github.com/LibRaw/LibRaw/blob/master/README.DNGSDK.txt
[G-4]: https://f005.backblazeb2.com/file/MotionCam-Public/Manual/27-11-25/FULL%20USER%20GUIDE%20for%20MotionCam%20%2827-11-25%29.pdf#page=101
[G-5]: https://sigmauk.com/wp-content/uploads/2023/10/SIGMA-fp-L-User-Manual.pdf#page=75
[G-6]: https://store.professionalshow.com/DownloadManual/IM182738.PDF#page=6
[G-7]: https://community.adobe.com/havfw69955/attachments/havfw69955/camera-raw/23452/1/DNG%20Converter%20Command%20Line.pdf
[G-8]: https://libjpeg-turbo.org/About/Sponsors
[G-9]: https://www.agid.gov.it/sites/agid/files/2024-06/allegato_2_formati_di_file_e_riversamento.pdf#page=127
[G-10]: https://docs.rs/dng/latest/src/dng/opt/rustwide/target/x86_64-unknown-linux-gnu/debug/build/dng-de66632fbd158ce5/out/ifd_data.rs.html
[G-11]: https://tech.ebu.ch/docs/tech/tech3285.pdf
[G-12]: https://developer.android.com/guide/topics/providers/document-provider
[G-13]: https://developer.android.com/reference/android/content/ContentResolver
[G-14]: https://developer.android.com/training/data-storage/manage-all-files
[G-15]: https://stackoverflow.com/questions/42186820/why-is-documentfile-so-slow-and-what-should-i-use-instead/66296597
[G-16]: https://www.notebookcheck.com/Test-Xiaomi-17-Ultra-Bestes-Gesamtpaket-im-Smartphone-Bereich-trifft-auf-Leica-APO-Zoom.1200678.0.html


## H. Makine öğrenmesiyle gürültü azaltma

### H1. LiteRT, GPU/NPU ve GL interop

**Kısa cevap**

Google LiteRT’nin doğrulanan stable etiketi **2.4.1**, 28 Kasım 2026. Yeni native entegrasyonda `litert::CompiledModel` ve `TensorBuffer` kullan. OpenGL buffer, GL texture ve AHardwareBuffer wrapping API’leri var. Sıfır CPU kopyası, modelin giriş/çıkış layout’u ile seçilen arka ucun desteklediği gerçek buffer tiplerine bağlı. [H-1]–[H-5]

**Ayrıntı**

| Yol | 2026 durumu |
| --- | --- |
| Standalone `CompiledModel` | CPU/GPU ve vendor NPU için AOT veya cihazda derleme yolları. Mevcut C++/JNI sürecine sürümü sabit AAR ve aynı sürüm SDK/binary ile bağlanabilir. `Interpreter` eski TFLite model yolunu taşır. |
| GPU | Android GPU derleyicisi/delegate ve cihazda desteklenen operatörler. Unsupported op bölünmesi CPU fallback ve copy yaratabilir. Play services `CompiledModel` tüketim sayfası CPU/GPU’yu listeler. NPU için standalone vendor yolunu değerlendir. |
| Qualcomm QNN/HTP | Google’ın listesinde **SM8650 8 Gen 3**, **SM8750 8 Elite**, **SM8850 8 Elite Gen 5**. AOT/JIT, operatör ve veri tipi desteği build/runtime’a bağlı. |
| MediaTek NeuroPilot | Google’ın listesinde **Dimensity 9400 MT6991** ve **9500 MT6990** dahil. Vendor compiler/dispatch ve driver uyumunu doğrula. |
| Samsung / Tensor | Exynos AI LiteCore ayrı vendor yolu. Google Tensor, LiteRT genel belgelerinde sayılıyor. G4/G5 üzerinde Ritimcraw’ın RAW modeli ve third-party derleme/dispatch erişimi cihaz bazında doğrulanmadı. |
| NNAPI | Android **15 / API 35** itibarıyla deprecated. Android 14’te mevcut ve daha yeni sürümlerde cihazın eski API davranışı mümkün. Yeni NPU entegrasyonunu vendor `CompiledModel` veya GPU üzerine kur. |

[H-1] [H-3]–[H-9]

1. Giriş ve çıkış için derlenen modelin buffer requirements’ını, destekli türlerini, byte size, layout, offset ve stride’ı sorgula. `TensorBuffer::CreateFromGlBuffer` GL id/target/size/offset, `CreateFromGlTexture` id/target/format/size/layer, `CreateFromAhwb` buffer + offset sarmalar. API’nin mevcut olması her RGBA16F texture’ın tensörle aynı fiziksel yerleşimde kabul edileceğini garanti etmez. [H-2] [H-3]
2. Uyumlu arka uç için mevcut EGL display/context’i `Environment` seçenekleriyle geçir. `RunAsync`, input `Event` ve output event/fence ile GL yazmasının bittiğini ve inference sonucunun örneklenebilir olduğunu eşle. AHB’den GL storage buffer görünümü gibi interop’lar kullanım bayrakları ve uzantılara bağlı. OES decode görüntüsünü doğrudan dense tensor gibi bağlama. GPU pack pass ile NHWC/NCHW ve modelin ölçeğine dönüştürmek gerekebilir. [H-2] [H-3]
3. NPU’da AHWB uyumlu olunca GPU→NPU CPU staging’siz olabilir. Model iç kopyaları, GPU pack ve format dönüşümü yine ölçülür. GPU delegate başarısız veya bölünmüşse aynı modelin CPU yolu kalite kontrolü için kalır. Kullanıcıya seçilen backend ve sağlanan hız gösterilebilir. [H-2]–[H-7]

**Ritimcraw için öneri**

İlk prototipi tek FP16/RGB patch, GPU `CompiledModel` ve GLES compute ile SSBO pack üzerinden kur. AHB/NPU’yu ikinci adım yap. 2.4.1 paketini ve vendor plugin’i birlikte pinle. ROM/build, GPU/ANGLE, model versiyonu, precision, delegated op sayısı ve CPU readback olup olmadığını logla. Bir inference süresi ile uçtan uca GL→model→GL süresini ayrı ölç. [H-1]–[H-9]

**Güven seviyesi** Yüksek API ve vendor listeleri için. G4/G5 ve hedef modelin bütün arka uçlardaki sıfır kopya davranışı doğrulanmadı.

**Kaynaklar** [H-1] [H-2] [H-3] [H-4] [H-5] [H-6] [H-7] [H-8] [H-9]

### H2. Model lisansları ve gerçek ölçümler

**Kısa cevap**

Ticari prototip için en açık hazır örnek, Qualcomm’un **DnCNN** model kartında lisanslanan paketi. RGB still için **NAFNet SIDD width32** aday. Gerçek RAW video için yayımlanmış hızlar var, ancak en hızlı kamera uygulamalarında kullanılan ağırlıkların ticari yeniden dağıtımı doğrulanmadı. [H-10]–[H-18]

**Ayrıntı**

| Model ve girdi | Parametre / lisans kanıtı | Yayımlanan hız ve kapsam |
| --- | --- | --- |
| Qualcomm DnCNN, normalized gri / sentetik Gaussian σ=25 | **555K**. Qualcomm model kartı ve ağırlık lisansı MIT olarak etiketli, özgün eğitilmiş model için KAIR lisansına atıf var. Exact paket ve bildirimleri sabitle. | **256×256** TFLite w8a8 NPU, 8 Elite Gen 5 for Galaxy **0,772 ms**, 8 Elite for Galaxy **1,174 ms**. Float **3,075 / 4,074 ms**. 4K still ve 1080p video aynı sürüm için doğrulanmadı. |
| FFDNet, normalized RGB veya gri + noise level map | Renk modeli yaklaşık **0,852 M**, gri mimari yaklaşık **0,485 M**. Orijinal FFDNet deposunda ağırlık dağıtım izni doğrulanmadı. İzinli bir implementasyon ve kendi/açıkça lisanslanan checkpoint seç. | Hedef Android’de 1080p video ve 4K still ölçümü doğrulanmadı. |
| NAFNet SIDD width32, işlenmiş RGB [0,1] | **≈17,1 M**. Upstream kodu MIT, BasicSR bildirimleri var. `litert-community` dönüşüm kartında MIT etiketi ve kökeni var. Paketlenecek gerçek checkpoint için lisans zincirini kayda al. “NAFNet-tiny” tek standart mimari değil. | Galaxy S26 (QNN kullanılan varyant), LiteRT 2.2.0, **256×256** patch, **37,3 ms GPU / 26,3 ms QNN NPU p50** (26 Ağustos 2026). 4K RAW için ayrı bir eğitilmiş NAFNet ölçümü aşağıda. Aynı SIDD checkpoint’iyle full 1080p/4K ölçümü doğrulanmadı. |
| Restormer width48, gerçek/ sentetik görüntü denoise, işlenmiş RGB | Standart şekil **≈26,13 M**. Repo MIT. “Restormer-lite” için ortak bir checkpoint/parametre sayısı yok. İndirilebilir her ağırlığın kullanım koşulu ayrıca doğrulanmalı. | 4K still ve 1080p video için istenen Android arka uçlarında doğrulanmadı. Tam model önizleme için zayıf ilk aday. |
| RAW EMVD, RViDeNet, SplitterNet ve CVPR 2026 Model BRQ | Bayer/packed RAW ve temporal durum. Çalışmaların hepsi için dağıtılabilir ticari ağırlık ve aynı parametre sayısı doğrulanmadı. | 4K RAW video çalışmasında EMVD **60 ms**, RViDeNet **100 ms**, RAW framewise NAFNet **375 ms**, SplitterNet **17 ms**. Aynı çalışmanın **Model BRQ 12,91 ms**. Ölçüm kapsamları aşağıda. |

[H-10]–[H-17]

CVPR 2026 ölçümü Galaxy S25 Plus / Snapdragon 8 Elite üzerinde Qualcomm Hexagon yoluna ait. Gerçek zamanlı modeller mobil ISP hattında, ağır karşılaştırmalar bağımsız yürütücüde ölçülmüş. BRQ INT16 optimizasyonlu. Bu sürelerden Ritimcraw’da MediaCodec/GL/tile/renk maliyeti çıkarılamaz. Kasım 2026 Mobile AI challenge’de **1920×1088 fotoğraf** denoise için TLG modeli 194 KB ve **28 ms Adreno 840, 50,7 ms Mali-G1 Ultra GPU** olarak ölçülmüş. Bu tablo tek kare benchmark’ı sağlıyor. Video tutarlılığı ve ağırlık lisansı ayrıca doğrulanmalı. [H-16] [H-17]

**Ritimcraw için öneri**

DnCNN’i zero-copy ve küçük ROI doğrulama modeli olarak kullan. Gri Gaussian modeli video renklendirme için ürün varsayılanı yapma. Gerçek telefon RAW’ı için kendi Bayer/lineer training fixture’larıyla daha küçük, noise-level koşullu ağ düşün. İlk ürün yolunda lineer RGB’de yumuşak bir residual RGB finishing modeli ve açıkça lisanslanmış checkpoint. 4K tile halo/overlap, GPU/NPU kopyası ve peak bellek dahil p95 süreyi ölç. [H-10]–[H-18]

**Güven seviyesi** Orta. Belirli cihaz/shape ölçümleri doğrulandı. Tam kareye ölçekleme ve ticari RAW ağırlıkları açık.

**Kaynaklar** [H-10] [H-11] [H-12] [H-13] [H-14] [H-15] [H-16] [H-17] [H-18]

### H3. Temporal tutarlılık ve nicemleme

**Kısa cevap**

Var olan temporal NR’yi zamansal tutarlılığın ana kaynağı olarak koru. İlk ML ürünü, o zincirin çıktısı üzerinde eğitilmiş **hafif residual spatial** adım olsun. RAW öncesi ML, ayrı Bayer/noise modeline ve zaman tutarlılığı kanıtına ihtiyaç duyar. [H-16] [H-18] [H-19]

**Ayrıntı**

- Tek kare çalışan model küçük noise değişimlerini farklı yapı olarak yorumlayabilir. Sabit çekimde parlaklık/renk titreşimi ve doku kaynaması ölç. Sahneden bağımsız noise profili, hareket telafili temporal tutarlılık kaybı, komşu kare conditioning, recurrent state ve occlusion confidence yaygın yöntemler. State seek, clip cut, reverse ve exposure jump’ta tutarlı resetlenmeli. [H-16] [H-18]
- Bayer için siyah seviye/white normalization → shot/read-noise-aware denoise → demosaic mantıklı. Kırpılan highlights, DCG gain değişimi, CFA düzeni ve lens profili korunmalı. sRGB modeli lineer HDR/RAW örneklerine uygulama. RAW modelinde kısa video pencere, aynı noise modeli ve geçerli hareket maskesi kullan. [H-16] [H-19]
- FP16 ağırlık/aktivasyon iyi başlangıç, giriş normalizasyonu ve birikimi mümkünse FP32. 0–1 tek aralıklı 8-bit nicemleme yaklaşık 1/255 adımlı, ideal 12-bit tam ölçek üzerinde ≈16 RAW kodu. Koyu bölgelerde farkları silebilir. INT8 ağırlıklı ve daha yüksek duyarlıklı aktivasyon, katman başına kalibrasyon/QAT, residual ve per-tensor/per-channel tasarım farklı seçenekler. CVPR 2026 RAW örneği yüksek duyarlıklı INT16 kullanıyor. [H-3] [H-16] [H-19]

**Ritimcraw için öneri**

ML model sürümünü, girdi normalizasyonunu, temporal pencereyi ve strength değerini projeye bağla. Preview ve export aynı backend hassasiyeti ve tile stratejisini paylaşsın veya toleransı sayısal doğrulansın. RAW gölgede bias, banding, renk kayması, dcg tavanı, temporal fark ve ghosting için FP32 referansla test et. Video için metrikleri statik ve hareketli bölgelerde ayrı raporla. [H-16] [H-18] [H-19]

**Güven seviyesi** Yüksek yerleştirme ve kalite riskleri için, Orta seçilecek modelin görüntü kalitesi için.

**Kaynaklar** [H-3] [H-16] [H-18] [H-19]

#### H kaynakları

- [H-1] Google AI Edge LiteRT **2.4.1**, 28 Kasım 2026, ve 2.4.0 native prebuilt notları.
- [H-2] LiteRT `TensorBuffer` C++ API. Erişim 3 Aralık 2026.
- [H-3] LiteRT `CompiledModel` C++ ve buffer/fence rehberi. Erişim 3 Aralık 2026. [NPU zero-copy rehberi](https://developers.google.com/edge/litert/next/npu)
- [H-4] Google Edge LiteRT Android ve Play services `CompiledModel`. 2026. [Android sayfası](https://developers.google.com/edge/litert/android)
- [H-5] Qualcomm QNN LiteRT plugin ve desteklenen SoC’ler. Erişim 3 Aralık 2026.
- [H-6] MediaTek NeuroPilot LiteRT plugin. Erişim 3 Aralık 2026.
- [H-7] Samsung Exynos AI LiteCore LiteRT plugin. Erişim 3 Aralık 2026.
- [H-8] Google, *On-device Inference with LiteRT*, vendor/operatör kapsamı. Erişim 3 Aralık 2026.
- [H-9] Android, NNAPI migration ve Android 15 deprecation. Erişim 3 Aralık 2026.
- [H-10] Qualcomm DnCNN model kartı ve performans, 256×256. Erişim 3 Aralık 2026. [Model lisansı](https://huggingface.co/qualcomm/DnCNN/blob/main/LICENSE) · [KAIR lisansı](https://github.com/cszn/KAIR/blob/master/LICENSE)
- [H-11] Zhang vd., FFDNet, TIP 2018, upstream kaynak. [IPOL mimari analizi, 2022](https://www.ipol.im/pub/art/2019/231/revisions/2022-01-01/article.pdf)
- [H-12] FFDNet parametre tablosu, *Adjustable Complexity Transformer Architecture for Image Denoising*. 2026.
- [H-13] Megvii NAFNet kaynak ve lisans. ECCV 2022. [SIDD veri seti](https://abdokamel.github.io/sidd/index.html)
- [H-14] NAFNet SIDD width32 LiteRT model kartı ve Ağustos 2026 telefon ölçümleri.
- [H-15] Zamir vd., Restormer, CVPR 2022. [NAFNet ve Restormer parametre karşılaştırması, 2026](https://pdfs.semanticscholar.org/fe9d/fe4eedb6bd6102fbadf092df6c89c368c3c6.pdf)
- [H-16] Pochimireddy vd., *Efficient Real-Time Raw-to-Raw Denoising for Extreme Low-Light Ultra HD Video on Mobile Devices*, CVPR 2026, Şekil 1 ve Tablolar 2, 4, 5.
- [H-17] *Efficient Image Denoising on Smartphone GPUs*, Mobile AI 2026 challenge report, Kasım 2026, Tablo 1.
- [H-18] Maggioni vd., *Efficient Multi-Stage Video Denoising With Recurrent Spatio-Temporal Fusion*, CVPR 2021.
- [H-19] Adobe DNG 1.7.1.0, `NoiseProfile`, Eylül 2023.

[H-1]: https://github.com/google-ai-edge/LiteRT/releases
[H-2]: https://developers.google.com/edge/api/litert/c/classlitert/1-1-tensor-buffer
[H-3]: https://developers.google.com/edge/litert/next/cpp
[H-4]: https://developers.google.com/edge/litert/android/compiled_model_java
[H-5]: https://developers.google.com/edge/litert/next/qualcomm
[H-6]: https://developers.google.com/edge/litert/next/mediatek
[H-7]: https://developers.google.com/edge/litert/next/samsung
[H-8]: https://developers.google.com/edge/litert/inference
[H-9]: https://developer.android.com/ndk/guides/neuralnetworks/migration-guide
[H-10]: https://huggingface.co/qualcomm/DnCNN
[H-11]: https://github.com/cszn/FFDNet
[H-12]: https://doi.org/10.3390/signals7020033
[H-13]: https://github.com/megvii-research/NAFNet
[H-14]: https://huggingface.co/litert-community/NAFNet-SIDD-width32-LiteRT
[H-15]: https://github.com/swz30/Restormer
[H-16]: https://openaccess.thecvf.com/content/CVPR2026/papers/Pochimireddy_Efficient_Real-Time_Raw-to-Raw_Denoising_for_Extreme_Low-Light_Ultra_HD_Video_CVPR_2026_paper.pdf
[H-17]: https://arxiv.org/abs/2611.00974
[H-18]: https://openaccess.thecvf.com/content/CVPR2021/papers/Maggioni_Efficient_Multi-Stage_Video_Denoising_With_Recurrent_Spatio-Temporal_Fusion_CVPR_2021_paper.pdf
[H-19]: https://helpx.adobe.com/content/dam/help/en/camera-raw/digital-negative/jcr_content/root/content/flex/items/position/position-par/download_section_733958301/download-1/DNG_Spec_1_7_1_0.pdf

## I. Profesyonel ara codec export

### I1. APV donanım/yazılım ve MP4

**Kısa cevap**

**API 36 / Android 16** ile `MediaFormat.MIMETYPE_VIDEO_APV = "video/apv"` ve MP4 için platform `MediaMuxer` desteği var. **Galaxy S26 Ultra** donanım encode için üretici tarafından doğrulanmış model. Android’in yazılım bileşeni ve üçüncü taraf uygulamanın gördüğü codec yetenekleri firmware’e göre kontrol edilmeli. [I-1]–[I-8]

**Ayrıntı**

| Cihaz veya katman | Encode kanıtı |
| --- | --- |
| Samsung Galaxy S26 Ultra, Snapdragon 8 Elite Gen 5 for Galaxy | Samsung, donanım APV ve **APV 422 HQ/LQ** kaydını, 8K30’a kadar preset’leri belgeliyor. Üretici kamera modunun tüm ayarları üçüncü taraf `MediaCodec` Surface üzerinden ayrıca doğrulanmalı. |
| Xiaomi 17 Ultra | Bağımsız inceleme üçüncü taraf uygulamalarda APV’yi bildiriyor. Canonical MediaCodec adı, stok bölgesel firmware kapsamı ve Ritimcraw’ın 10-bit Surface export’u doğrulanmadı. |
| PMA110, ColorOS API 36 | Bir uygulama geliştiricisi `c2.qti.apv.encoder` ve MP4 drain sırasında hata gözlemlemiş. Bu, bileşenin görünmesiyle sağlam export arasındaki farka örnek. |
| Pixel 9/10/11, Xiaomi 15 Ultra, diğer Galaxy/OnePlus/Dimensity/Exynos | Stok modeller ve ilgili API/build için donanım APV encoder listesi doğrulanmadı. Android sürümü tek başına donanım hızını veya hangi Surface biçiminin açıldığını belirlemiyor. |
| AOSP yazılımı | `c2.android.apv.encoder` ve decoder kaynakları var. Okunan AOSP codec XML’i minSdk 36, `enabled=false` ve `!slow-cpu` varyantı içeriyor, encoder advertised boyutu en çok **1920×1920**. Resmî medya tablosu 16+ APV encoder ve decoder’ı zorunlu olarak listeliyor. Üçüncü taraf uygulama için o build’de hangi donanım/yazılım bileşeninin açıldığını runtime’dan kaydet. |

[I-1]–[I-8]

`MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4` APV için API 36’dır. Encoder’ın `INFO_OUTPUT_FORMAT_CHANGED` ile verdiği format ve codec-specific data ile track ekle. `COLOR_FormatYUVP210` API 36, 10-bit 4:2:2 iki düzlemli, 16-bit sözcüklerin üst 10 biti. `ImageFormat.YCBCR_P210` ve codec color format ayrı enum’lardır. P010 4:2:0 olduğu için P210’a dönüştürme sonradan yeni chroma detayı üretmez. AOSP encoder kaynağı RGBA1010102→P210 dönüştürme yolu içeriyor. Bu, her cihazda `COLOR_FormatSurface` ile 4:2:2 10-bit ve istenen seviyenin açıldığı anlamına gelmez. `c2.android` yazılım yolu ayrıca dönüşüm ve CPU maliyeti içerir. [I-1]–[I-5]

OpenAPV’nin doğrulanan stable etiketi **v1.1.3.0**, 11 Ekim 2026. BSD-3-Clause, ARM NEON optimizasyonları, RFC **9924**. Hedef Android telefonlarda 4K 10-bit yazılım encode fps değeri **doğrulanmadı**. Encode-only hız için 4K 422p10, preset, thread sayısı ve ısı; uçtan uca için RGB→YUV paketi, encode ve I/O ayrı ölçülmeli. FFmpeg 8.0+ native APV decode ve OpenAPV tabanlı eklenti encode yolu sunuyor. Samsung **DaVinci Resolve 20.2+** uyumluluğunu ve FFmpeg tabanlı oynatıcıları listeliyor. Blackmagic 20.2 kılavuzunda Samsung APV encode desteği de var. Premiere Pro ve Final Cut Pro için aynı 10-bit APV MP4’ün native destek kapsamı doğrulanmadı. [I-3] [I-9]–[I-12]

**Ritimcraw için öneri**

İlk APV hedefi S26 Ultra ve kısa UHD30 422 HQ probe, sonra Xiaomi 17 Ultra’daki gerçek API/build. Mümkünse Surface → APV ile 10-bit ramp ve chroma chart’ı kontrol et. Gerekirse native P210 staging ve software OpenAPV’yi offline seçenek olarak dene. Android 14/15’te software codec paketlenirse APK içi muxer gerekir. Profil/bit derinliği/renk açılıp okunabiliyorsa seçeneği etkinleştir. [I-1]–[I-12]

**Güven seviyesi** Yüksek API ve S26 Ultra kamera desteği için. Başka cihazların gerçek export yolu ve ARM64 4K yazılım hızında düşük güven.

**Kaynaklar** [I-1] [I-2] [I-3] [I-4] [I-5] [I-6] [I-7] [I-8] [I-9] [I-10] [I-11] [I-12]

### I2. ProRes 422 HQ / 4444 ve MOV

**Kısa cevap**

Android ARM64’te uygulanabilir yol **FFmpeg `libavcodec` + MOV `libavformat`**. 422 HQ için `prores_ks` veya `prores_aw`, 4444/alpha için ilk aday `prores_ks`. Aynı Android telefonlarda karşılaştırılabilir 4K ARM64 NEON encode fps’i doğrulanmadı. [I-11] [I-13]–[I-17]

**Ayrıntı**

- `prores_ks` için `hq` ve `4444` / `4444xq` profilleri, `bits_per_mb`, quant matrix ve `alpha_bits` açık ayarlar. 422 HQ giriş `yuv422p10le`, 4444 `yuv444p10le`, alpha `yuva444p10le` olarak doğrudan ve kontrollü dönüştür. Codec ailesinin bit derinliği iddiasıyla seçilen encoder’ın gerçek input formatını ayrı oku. `prores_aw` 422 HQ ölçüm adayı. ARM64’te derlenmesi, bütün encode hot path’lerinin NEON çalışmasına kanıt oluşturmaz. Throughput’a quantizer, preset, thread, YUV dönüşümü ve I/O etkiler. [I-13] [I-14]
- Android `MediaMuxer` format tablosunda MOV/ProRes yok. FFmpeg `mov` muxer, video stream `codecpar` ve PCM veya AAC ses kullan. YUV için BT.2020 primaries ve BT.2020 non-constant matrix (CICP **9** / **9**), transfer HLG **18**, PQ **16**. SDR Rec.709 setup kendi CICP değerlerini kullanır. Container `colr` içinde MOV’da tipik `nclc`, MP4’te `nclx`. Kullanılan MOV sürümünün ve uygulamanın etiket kabulünü kontrol et. `nclx` full-range alanı ile MOV `nclc` sinyallemesini aynı varsayma. ProRes frame header ve container color metadata’sı uyuşmalı. [I-2] [I-14] [I-15]
- JCodec FreeBSD lisanslı saf Java ProRes encode/MOV alternatifi. Android 4K 10-bit HDR, 4444 alpha ve rekabetçi throughput’u doğrulanmadı. Küçük native FFmpeg derlemesinde yalnız gerekli encoder/muxer ile paket boyutu sınırlandırılabilir. FFmpeg 9.1 ailesinde yer alan Vulkan compute ProRes yolu ayrı seçenek. Mevcut GLES zincirinden Vulkan’a aktarım maliyeti bulunur. [I-11] [I-13] [I-16]
- Apple ProRes white paper, UHD60 için 422 HQ ve 4444’ün yüksek I/O gereksinimini gösterir. Bitrate içerikle değişir, 422 HQ yaklaşık 1,77 Gb/s UHD60 sınıfında **≈220 MB/s** ölçek. Telefonda süre tahminini encode fps ile birlikte sürdürülen yazma hızına bağla. [I-17]

**Ritimcraw için öneri**

Önce software ProRes **422 HQ MOV** ve gerekiyorsa 4444. Son GL pass çıkışından PBO/fence ve double buffering ile YUV staging’i ölç. Split encode/pack zamanlarını, peak sıcaklığı ve 60 saniye sürdürülen fps’i ayrı kaydet. Kısa örnekleri MediaInfo/ffprobe ve Resolve, Premiere, Final Cut üzerinde renk etiketi, waveform, alpha ve ses sync ile aç. [I-13]–[I-17]

**Güven seviyesi** Yüksek format ve yazılım seçeneği için. 4K Android encode süresinde düşük güven.

**Kaynaklar** [I-2] [I-11] [I-13] [I-14] [I-15] [I-16] [I-17]

### I3. Encode probe, sonuç önbelleği ve fallback

**Kısa cevap**

`MediaCodecList` aday keşfi için. Kabul ölçütü tam bir **configure → gerçek frames → drain → mux → decode-back** denemesi olmalı. [I-1]–[I-5] [I-8] [I-18]

**Ayrıntı**

1. `MediaCodecList(REGULAR_CODECS)` içinde MIME ve `isEncoder`, `isHardwareAccelerated` / `isSoftwareOnly`, canonical name, `profileLevels`, `colorFormats`, video alignment ve performans noktasıyla aday çıkar. HDR için `FEATURE_HdrEditing` bir sinyal. Liste hem yanlış olumsuz hem çalışma anında başarısız olabilecek olumlu bildirim içerebilir. [I-1] [I-18]
2. Tam hedef formatla `configure(..., CONFIGURE_FLAG_ENCODE)` → gerekiyorsa `createInputSurface()` → `start()`. Hedef çözünürlük, fps, profile/level, bitrate, HLG/PQ, range ve transferi gerçek GL ile ver. 0–1 rampaya ek 10-bit ayrıntı, chroma çizgileri, dark ramp ve legal range örneği kullan. HDR10+ için ayrı dinamik metadata taşıma testi. `HEVCProfileMain10HDR10Plus` ile in-band ST 2094-40 SEI’yi örneklerden doğrula. `PARAMETER_KEY_HDR10_PLUS_INFO` dokümanındaki byte-buffer/out-of-band davranışını HEVC Surface’a genelleme. [I-1]–[I-5]
3. Gerçek kareleri ve EOS’u yaz, çıktı formatında beklenen CSD ve sample’lar gelince muxla. PTS/duration, bit depth, 4:2:2 veya 4:2:0, profile ve CICP’yi dosyadan doğrula. Decode-back ile test chart’ı ölç. Configure/start başarısı tek başına çıktının 10-bit kaldığını veya renk etiketini koruduğunu göstermez. Color-aspects, 4K çözünürlük ve puan bazlı seçim için her üç aşama gerekli. [I-1] [I-2] [I-8] [I-18]
4. Pozitif sonucu canonical codec + OS build + vendor firmware + profil/level + boyut/fps + HDR/Surface modu + uygulama probe sürümüyle sakla. Kaynak yetersizliği ve codec reclaim geçici sonucu ayrı tut. Aynı media intent’e uygun sonraki encoder’ı dene. Kalite, çözünürlük, HDR veya codec değişikliği gerekiyorsa değişikliği açıkça kullanıcıya göster. Yarım dosyayı commit etme. [I-1] [I-18]

Media3’ün incelenen kaynak ve takip kayıtlarında bazı format bildirimleri ve PerformancePoint workaround’ları var. Pixel/Samsung üzerinde her 10-bit HEVC Main10 veya HDR10+ **encoder** için tekrarlanmış, aynı koşullarda yanlış rapor matrisi doğrulanmadı. Color transferin yanlış görülmesi, secure decoder performance point hatası ve encoder drain sorunu ayrı kategoriler. APV ColorOS örneği platform desteğiyle gerçek export sonucunun çelişebildiğini gösterir. [B-5] [I-8] [I-18]

**Ritimcraw için öneri**

Export preset’i için küçük probe ve son dosya doğrulaması zorunlu. Cihaz uygunluğu cache’ini export kuyruğu ve format denemesiyle ortak kullan. Saha raporlarına `CodecException.getDiagnosticInfo()`, aday adı, elde edilen MediaFormat ve çıktının renk bilgilerini ekle. [I-1] [I-2] [I-18]

**Güven seviyesi** Yüksek seçim tasarımı için. Model bazlı HDR10+ yanlış bildirim kapsamı doğrulanmadı.

**Kaynaklar** [I-1] [I-2] [I-3] [I-4] [I-5] [I-8] [I-18] [B-5]

#### I kaynakları

- [I-1] Android `MediaFormat` ve `MediaCodec`, APV MIME ve yaşam döngüsü. API 36, erişim 3 Aralık 2026. [MediaCodec](https://developer.android.com/reference/android/media/MediaCodec)
- [I-2] Android `MediaMuxer`, APV→MP4 API 36 format tablosu. Erişim 3 Aralık 2026.
- [I-3] Samsung Developers, APV üretim profilleri, S26 Ultra ve masaüstü birlikte çalışabilirlik. 2026. [Blackmagic Resolve 20.2 New Features Guide, 2025](https://documents.blackmagicdesign.com/SupportNotes/DaVinci_Resolve_20.2_New_Features_Guide.pdf#page=6)
- [I-4] Android `CodecCapabilities`, P210 API 36 ve HDR editing. Erişim 3 Aralık 2026.
- [I-5] AOSP APV encoder C++ kaynağı, P210/RGBA1010102 dönüşümü. Erişim 3 Aralık 2026.
- [I-6] AOSP `media_codecs_sw.xml` ve Android supported formats APV tablosu. Erişim 3 Aralık 2026. [Platform kuralları](https://developer.android.com/media/platform/supported-formats)
- [I-7] Samsung Mobile Press, **23 Mart 2026**. [TechRadar Xiaomi 17 Ultra incelemesi, 2026](https://www.techradar.com/phones/xiaomi-phones/xiaomi-17-ultra-review)
- [I-8] Telecam Pro geliştirici notu, PMA110 ColorOS firmware’inde APV drain hatası. Ekim 2026.
- [I-9] Academy Software Foundation, OpenAPV **v1.1.3.0**, 11 Ekim 2026. [ARM64/NEON ve build bilgisi](https://github.com/AcademySoftwareFoundation/openapv)
- [I-10] RFC **9924**, *Advanced Professional Video*, Şubat 2026.
- [I-11] FFmpeg, 8.0 **22 Ağustos 2025**, 9.1 **20 Kasım 2026** release notları.
- [I-12] FFmpeg APV/liboapv wrapper commit’i, Mayıs 2025.
- [I-13] FFmpeg codec dokümanı, `prores_ks` / `prores_aw`. Erişim 3 Aralık 2026.
- [I-14] Academy Software Foundation ProRes encoding rehberi. Erişim 3 Aralık 2026.
- [I-15] FFmpeg `movenc.c` `colr` yazımı, `nclc/nclx`. Erişim 3 Aralık 2026. [ProRes stream metadata filtre kaynağı](https://ffmpeg.org/doxygen/trunk/prores_metadata_bsf_8c_source.html)
- [I-16] JCodec ProRes encode ve MOV yetenekleri. Erişim 3 Aralık 2026. [BSD lisansı](https://github.com/jcodec/jcodec/blob/master/LICENSE)
- [I-17] Apple ProRes White Paper, Nisan 2022.
- [I-18] Media3 codec özellikleri ve sürücü workaround’ları. Erişim 3 Aralık 2026. [PerformancePoint coverage provider](https://github.com/androidx/media/blob/release/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/mediacodec/MediaCodecPerformancePointCoverageProvider.java)

[I-1]: https://developer.android.com/reference/android/media/MediaFormat#MIMETYPE_VIDEO_APV
[I-2]: https://developer.android.com/reference/android/media/MediaMuxer
[I-3]: https://developer.samsung.com/mobile/apv.html
[I-4]: https://developer.android.com/reference/android/media/MediaCodecInfo.CodecCapabilities#COLOR_FormatYUVP210
[I-5]: https://android.googlesource.com/platform/frameworks/av/+/45fa42d7989078fe34a32a0e1f21a60dbea854b5/media/codec2/components/apv/C2SoftApvEnc.cpp
[I-6]: https://android.googlesource.com/platform/frameworks/av/+/master/media/libstagefright/data/media_codecs_sw.xml
[I-7]: https://www.samsungmobilepress.com/articles/samsungs-pro-grade-apv-codec-on-galaxy-s26-ultra
[I-8]: https://github.com/hletrd/telecam-pro/blob/main/CLAUDE.md
[I-9]: https://github.com/AcademySoftwareFoundation/openapv/releases
[I-10]: https://www.rfc-editor.org/rfc/rfc9924.html
[I-11]: https://ffmpeg.org/
[I-12]: https://ffmpeg.org/pipermail/ffmpeg-cvslog/2025-May/148313.html
[I-13]: https://ffmpeg.org/ffmpeg-codecs.html
[I-14]: https://academysoftwarefoundation.github.io/EncodingGuidelines/EncodeProres.html
[I-15]: https://ffmpeg.org/doxygen/trunk/movenc_8c_source.html
[I-16]: https://www.jcodec.org/
[I-17]: https://www.apple.com/final-cut-pro/docs/Apple_ProRes.pdf
[I-18]: https://github.com/androidx/media/blob/release/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/mediacodec/MediaCodecInfo.java


## J. HDR fotoğraf export

### J1. Ultra HDR JPEG ve gain map

**Kısa cevap**

Android 14’ten beri var olan gain map ile JPEG yazılabilir. Yeni HDR still üretmek için platformda **P010 HDR + YUV_420_888 SDR → `YuvImage.compressToJpegR()`**, native tarafta **RGBA16F → libultrahdr** kullan. `Bitmap.compress(JPEG)` düz bir FP16 görüntüden uygulamanın SDR görünümünü ve gain map’i kendiliğinden kuran bir API sunmuyor. [J-1]–[J-7]

**Ayrıntı**

| Platform | Üretim ve okuma |
| --- | --- |
| Android 14 · API 34 | `Bitmap.hasGainmap()`, `getGainmap()`, `setGainmap(Gainmap)`, `ImageFormat.JPEG_R`. JPEG’e gain map bağlı bir SDR `Bitmap` yazabilirsin. `Gainmap`, içerik, ratio min/max, gamma, SDR/HDR epsilon ve display ratio eşiklerini taşır. Kamera `JPEG_R` çıkışı için Camera2’nin o boyutu listelemesini kontrol et. `YuvImage.compressToJpegR()` da API 34. |
| Android 15 · API 35 | Bitmap JPEG encode/decode **ISO 21496-1** metadata desteği. Android hem Ultra HDR v1 XMP hem ISO metadata’yı aynı gain-map görüntüsüyle yazabiliyor. İkisi varsa decode’da ISO önceliği öneriliyor. |
| Android 16 · API 36 | `Gainmap.setGainmapDirection()`, `getGainmapDirection()`, alternatif görüntü primaries’i için `setAlternativeImagePrimaries()`. SDR base JPEG hedefi için seçilen base ve direction uyuşmalı. |
| Android 17 · API 37 | Yukarıdaki API’ler kullanılabilir. RGBA16F Bitmap’ten tek çağrıda Ritimcraw’ın DRT’sine uygun otomatik gain-map üreten yeni bir kamuya açık yöntem doğrulanmadı. |

[J-1]–[J-5]

- **YuvImage yolu.** `hdr.compressToJpegR(sdr, quality, stream)`. HDR `ImageFormat.YCBCR_P010` ve `ColorSpace.Named.BT2020_HLG` ya da `BT2020_PQ`. SDR `ImageFormat.YUV_420_888` ve sRGB veya Display P3. Boyut, plane packing, stride ve range’i test et. GL’de ayrı SDR ve HDR output transform hazırlayıp bu YUV çiftinden yazabilirsin. [J-3]
- **Native yol.** libultrahdr **v2.0.2**, 13 Ağustos 2026, `uhdr_create_encoder()` → `uhdr_enc_set_raw_image(..., UHDR_HDR_IMG)` ve mümkünse uygulamanın `UHDR_SDR_IMG` eşlikçisi → `uhdr_encode()` → `uhdr_get_encoded_stream()`. HDR tarafında `UHDR_IMG_FMT_64bppRGBAHalfFloat` + `UHDR_CT_LINEAR`, alternatif olarak P010 veya RGB10A2 ile uygun HLG/PQ. SDK’nın referans beyazı, gamut, range ve satır stride sözleşmesini uygula. Scene log dokusu önce seçili HDR DRT’den ve gerekli dönüşümden geçer. [J-6] [J-7]
- **Uyumluluk.** **ISO 21496-1:2025**, dinamik aralık dönüşümü için gain-map metadata standardı. Android 15 uygulaması ve Google’ın çift-metadata önerisi doğrulandı. Adobe, Lightroom ve desktop Chrome’da HDR gain-map JPEG görüntülemeyi belgeliyor. Apple tarafında iOS 18/macOS 15 adaptive gain map ekosistemi mevcut. Her OEM galeri, paylaşım hizmeti ya da yeniden JPEG sıkıştırma işleminin ISO metadata’yı koruduğu doğrulanmadı. [J-1] [J-8] [J-9]

**Ritimcraw için öneri**

Önce libultrahdr veya platform YuvImage yoluyla **kendi SDR base + HDR rendition** çiftini yaz. JPEG görüntüleyicide SDR görünümü ile destekli HDR görüntüleyicide gain-map sonucu ayrı doğrula. Mümkün olan paket ayarında hem ISO hem Ultra HDR metadata yaz. Testte D2 white gri, doygun BT.2020 renk, yüksek highlight ve renkli metin olsun. [J-1]–[J-9]

**Güven seviyesi** Yüksek API ve standart için. İletişim uygulamaları ve OEM galerilerin HDR koruması cihaz bazında doğrulanmalı.

**Kaynaklar** [J-1] [J-2] [J-3] [J-4] [J-5] [J-6] [J-7] [J-8] [J-9]

### J2. HDR HEIF, AVIF ve JPEG XL

**Kısa cevap**

**AVIF:** Android 14+ baseline encode, `MediaCodec` üzerinden. **AndroidX HeifWriter 1.2.0**, `AvifWriter` ile yüksek bit derinliği API’si sunuyor. HEIC `HeifWriter.Builder` için aynı açık 10-bit anahtarı doğrulanmadı. Geniş uyumluluk için ilk HDR still Ultra HDR JPEG. Pro kullanıcı için doğrulanmış AVIF, JPEG XL ise opsiyonel. [J-10]–[J-16]

**Ayrıntı**

| Format/yol | Teknik durum | Cihaz maliyeti ve açılabilirlik |
| --- | --- | --- |
| AndroidX `androidx.heifwriter:heifwriter:1.2.0`, AVIF | 18 Kasım 2026 stable. `AvifWriter.Builder.setHighBitDepthEnabled(true)`, `setEncoderPreference()`, Surface ve buffer girişleri. 1.2.0 notlarında 10-bit renk range/standard/transfer ve AV1 encode düzeltmeleri var. | Baseline encode API 34+ olsa da belirli HDR yolu codec’le değişir. Gerçek `image/avif`/AV1 encoder, input mode, 10-bit çıktısı ve CICP doğrulanır. Platform AVIF encode girişi `MediaCodec`. |
| AndroidX `HeifWriter`, HEIC | HEIC still encode yolu. Kamuya açık `HeifWriter.Builder` içinde `setHighBitDepthEnabled` belgelenmiyor. Cihazın `MIMETYPE_IMAGE_ANDROID_HEIC` ve kapasitesi ayrıca incelenebilir. | HEIC kapsayıcısında HDR/10-bit teknik olarak mümkün. AndroidX HEIC yolu için açılır 10-bit HDR dosya ve renk etiketleri cihazda kanıtlanmalı. Kontrollü native HEIF muxer/codec yolunu ancak bu kapsam gerekiyorsa ekle. |
| `libavif` 1.4.2 + libaom / SVT-AV1 | 10-bit YUV, ICC/nclx, PQ/HLG CICP kontrolü. `avifImage` ve `avifEncoder` ile kullanılan codec ve speed/threads belirlenebilir. 4:4:4 gerektiğinde onu destekleyen build’i seç ve codec’e göre test et. | ARM64 CPU, encoder sözcük boyutu, kalite/hız ayarı ve thread yüküne bağlı. UHD Android 10-bit tek kare süresi için denk karşılaştırma doğrulanmadı. UHD P010 ara veri ≈24,9 MB, YUV444 16-bit taşıyıcı ≈49,8 MB. |
| JPEG XL | NDK’de `libjxl` veya Android `jxl-coder` wrapper. 10/16-bit ve HDR renk bilgisi açık verilebilir. | Android 17 genel platform decoder listesinde JXL görünmüyor. **Fossify Gallery** ve **Image Toolbox** kendi yollarıyla .jxl açıyor. Google Photos ve Samsung Gallery’de genel standalone .jxl desteği, bu uygulamalarda tam HDR görünüm ve diğer OEM galeriler doğrulanmadı. |

[J-10]–[J-16]

AVIF için transfer, primaries, matrix, chroma ve range’i bitstream/container’dan kontrol et. API’nin `ImageDecoder.isMimeTypeSupported("image/avif")` değerini 10-bit decode için ön sinyal al, decode-back resim ölçümüyle doğrula. Fotoğrafın lineer iç görüntüsü aynı kalsın ve son HDR transfer preset tarafından seçilsin. [J-10]–[J-14]

**Ritimcraw için öneri**

Önce AVIF 10-bit Surface probe. HLG/PQ seçimi platform writer’ın ürettiği metadata ve decoded rampayla uyuşuyorsa aç. Gereken deterministik HDR etiketi elde edilemiyorsa native libavif ile tek kare offline yolunu ölç. JXL’i galeri uyumluluğunu bildirerek gelişmiş seçenek yap. [J-10]–[J-16]

**Güven seviyesi** Yüksek belgelenen API ve uygulamalar için. 10-bit HEIC cihaz matrisi ve encode süreleri doğrulanmadı.

**Kaynaklar** [J-10] [J-11] [J-12] [J-13] [J-14] [J-15] [J-16]

#### J kaynakları

- [J-1] Android *Ultra HDR Image Format* **v1.1**, ISO çift metadata ve API 35. Erişim 3 Aralık 2026.
- [J-2] Android `Bitmap` ve `Gainmap` API’leri, API 34/36. Erişim 3 Aralık 2026. [Gainmap](https://developer.android.com/reference/android/graphics/Gainmap)
- [J-3] Android `YuvImage.compressToJpegR()`, API 34. Erişim 3 Aralık 2026.
- [J-4] Android `ImageFormat.JPEG_R`. Erişim 3 Aralık 2026.
- [J-5] Android HDR fotoğraf düzenleme kılavuzu. Erişim 3 Aralık 2026.
- [J-6] Google libultrahdr **v2.0.2**, 13 Ağustos 2026.
- [J-7] libultrahdr `ultrahdr_api.h`, formatlar ve encode çağrıları. Erişim 3 Aralık 2026.
- [J-8] ISO **21496-1:2025**, gain-map metadata, 2025.
- [J-9] Adobe Lightroom Mobile HDR export ve ekosistem. Erişim 3 Aralık 2026. [ICC Color Symposium, 2025, adaptive gain maps](https://archive.color.org/events/hk2025/03-Bonnier-ICC_Color_Symposium.pdf)
- [J-10] Android supported media formats, AVIF baseline. Erişim 3 Aralık 2026.
- [J-11] AndroidX HeifWriter **1.2.0**, 18 Kasım 2026.
- [J-12] `AvifWriter.Builder` ve `HeifWriter.Builder`. Erişim 3 Aralık 2026. [HeifWriter.Builder](https://developer.android.com/reference/androidx/heifwriter/HeifWriter.Builder)
- [J-13] AndroidX `AvifWriter` source, giriş modları. Erişim 3 Aralık 2026.
- [J-14] AOMedia libavif **1.4.2**. Erişim 3 Aralık 2026. [libavif kaynak](https://github.com/AOMediaCodec/libavif)
- [J-15] libjxl Android 17 kaynak ağacı, kullanım listesi ve Image Toolbox. Erişim 3 Aralık 2026. [jxl-coder Android](https://github.com/awxkee/jxl-coder)
- [J-16] Fossify Gallery JPEG XL changelog. Erişim 3 Aralık 2026. [Bağımsız Android galeri karşılaştırması, Ekim 2026](https://jpegxlconvert.com/en/open-jxl-on-android/)

[J-1]: https://developer.android.com/media/platform/hdr-image-format
[J-2]: https://developer.android.com/reference/android/graphics/Bitmap
[J-3]: https://developer.android.com/reference/android/graphics/YuvImage#compressToJpegR(android.graphics.YuvImage,int,java.io.OutputStream)
[J-4]: https://developer.android.com/reference/android/graphics/ImageFormat#JPEG_R
[J-5]: https://developer.android.com/media/grow/ultra-hdr/edit
[J-6]: https://github.com/google/libultrahdr/releases
[J-7]: https://github.com/google/libultrahdr/blob/main/ultrahdr_api.h
[J-8]: https://www.iso.org/standard/86775.html
[J-9]: https://helpx.adobe.com/lightroom/mobile/share-save-and-export/export-hdr-photos.html
[J-10]: https://developer.android.com/media/platform/supported-formats
[J-11]: https://developer.android.com/jetpack/androidx/releases/heifwriter
[J-12]: https://developer.android.com/reference/androidx/heifwriter/AvifWriter.Builder
[J-13]: https://android.googlesource.com/platform/frameworks/support/+/1cd0fc33beddf6a2b0d8d0a34b0d5d9c9f39f50d/heifwriter/heifwriter/src/main/java/androidx/heifwriter/AvifWriter.java
[J-14]: https://github.com/AOMediaCodec/libavif/releases
[J-15]: https://android.googlesource.com/platform/external/libjxl/+/refs/heads/android17-release/doc/software_support.md
[J-16]: https://github.com/FossifyOrg/Gallery/blob/main/CHANGELOG.md

## K. RAW kare birleştirme

### K1. Hizalama, fusion ve mobil süre

**Kısa cevap**

İlk sürüm için referans RAW kareye karşı tile hizalama, hareket güveni ve noise-aware birleştirme yap. Daha yüksek ayrıntı için Wronski’nin CFA örneklerinden doğrudan lineer RGB üreten çok kareli yaklaşımı ayrı kalite modu. 12 MP’de yayımlanmış tarihsel mobil sonuçlar var. 2026 hedef telefonlarında Ritimcraw’ın 8–16 kare süresi doğrulanmadı. [K-1]–[K-4]

**Ayrıntı**

| Yayımlanan yol | Ölçüm ve kapsam |
| --- | --- |
| Hasinoff vd. HDR+ (2016) | 12 MP. Snapdragon 810, termal kısma yokken **2,5–4 s** toplam fotoğraf süresi. Düşük ışık örneğinde hizalama ≈500 ms ve birleştirme ≈1.200 ms. Capture/finishing de toplamda rol oynuyor. |
| Wronski vd. Handheld Multi-Frame Super-Resolution (2019) | GLES fragment shader, Adreno 630. Makale **≈100 ms / 12 MP işlenen kare**. Tablo 3’te **15,4 ms sabit + kare başına 7,8 ms/MP**, çalışma belleği **22 MB/MP**. 12 MP’de 8 ve 16 kare için tablodan sırasıyla yaklaşık **0,76 ve 1,51 s** hesaplanır. Bu aritmetik capture/export I/O ve cihaz değişimini içermez. |

[K-1]–[K-3]

1. Aynı fiziksel kamera, CFA ve exposure/gain uyumlu 8 kareyle başla. CFA’yı dört düzleme ayır veya yeşil/luma proxy üret. Siyah seviye ve white normalize et. Keskin, hareket bulanıklığı az referans seç. Büyük pozlama veya WB farkı, flaş, flicker ve odak değişiminde kare ele. [K-1] [K-2] [K-4]
2. Yarım/çeyrek çözünürlük piramidi ve global kayma, ardından tile başına coarse-to-fine arama ve subpixel refinement. Eşleşme için SAD/SSD tabanlı başlangıç veya makaledeki yaklaşım. Rolling shutter telafisi için gyro, kare zaman damgası ve sensör satır okuma süresi eşlenebiliyorsa ek sinyal olarak kullanılabilir. [K-1] [K-2]
3. Reprojection ve forward/backward consistency, occlusion, saturasyon, hareket ve düşük tekstür güveniyle kare/tile ağırlıklandır. Birleştirmeyi inverse variance veya Wiener shrinkage ile yap. Basit modelde her kanalda $\sigma^2=S\cdot x+O$ (shot/read noise). Harekette outlier’ları azalt ve referans kareye dön. Overlap tile ve yumuşak mask sınırı ghosting/seam azaltır. [K-1] [K-2] [K-4]
4. GLES compute’da pyramid/flow, warp/confidence, accumulate/normalize pass’leri. Bayer çıktı için warped örneği doğru CFA fazına bağla. Dört düzlem ve FP32 sum/weight ile küçük kayan pencere kullan. 12 MP ×16-bit çıplak bir RAW ≈24 MB. 8–16 kareyi tam GPU’da tutmak **192–384 MB** (pyramid/texture hariç). Sırayla akıtmak belleği sınırlar. [K-1] [K-2] [K-4]

**Ritimcraw için öneri**

İlk still hedefi **8 RAW kare / 12 MP, hareketli bölge referans fallback, CFA DNG**. 8 ve 16 kare için decode, alignment, fusion ve write süreleri, bellek tepe ve noise/ghosting’i ayrı ölç. Sabit çekim, düşük ışık, portre hareketi, parallax ve LED flicker fixture’ları. Hareketli klipte 16 kare her zaman daha iyi olmayabilir. [K-1]–[K-4]

**Güven seviyesi** Yüksek algoritma ve yayın ölçümü için. Güncel cihaz süresi orta güvenli hedef ve ölçüm konusu.

**Kaynaklar** [K-1] [K-2] [K-3] [K-4]

### K2. Birleşik CFA ve LinearRaw DNG

**Kısa cevap**

Mosaic geometri korunuyorsa **16-bit unsigned CFA DNG** en pratik ilk interoperabilite hedefi. Çok kareli demosaic ya da RGB-domain fusion varsa **LinearRaw DNG** üret. Gerçek float dinamiği gerekiyorsa DNG 1.4+ `SampleFormat=3` ve 16/24/32 bits per sample mümkün. Uygulama uyumluluğu gerçek çıktı fixture’ıyla sınanmalı. [K-4]–[K-9]

**Ayrıntı**

| Çıktı | Format ve uyumluluk |
| --- | --- |
| 16-bit CFA | `PhotometricInterpretation=32803`, `SampleFormat=1`, `BitsPerSample=16`, 1 sample/pixel. CFA pattern, black/white, crop, neutral, matrix, calibration ve orientation tutarlı. Normalize edilen sonuçta eski black/white seviyelerini olduğu gibi kopyalama. 16-bit taşıyıcı biraz daha nicemleme alanı sunar, fiziksel sensör bit derinliğini değiştirmez. |
| Float CFA | DNG ≥1.4 ve `SampleFormat=3`. 16/24/32 bit geçerli, 32-bit float yüksek doğruluk isteyen opt-in aday. DNG spec float/Deflate yolları sağlar. HDRMerge DNG 1.4 float çıktısı, darktable HDR merge ise 32-bit CFA float akışına örnek. |
| 16-bit veya float LinearRaw | `PhotometricInterpretation=34892`, 3 sample/pixel. Üç kanal hâlâ linear scene/camera RGB veya uygun belirtilen renk uzayı. Demosaic edilmiş çıktıyı CFA etiketiyle yazma. Matris ve WB, kaydedilen lineer RGB tanımıyla tutarlı. DRT ve kreatif log kodlaması DNG develop verisinin parçası olarak gömülmez. |

[K-4]–[K-6]

| Masaüstü eşiği | Belgelenen ve ölçülmesi gereken |
| --- | --- |
| Lightroom Classic / Adobe Camera Raw | Adobe, kendi HDR/pano ve başka Linear DNG iş akışlarını belgeliyor. 16-bit CFA ve LinearRaw ilk hedefler. Ritimcraw float CFA/LinearRaw dosyası, üretilen metadata ve RAW düzenleme davranışı örnekle kontrol edilmeli. |
| darktable 5.6 | DNG dosya okuma, RawSpeed→LibRaw fallback belgeli. Projenin float CFA ve 16-bit LinearRaw yazma örnekleri var. Decoder build’i ve DNG varyantı aynı fixture ile kontrol edilmeli. |
| RawTherapee | HDRMerge belgeleri float DNG için RawTherapee ile uyumlu bir yol gösteriyor. Ritimcraw’ın 16/24/32-bit CFA ve LinearRaw varyantlarını ayrı dene. |
| Capture One | Kendi HDR merge’i Linear DNG üretir. Destek dokümanı genel DNG renk profilinin ve desteklenen kamera kaynaklarının sınırlamalarını anlatır. Özel telefon profili/float DNG eşleşmesi doğrulanmadı. |

[K-5]–[K-9]

**Ritimcraw için öneri**

Mevcut tek kare DNG export’una ayrı `stacked CFA` ve gerektiğinde `stacked LinearRaw` yollarını ekle. Sensör modeline ait doğru kimlik ve DCP eşlemesini koru, türetilmiş kare açıklamasını metadata’ya ekle. Başlangıç seti 16-bit CFA sıkıştırmasız. Demosaic edilmiş yöntem gerekirse 16-bit LinearRaw, float ayrı deneysel seçeneğe. Masaüstü testinde dosyanın açılması yanında pozlama/WB ve highlight recovery davranışını ölç. [K-4]–[K-9]

**Güven seviyesi** Yüksek DNG alanları için. Uygulamaların özel dosya uyumu, hedef fixture üretilene kadar orta.

**Kaynaklar** [K-4] [K-5] [K-6] [K-7] [K-8] [K-9]

#### K kaynakları

- [K-1] Hasinoff vd., *Burst photography for high dynamic range and low-light imaging on mobile cameras*, ACM TOG 2016.
- [K-2] Wronski vd., *Handheld Multi-Frame Super-Resolution*, ACM TOG 2019, §5, Tablo 3. [Google Research](https://research.google/pubs/handheld-multi-frame-super-resolution/)
- [K-3] Google Research, Pixel 3 Super Res Zoom. 2018.
- [K-4] Adobe DNG Specification **1.7.1.0**, Eylül 2023, `SampleFormat`, `PhotometricInterpretation` ve `NoiseProfile`.
- [K-5] HDRMerge, DNG 1.4 float ve RawTherapee uyumu. Erişim 3 Aralık 2026.
- [K-6] darktable HDR alignment / CFA DNG write. Erişim 3 Aralık 2026. [darktable 5.6 giriş formatları](https://docs.darktable.org/usermanual/5.6/en/overview/supported-file-formats/)
- [K-7] Adobe Lightroom Classic Enhance ve Linear DNG iş akışı. Erişim 3 Aralık 2026.
- [K-8] Capture One HDR merging overview, Linear DNG. Erişim 3 Aralık 2026.
- [K-9] Capture One DNG Support, kamera/profil ayrımı. Erişim 3 Aralık 2026.

[K-1]: https://people.csail.mit.edu/hasinoff/pubs/HasinoffEtAl16-hdrplus.pdf
[K-2]: https://3dvar.com/Wronski2019Handheld.pdf
[K-3]: https://research.google/blog/see-better-and-further-with-super-res-zoom-on-the-pixel-3/
[K-4]: https://helpx.adobe.com/content/dam/help/en/camera-raw/digital-negative/jcr_content/root/content/flex/items/position/position-par/download_section_733958301/download-1/DNG_Spec_1_7_1_0.pdf
[K-5]: https://jcelaya.github.io/hdrmerge/
[K-6]: https://github.com/darktable-org/darktable/blob/master/dev-doc/HDR_Alignment_Design.md
[K-7]: https://helpx.adobe.com/lightroom-classic/help/enhance-details.html
[K-8]: https://support.captureone.com/hc/en-us/articles/4410014730257-HDR-merging-overview
[K-9]: https://support.captureone.com/hc/en-us/articles/360003336397-DNG-Support

## L. Uygulama içi güncelleme

### L1. GitHub Releases ve PackageInstaller

**Kısa cevap**

İmzalı `arm64-v8a` APK’yı GitHub Releases’tan al, hash ve paket/signer kimliğini doğrula, `PackageInstaller` oturumunda kullanıcı onayıyla güncelle. Kimliksiz GitHub REST sınırı **IP başına 60 istek/saat**. API 31+ bazı uygun self-update durumlarında kullanıcı etkileşimini kaldırmaya izin verir. Her sürümde sistemin onay callback’i beklenmeli. [L-1]–[L-8]

**Ayrıntı**

1. **Release sorgusu.** Sabit güvenilir `owner/repo` ile `GET /repos/{owner}/{repo}/releases/latest`, release ID/etiket, `versionCode` ve named arm64 APK. Draft/pre-release kanalı gerekiyorsa ayrı seç. `ETag` cache’le ve `If-None-Match` kullan. GitHub, primary rate limit’ten düşmeme durumunu usulüne uygun yetkili 304 için belgeliyor. Kimliksiz 304 için bu istisnayı varsayma. `X-RateLimit-Remaining`, `X-RateLimit-Reset`, `Retry-After` ve backoff kullan. [L-4]–[L-6]
2. **APK doğrulama.** App-private geçici dosyaya HTTPS ile akıt. Release asset `digest` (`sha256:…`) veya imzalı manifest ile SHA-256 karşılaştır. Hash, beklenen indirme ile eşleşmeyi kontrol eder. Kimlik için package name, daha yüksek `longVersionCode`, ABI ve APK imzası/allowed signing lineage. Arşiv incelemesinde `PackageManager.GET_SIGNING_CERTIFICATES` / `SigningInfo`. İmza zincirini kurulumda Android doğrular. Aynı release hesabından gelen hash ancak o kaynağa güvenildiği ölçüde güvence verir. Key rotation kabul edecekse Android signing certificate history ve doğrulanmış lineage kullan. [L-6] [L-7]
3. **Oturum.** Sideload dağıtımı için `REQUEST_INSTALL_PACKAGES` ve `PackageManager.canRequestPackageInstalls()`. Gerekiyorsa sistemde bu kaynak iznini kullanıcı açar. `SessionParams(MODE_FULL_INSTALL)` → `createSession()` → `openSession()` → `openWrite()` ve `fsync()` → `commit(IntentSender)`. `STATUS_PENDING_USER_ACTION` + `Intent.EXTRA_INTENT` ile sistem onayı göster. Başarı, iptal ve fail durumunda session/ara dosyayı tutarlı kapat. Uygulama değişince sonraki açılışta kurulu sürümü kontrol et. [L-1]–[L-3] [L-7]
4. **Kullanıcı eylemi ve ownership.** `setRequireUserAction()` API 31. `REQUEST_INSTALL_PACKAGES` ile `USER_ACTION_UNSPECIFIED` varsayılanı onay ister. `USER_ACTION_NOT_REQUIRED` için hedef SDK eşiği, uygun update owner / installer of record / self-update durumu ve `UPDATE_PACKAGES_WITHOUT_USER_ACTION` gerekir. `setRequestUpdateOwnership(true)` API 34, `ENFORCE_UPDATE_OWNERSHIP` yetkisiyle ilk kurulumda etkili. Mevcut bir paketi güncelleyerek geriye dönük sahiplik alınamaz. [L-1]

| Çalışan Android | `USER_ACTION_NOT_REQUIRED` için APK targetSdk alt eşiği |
| --- | ---: |
| 14 · API 34 | 31 |
| 15 · API 35 | 33 |
| 16 · API 36 | 34 |
| 17 · API 37 | 35 |

[L-1]

Google’ın 30 Eylül 2026 geliştirici doğrulama aşaması, belirli ülkelerde sertifikalı cihazlardaki **katılımcı mağazalara** uygulanıyor. Doğrudan GitHub/sideload yolu ve sonraki küresel aşama ayrı tarihler ve dağıtım şartlarıyla ele alınıyor. Yayın sırasında mevcut kanal için güncel kapsamı kontrol et. [L-8]

**Ritimcraw için öneri**

Sideload build’inde yalnız kullanıcı “Güncellemeyi kontrol et” dediğinde veya açık bir uygulama-içi tercih olduğunda release kontrolü yap. Bir APK, sabit package name, monotonic `versionCode`, yayın anahtarı ve hash kayıtları. `USER_ACTION_REQUIRED` açık varsayılan iyi bir başlangıç. Release GitHub token’ını APK’ya koyma. Arşiv uyumsuzsa kurulum oturumu başlatma. [L-1]–[L-8]

**Güven seviyesi** Yüksek.

**Kaynaklar** [L-1] [L-2] [L-3] [L-4] [L-5] [L-6] [L-7] [L-8]

#### L kaynakları

- [L-1] Android `PackageInstaller.SessionParams`, API 31/34, targetSdk eşiği API 37’ye kadar. Erişim 3 Aralık 2026.
- [L-2] Android `PackageInstaller.Session` openWrite, fsync ve commit. Erişim 3 Aralık 2026.
- [L-3] Android `PackageInstaller` status ve onay Intent alanları. Erişim 3 Aralık 2026.
- [L-4] GitHub REST Releases, latest release. Erişim 3 Aralık 2026.
- [L-5] GitHub REST rate limits ve conditional requests. Erişim 3 Aralık 2026. [REST best practices](https://docs.github.com/en/rest/using-the-rest-api/best-practices-for-using-the-rest-api)
- [L-6] GitHub REST release assets, API **2026-03-10** ve `digest` alanı.
- [L-7] Android `PackageManager` kurulum kaynağı izni ve `SigningInfo`. Erişim 3 Aralık 2026. [SigningInfo](https://developer.android.com/reference/android/content/pm/SigningInfo)
- [L-8] Android developer verification ve 2026 rollout. Erişim 3 Aralık 2026. [Dağıtım FAQ](https://developer.android.com/developer-verification/guides/faq)

[L-1]: https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams
[L-2]: https://developer.android.com/reference/android/content/pm/PackageInstaller.Session
[L-3]: https://developer.android.com/reference/android/content/pm/PackageInstaller
[L-4]: https://docs.github.com/en/rest/releases/releases
[L-5]: https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api
[L-6]: https://docs.github.com/en/rest/releases/assets?apiVersion=2026-03-10
[L-7]: https://developer.android.com/reference/android/content/pm/PackageManager
[L-8]: https://developer.android.com/developer-verification

## M. Araç zinciri

### M1. Media3, Kotlin, Compose ve Android 17

**Kısa cevap**

3 Aralık 2026’da AndroidX tablosundaki stable **Media3 1.11.1** (10 Eylül), RC **1.12.0-rc01** (25 Kasım). Media3 **1.11.0** sürüm notu upstream Kotlin’in **2.0.20 → 2.2.0** yükseldiğini kaydediyor. Kotlin tüketicisi için 2.2 metadata’yı destekleyen toolchain seç. Ritimcraw’ın AGP 8.13 hattında **AGP 8.13.2 + Kotlin 2.3.21** uyumluluk denemesi iyi aday. API 37 ile derlemek ayrı AGP yükseltmesi gerektiriyor. [M-1]–[M-5]

**Ayrıntı**

| Alan | 2.0.21’den yükseltirken kontrol |
| --- | --- |
| Media3 artefaktları | 1.5.1, 19 Aralık 2024. En yeni stable’da görülen 2.2.0 upstream build değişikliği, Kotlin metadata’sı tüketen artefaktların alt toolchain uyumunu etkiler. Resmî sürüm notu tüm Java-only modüller için ayrı minimum Kotlin garantisi vermiyor. Ritimcraw’daki bağımlılık zincirini, kullanılan modüllerin AAR metadata’sını ve release R8 build’ini birlikte kontrol et. |
| Kotlin 2.2.x + AGP 8.13.x | Android R8 tablosunda 2.2 için gerekli R8 alt sınırı 8.10.21. JetBrains’in tam test edilen KGP 2.2.20–2.2.21 aralığında AGP üstü **8.11.1**. Bu yüzden 8.13 ile çalışsa bile 2.2.x resmi tam test bandı dışında kalıyor. |
| Kotlin 2.3.21 + AGP 8.13.2 | JetBrains KGP 2.3.20–2.3.21 için AGP 8.2.2–9.0.0 bandı listeliyor. Android tarafında 8.13.2’nin **R8 8.13.19** sürümü Kotlin 2.3’ü destekliyor, AGP 8.13 Gradle **8.13** ve JDK **17**. |
| Compose BOM 2024.09 | Runtime/UI kütüphane sürümlerini hizalar. Kotlin 2.0+ Compose compiler için `org.jetbrains.kotlin.plugin.compose` sürümü Kotlin’le aynı olmalı. BOM’u ayrı bir karar olarak tut. Yeni `media3-ui-compose` veya AndroidX transitive sürümleri seçilirse Gradle çözüm ağacını ve API uyumunu tekrar kontrol et. |
| KSP ve kapt | Upstream KSP1 kaldırılmış. KSP2 ve her annotation processor’ın uyumlu sürümü gerek. kapt için Kotlin sürümüne eşlenen plugin ve processor/generated-source testi. AGP 9 built-in Kotlin, `org.jetbrains.kotlin.android`, sourceSets/jvmTarget ve kapt konfigürasyonunda ayrı migrasyon gerektirir. |
| Android 17 | AGP 8.13 en çok **API 36.1** destekler. Resmî tablo **API 37.0 için en az AGP 9.1.1** gösteriyor. Android 17 cihazında çalışmak ile `compileSdk=37` ve `targetSdk=37` kullanmak ayrı kararlar. |

[M-1]–[M-8]

Yeni Media3’te **F3** için 1.9.0 `EditedMediaItem.Builder.setSpeed(SpeedProvider)` hız değişimini klip düzenleme API’sine taşır. **B2/F4** için `CompositionPlayer`, `MultipleInputVideoGraph.Factory` ile multi-sequence önizleme ve `DefaultVideoCompositor` referansı sağlar. RAW geliştirme, Bézier/reverse ve geçiş kuralları Ritimcraw’ın kendi zamanlayıcısı ve render grafiğinde tanımlanır. Transformer ve CompositionPlayer’a kendi application Looper’ından erişme kuralı geçerli. [M-1] [M-9] [M-10]

**Ritimcraw için öneri**

İki bağımsız derleme işi. İlkinde API 36 hattında **AGP 8.13.2 + Kotlin/Compose plugin 2.3.21**, KSP2/kapt ve stable Media3 **1.11.1** bağımlılıklarını test et. Oluşan release APK’da R8, JNI, mevcut preview/export, minSdk 34 ve Kotlin/Compose testlerini tamamla. İkincisinde API 37 gerekiyorsa AGP 9.1.1+ ve onun doğrulanan built-in Kotlin paketine geç. Media3’ün 1.9+ davranışından zaman eşleme ve kompozisyon test örnekleri al. Projenin ortak GLES/PCM yolunu sürdür. [M-1]–[M-10]

**Güven seviyesi** Yüksek ilan edilen sürüm ve araç uyumu için. Ritimcraw’ın tam Gradle bağımlılık kümesi bu çalışma kapsamında derlenmedi.

**Kaynaklar** [M-1] [M-2] [M-3] [M-4] [M-5] [M-6] [M-7] [M-8] [M-9] [M-10]

#### M kaynakları

- [M-1] AndroidX Media3 release notes, 1.5.1 (19 Aralık 2024), 1.11.0 Kotlin değişikliği (5 Ağustos 2026), 1.11.1 (10 Eylül 2026) ve 1.12.0-rc01 (25 Kasım 2026).
- [M-2] Android AGP/D8/R8 Kotlin uyum tablosu. Erişim 3 Aralık 2026.
- [M-3] Android Gradle Plugin 8.13 release notes, 8.13.2 / R8 8.13.19. Erişim 3 Aralık 2026.
- [M-4] JetBrains KGP Gradle/AGP destek aralıkları. Erişim 3 Aralık 2026.
- [M-5] Android SDK → minimum AGP tablosu, API 37.0. Erişim 3 Aralık 2026.
- [M-6] Compose BOM ve Kotlin Compose compiler açıklaması. Erişim 3 Aralık 2026.
- [M-7] Google KSP upstream, KSP1 durumu ve gereksinimler. Erişim 3 Aralık 2026.
- [M-8] AGP built-in Kotlin migrasyonu. Erişim 3 Aralık 2026. [JetBrains kapt](https://kotlinlang.org/docs/kapt.html)
- [M-9] Android Developers Blog, Media3 **1.9.0** hız ve CompositionPlayer özellikleri. 2025.
- [M-10] Media3 CompositionPlayer önizleme API rehberi. Erişim 3 Aralık 2026.

[M-1]: https://developer.android.com/jetpack/androidx/releases/media3
[M-2]: https://developer.android.com/build/kotlin-support
[M-3]: https://developer.android.com/build/releases/agp-8-13-0-release-notes
[M-4]: https://kotlinlang.org/docs/gradle-configure-project.html
[M-5]: https://developer.android.com/build/releases/about-agp
[M-6]: https://developer.android.com/develop/ui/compose/bom
[M-7]: https://github.com/google/ksp/blob/main/README.md
[M-8]: https://developer.android.com/build/migrate-to-built-in-kotlin
[M-9]: https://developer.android.com/blog/posts/media3-whats-new
[M-10]: https://developer.android.com/media/media3/transformer/compositionplayer

## Ritimcraw için karar özeti

Zorluk tahminleri mevcut GLES/JNI ve Kotlin timeline çekirdeği üzerine ek geliştirme içindir. **S** sınırlı entegrasyon, **M** bir alt sistem, **L** birkaç alt sistem ve cihaz doğrulaması, **XL** model/codec veya pipeline ile yüksek belirsizlik.

| Özellik | Önerilen teknik yol | En büyük risk | Cihazda ölçülecek şey | Zorluk |
| --- | --- | --- | --- | :---: |
| F1 · Geçişler | İki source texture, ortak GLES fragment pass, geçiş için decoder pre-roll. Önce fade/wipe/push/iris, sonra luma/blur/whip. | İkinci HDR decoder’ın zamanında kare verememesi, ağır çok örnekli efekt. | 2×HEVC Main10 UHD30/60, ilk kare p95, blend pass p95 ve drop. | L |
| F2 · Animasyonlu metin | StaticLayout + kırpılmış sprite cache, GL transform/blur, ICU grafem ve bidi maskeleme. | Ligatür/reveal, renkli emoji ve HDR grafik beyazı. | 4K upload/fence p95, karma dil/emoji layout, 203 nit renk rampası. | M |
| F3 · Zaman yeniden eşleme | Signed speed integral, ortak A/V eşleme, Sonic ve nearest/blend. Reverse için GOP tamponu, ara kare offline kalite opsiyonu. | Long-GOP ters erişim, AV drift, uç hız transients ve devamlı ara kare maliyeti. | Reverse GOP bellek/p95 seek, 48 kHz drift, hız rampası artefaktı, 1080p offline VFI süresi. | XL |
| F4 · Çok katman | Zaman damgalı decoder pool, scene-linear premultiplied GL kompozisyon. Sanatsal blend için sürümlenmiş bounded görünüm uzayı. | Codec/GPU ortak bütçesi ve HDR mod semantiği. | 4×1080p30, iki HDR layer, 1 üstü/range ramp, ısınmış GPU p95. | L |
| F5 · DCP | DNG 1.7.1 matrisler, iki/üç aydınlatıcı, direct HSV shader. Kreatif look ayrı görünüm. | Yanlış lens/ROM/mode profili veya hatalı CCT, ileri tag uyumu. | Xiaomi 15 Ultra lens başına ColorChecker, HueSatMap seam/encoding ve SDK reference farkı. | L |
| F6 · CinemaDNG import | SAF toplu indeks, native FD prefetch, uncompressed ve LJ92 CFA/LinearRaw ilk kapsam. BWF match. | Binlerce küçük dosyanın açılması, codec/IFD varyantları ve eksik kare. | 10.000 dosyada indeks süreleri, open/read/decode p95, 4K24–60 ve ses offset’i. | L |
| F7 · ML NR | LiteRT 2.4.1 GPU + SSBO, FP16 RGB residual model, daha sonra RAW/QNN/NeuroPilot prototipi. | Ağırlık lisansı, HDR nicemleme, flicker ve delegate fallback. | E2E inference p95, peak RAM ve termal yük, RAW/film grade gürültü ve flicker. | XL |
| F8 · ProRes/APV | FFmpeg 422 HQ MOV ve gerekirse 4444. APV API 36 hardware probe, OpenAPV offline fallback. | 10-bit 4:2:2 renk ve encoder/muxer uyumu, sürdürülen CPU/disk. | S26 Ultra ve Xiaomi 17 Ultra Surface/P210→APV decode-back, ARM64 ProRes 4K fps, NLE renk/ses. | XL |
| F9 · HDR still | Ultra HDR çift metadata + kontrollü SDR/HDR rendition. Sonra 10-bit AVIF, opsiyonel JXL. | Renderer veya galeri metadata’yı yanlış yorumlayabilir. | HDR/SDR exact ramp ve gain map, AVIF bit derinliği/transfer, galeri paylaşım yolu. | M |
| F10 · Stacking | Önce 8 kare CFA-aware hizalama, noise-weighted fusion ve 16-bit CFA DNG. İleri LinearRaw/float opsiyonu. | Hareket ghosting ve yanlış CFA fazı. | 8/16 ×12 MP aşama süreleri, bellek, hareket/nötr kalite, masaüstü RAW uyumu. | XL |
| F11 · Güncelleme | GitHub stable release, hash + signer doğrulaması ve PackageInstaller sistem onayı. | Signing key/lineage, farklı installer ve OS onay durumu. | API 34–37 başarı/ret, upgrade sonrası veri, kesinti ve geçersiz dosya. | S |


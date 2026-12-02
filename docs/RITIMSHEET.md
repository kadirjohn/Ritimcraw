# RitimSheet — Ritimcraw'ın ortak sheet kabuğu

WP 2.1. Tüm seçici ve form pencereleri alttan açılan **tek** kabuğu kullanır
(sahip kuralı: seçici/form = alttan sheet; yalnızca kısa onaylar —
silme, "aynı klip zaten var" — `AlertDialog` kalır).

Dosyalar:

| Dosya | İçerik |
|---|---|
| `ui/components/RitimSheet.kt` | Compose kabuğu: `RitimSheet`, `RitimSheetNav`, `RitimSheetTrigger` |
| `ui/components/RitimSheetState.kt` | Saf Kotlin kararlar: `RitimSheetPages` (sayfa yığını), `RitimSheetDismiss` (kapanma tablosu), `RitimSheetLayout` (boyut kipleri) |

Kabuk Material 3 `ModalBottomSheet` üstündedir; yüzey, şekil ve scrim
varsayılanları kütüphane export sheet'iyle aynıdır (yeni renk yok).

## Kabuğun verdikleri

- **Başlık satırı** + görünür **Kapat (X)**; alt sayfada ayrıca **Geri oku**.
  Sürükleme tutamacı tek başına çıkış yolu sayılmaz.
- **Sayfa yığını:** alt sayfa aynı sheet içinde kayarak açılır. Sistem geri
  tuşu / geri oku bir üst sayfaya döner; yalnız kök sayfada geri sheet'i kapatır.
  Yığın `rememberSaveable` (döndürmede açık alt sayfa korunur).
- **Sabit alt eylem çubuğu** (`footer`): gövde kayarken çubuk sabit kalır.
- **Insets tek sahip:** IME (klavye) ve yan inset'leri kabuk uygular; durum/gezinme
  çubuklarını M3 sheet'i uygular. **İçerik kendi `imePadding()` /
  `navigationBarsPadding()` / `windowInsetsPadding()` çağrısını eklemez**
  (çift inset). Kaynak testi (`RitimSheetSourceGuardTest`) taşınan sheet'lerde bunu denetler.
- **Kirli form koruması:** `dirty = true` iken sürükle-kapat, scrim, geri, X →
  "Değişiklikler atılsın mı?" onayı (kısa `AlertDialog`). Temizken doğrudan kapanır.
  Alt sayfada geri her zaman sayfa çıkarır (kirli bayrağı SHEET'ten çıkışı korur).
- **Odak geri dönüşü:** `RitimSheetTrigger` verilirse sheet kalkınca giriş
  odağı açan öğeye döner (en iyi çaba).
- **Boyut kipleri** (`RitimSheetSize`): `Compact` (içerik kadar), `Tall`
  (pencerenin %85'i; 480dp'den kısa pencerede otomatik `Full`), `Full`.
  Genişlik üst sınırı 640dp (tablet/yatay).

## Kapanma tablosu (`RitimSheetDismiss.decide`)

| Kaynak | Alt sayfa açık | Kök, temiz | Kök, kirli |
|---|---|---|---|
| Sistem geri | sayfayı kapat | kapat | onay sor |
| Geri oku (başlık) | sayfayı kapat | — (gösterilmez) | — |
| X düğmesi | kök gibi | kapat | onay sor |
| Scrim / sürükle | kök gibi | kapat | onay sor |

`dismissEnabled = false` (kayıt/içe aktarma sürerken): tüm kapatmalar yok sayılır;
yalnız alt sayfada geri yine sayfa çıkarır.

## API

```kotlin
@Composable
fun RitimSheet(
    title: String,                       // kök sayfa başlığı (+ ekran okuyucu bölme başlığı)
    onDismiss: () -> Unit,               // sheet kapandı (X, geri, scrim, sürükle, onaylanan atma)
    modifier: Modifier = Modifier,
    size: RitimSheetSize = RitimSheetSize.Compact,
    dirty: Boolean = false,              // kaydedilmemiş düzenleme var mı
    dismissEnabled: Boolean = true,
    nav: RitimSheetNav = rememberRitimSheetNav(),
    pageTitle: @Composable (String) -> String = { title },   // alt sayfa başlığı (anahtara göre)
    trigger: RitimSheetTrigger? = null,
    footer: (@Composable RowScope.(page: String?) -> Unit)? = null,
    footerOn: (page: String?) -> Boolean = { true },
    content: @Composable ColumnScope.(page: String?) -> Unit,   // page == null → kök
)
```

- `content` kabuğun kaydırılabilir gövdesinin içindedir; **kendi dikey
  scroll'unu ekleme**.
- `onDismiss` hiçbir şeyi kaydetmez. Kaydet düğmesi kendi işini yapar, sonra
  çağıranın "sheet'i göster" bayrağını kapatır.
- `Cancel` gibi açık "vazgeç" düğmeleri `onDismiss`'i doğrudan çağırır
  (yazarın kendi atma kararı; onay sorulmaz).

## Örnek 1 — tek sayfalık form (Kaydet / İptal, kirli koruması)

```kotlin
@Composable
fun RenameSheet(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial) }
    RitimSheet(
        title = stringResource(R.string.rename_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        dirty = name != initial,                       // sürükle/scrim/geri/X onay sorar
        footer = {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            TextButton(onClick = { onSave(name) }) { Text(stringResource(R.string.save)) }
        },
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            modifier = Modifier.fillMaxWidth().padding(16.dp),   // imePadding EKLEME: kabuk sahip
        )
    }
}
```

## Örnek 2 — alt sayfalı seçici

```kotlin
@Composable
fun FrameRateSheet(current: Int, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    val nav = rememberRitimSheetNav()
    RitimSheet(
        title = stringResource(R.string.settings_title),
        onDismiss = onDismiss,
        nav = nav,
        pageTitle = { key -> if (key == "fps") stringResource(R.string.fps) else stringResource(R.string.settings_title) },
    ) { page ->
        when (page) {
            null -> SettingRow(stringResource(R.string.fps), "$current") { nav.push("fps") }
            "fps" -> listOf(24, 30, 60).forEach { fps ->
                OptionRow(title = "$fps", selected = fps == current) {
                    onPick(fps)
                    nav.reset()                        // seçimden sonra kök listeye dön
                }
            }
        }
    }
}
```

Sayfa anahtarları kısa, sabit dizgelerdir (kayıtlı durumda saklanır). Eski
bir sürümden kalan bilinmeyen anahtarı kök sayfaya düşüren bir `fromKey`
yardımcısı yazın (bkz. `SettingsPage.fromKey` in `TimelineSettingsSheet.kt`).

## Örnek 3 — odak geri dönüşü

```kotlin
val trigger = rememberRitimSheetTrigger()
Button(onClick = { open = true }, modifier = Modifier.ritimSheetTrigger(trigger)) { /* ... */ }
if (open) RitimSheet(title = "…", onDismiss = { open = false }, trigger = trigger) { /* ... */ }
```

## Taşınanlar (WP 2.1)

`TimelineSettingsSheet` (Compact, 3 alt sayfa), `CaptionSheet` (Tall, sabit
Kaydet/İptal çubuğu, `CaptionSheetState.isDirty` ile kirli koruması),
`AudioSettingsSheet` (Compact; her eylem anında kaydeder → asla kirli değil),
tek klip paylaşım sheet'i ("Editörde aç / Timeline'a ekle"), çoklu paylaşım onay
sheet'i (önizleme şeridi + Kitaplığa ekle / İptal).

## Yeni sheet'ler

- WP 2.3 medya paneli (tür seçici Compact + panel Tall) — [MEDIA_PANEL.md](MEDIA_PANEL.md).
- WP 2.4 proje oluşturma sheet'i (Tall, kirli koruma, sabit "Oluştur"; video seçimi sırasında yerini
  panele bırakır, üst üste iki sheet açılmaz) — [CREATE_PROJECT.md](CREATE_PROJECT.md).

## Taşınmayanlar ve nedeni

- `ui/editor/PanelSheet.kt`: bir sheet değil; editörün sürüklenebilir
  ayar panelinin çapa/yükseklik matematiği (modal değil, düzenin parçası).
- `EditorTopBar` export sheet'i (`ExportSettingsPanel`) ve editörün diğer iki/üç
  `ModalBottomSheet`'i: kendi sayfa yığını + sabit eylemle çalışan, sahibin
  referans görünümü olan ve başka WP'lerin elindeki kütüphane editörü yüzeyi;
  riskli, bu WP'de dokunulmadı. `RitimSheetSourceGuardTest` bu kalanları sabitler;
  yeni `ModalBottomSheet(` kullanımı test kırar.
- Kısa onaylar (silme, "aynı klip zaten var", özel çözünürlük girişi) `AlertDialog` kalır.
  `TimelineAddDialog` WP 2.3'te kaldırıldı: yerine medya paneli (tür seçici Compact + panel Tall
  `RitimSheet`, `docs/MEDIA_PANEL.md`).

## Cihazda doğrulanacaklar

Görsel doğruluk (yüzey/şekil/scrim aynılığı, başlık satırı yüksekliği), klavye
açılınca alt eylem çubuğunun klavye üstünde kalması (yatay dahil), Tall/Full
yükseklikleri, scrim/sürükle ile kirli form onayı, sistem geri jesti (predictive
back), TalkBack odak geri dönüşü ve başlık duyurusu.

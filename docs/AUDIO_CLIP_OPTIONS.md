# Ritimcraw — Ses klibi seçenekleri ve ses ekleme (WP 4.6, 4.3)

Ses semantiği ve "Sesi ayır" kuralı: `docs/PREVIEW_AUDIO.md` §8.4.

## Ses klibi araç çubuğu

Ses şeridindeki bir klibe dokununca **ayrı araç çubuğu** (`TimelineToolbarModel`, `State.audioClip`):

| Araç | Davranış |
| --- | --- |
| Seviye / Pan / Fade in / Fade out | Compact `RitimSheet`'te tek kaydırıcı (`AudioParamSheet`). Seviye ±24 dB (0,5), pan L100..R100 (0,05), fade 0–5000 ms (10). Bırakınca **tek yazma** → klibin `AudioClip` satırı; çift dokunuş = sıfırla. Hız bilinmiyorsa (yeni satır, AUD-06) devre dışı + ipucu |
| Ayır | yalnız bağlı çiftte (`TimelineEdit.DetachAudio`) — video klibin çubuğunda da var |
| Kaynağı değiştir | medya paneli **Ses** filtresi, **tek seçim** (`single`); aynı yuva, yeni dosya baştan, yeni dosya kısaysa kısalır (`ReplaceAudioSource`). Bağlı yarıysa önce ayrılır. Ayar satırı korunur, kaynağı/hızı güncellenir |
| Şerit | çakışmasız başka ses şeridine taşı (`AudioClipOptions.moveTargets`); yalnız uygun şerit varsa görünür |
| Böl / Sil / Ekle | bağlı yarıda çifte uygulanır |

Video klibin "Ses" aracı artık sheet açmaz: **ses yarısını seçer** (ses çubuğu açılır).

## Geri alma

`EditJournal` timeline düzenlemelerini ve ses satırı yazmalarını **tek sırada** tutar: bir kaydırıcı
sürüklemesi = bir adım (önce/sonra anlık görüntüsü), geri/ileri ilgili depoya uygulanır. Split'in satır
mirası (`afterSplit`) ayrı adım değildir.

## Ses ekleme

Ses şeridi başlığı → menü (`TrackMenuSheet`) → **Ses ekle**: medya paneli Ses filtresi; seçilenler **o şeride**,
playhead'den itibaren ilk boş yere (`MediaPanelPlanner.plan(targetTrackId=…)`). Sanal satır aynı adımda gerçek
şeride dönüşür. Araç çubuğundaki genel Ekle eski kuralla (herhangi bir ses şeridi) çalışır.

## Test

`ClipAudioLinkTest` (3): Ayır sonrası tek ses + kaydet/yükle + şerit taşıma; bağlı çift birlikte
taşı/trim/böl/çoğalt/sil + kilit; parametre yazma = plan değerleri + tek geri alma adımı.

## Cihazda bakılacaklar (doğrulanmadı)

Kaydırıcı hissi ve sheet yüksekliği; seviye/pan/fade'in duyulması (önizleme = export); Ayır sonrası çift ses
olmaması; Kaynağı değiştir'de tek seçim; menüden Ses ekle'nin doğru şeride düşmesi; ikonların okunurluğu.

package com.ritim.ritimcraw.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.AndroidUriResolver
import com.ritim.ritimcraw.film.FilmPackStore
import com.ritim.ritimcraw.ui.components.ArrowBack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One third-party component shown on the Licenses page: [name] and [license]
 * (an SPDX-style identifier) match a part A entry of the repository NOTICE
 * verbatim; [textFile] is the repository path of the full license text.
 */
data class LicenseEntry(
    val name: String,
    val license: String,
    val note: String,
    val url: String = "",
    val textFile: String,
)

/**
 * Every third-party component compiled into the APK — exactly NOTICE part A,
 * same order (LicensesNoticeConsistencyTest). Repository-only material
 * (NOTICE part B) is not listed: it is not in the app. Static text, no
 * dependency: names and license identifiers are not localized.
 */
val LicenseEntries: List<LicenseEntry> = listOf(
    LicenseEntry("motioncam-decoder", "Apache-2.0", "", "github.com/mirsadm/motioncam-decoder", "third_party/motioncam-decoder/LICENSE"),
    LicenseEntry("nlohmann/json 3.11.3", "MIT", "Copyright (c) 2013-2023 Niels Lohmann", "github.com/nlohmann/json", "licenses/MIT.txt"),
    LicenseEntry("simde", "MIT", "Copyright (c) SIMDe contributors", "github.com/simd-everywhere/simde", "licenses/MIT.txt"),
    LicenseEntry("vqf", "MIT", "Copyright (c) 2021 Daniel Laidig", "github.com/dlaidig/vqf", "third_party/vqf/LICENSE"),
    LicenseEntry("OpenDRT 1.1.0 (C++ port)", "GPL-3.0-or-later", "Jed Smith", "github.com/jedypod/open-display-transform", "licenses/GPL-3.0.txt"),
    LicenseEntry("Color node arithmetic (port)", "GPL-3.0-only", "Port from the owner's sibling project", "", "licenses/GPL-3.0.txt"),
    LicenseEntry("audio-dsp (C++ port)", "MIT OR Apache-2.0", "Port from the owner's sibling project (clean-room)", "", "licenses/MIT.txt"),
    LicenseEntry("LLVM libc++ / libc++abi", "Apache-2.0 WITH LLVM-exception", "Android NDK C++ runtime", "github.com/llvm/llvm-project", "licenses/LLVM-exception.txt"),
    LicenseEntry("colour-science constants", "BSD-3-Clause", "Copyright 2013 Colour Developers", "github.com/colour-science/colour", "licenses/BSD-3-Clause.txt"),
    LicenseEntry("AgX minimal fit (constants)", "MIT", "Benjamin Wrensch", "", "licenses/MIT.txt"),
    LicenseEntry("Camera log and gamut constants", "published specifications", "Xiaomi Mi-Log, Samsung Log, Apple Log, Blackmagic DWG/DI, ACES", "", "NOTICE"),
    LicenseEntry("AndroidX and Jetpack Compose", "Apache-2.0", "The Android Open Source Project", "developer.android.com/jetpack/androidx", "LICENSE"),
    LicenseEntry("Media3 1.5.1", "Apache-2.0", "The Android Open Source Project", "github.com/androidx/media", "LICENSE"),
    LicenseEntry("Guava, Kotlin, kotlinx-coroutines", "Apache-2.0", "", "", "LICENSE"),
    LicenseEntry("Material Symbols", "Apache-2.0", "Google", "github.com/google/material-design-icons", "LICENSE"),
    LicenseEntry("Inter 4.1 (variable font, glyph outline)", "OFL-1.1", "Copyright (c) 2016 The Inter Project Authors", "github.com/rsms/inter", "licenses/OFL-1.1.txt"),
    LicenseEntry("Sonic (float adaptation)", "Apache-2.0", "Copyright 2010, 2011 Bill Cox", "github.com/waywardgeek/sonic", "third_party/sonic/LICENSE"),
    LicenseEntry("FFmpeg 8.0.4 (minimal build)", "LGPL-2.1-or-later", "The FFmpeg developers; libavcodec, libavformat, libavutil (ProRes export)", "ffmpeg.org", "third_party/ffmpeg-min/LICENSE.LGPL"),
    LicenseEntry("LiteRT 2.4.1 runtime (prebuilt)", "Apache-2.0", "Google LLC; includes TensorFlow Lite, XNNPACK (BSD), Abseil, FlatBuffers (ML noise reduction)", "github.com/google-ai-edge/LiteRT", "third_party/litert/LICENSE"),
    LicenseEntry("OpenAPV 1.1.3.0", "BSD-3-Clause", "Samsung Electronics Co., Ltd. (software APV export)", "github.com/AcademySoftwareFoundation/openapv", "third_party/openapv/LICENSE"),
)

/** One installed film pack's license record, as the Licenses page shows it (WP 7.4). */
data class FilmPackLicenseRow(
    val title: String,
    val source: String,
    val licenses: List<String>,
)

/** The rows for [packs] — manifest data only; empty list = the section is hidden. */
fun filmPackLicenseRows(packs: List<FilmPackStore.Entry>): List<FilmPackLicenseRow> = packs.map { e ->
    val m = e.manifest
    val src = buildString {
        append(m.source.url)
        append(" @ ").append(m.source.commit.take(12))
        m.source.version?.takeIf { it.isNotEmpty() }?.let { append(" (").append(it).append(')') }
    }
    FilmPackLicenseRow(
        title = "${m.packId} ${m.packVersion}",
        source = src,
        licenses = m.licenses.map { l -> l.appliesTo?.takeIf { it.isNotEmpty() }?.let { "${l.name} — $it" } ?: l.name },
    )
}

@Composable
fun LicensesScreen(onBack: () -> Unit) {
    BackHandler { onBack() }
    // Installed film packs (not in the APK, so not in NOTICE): read the
    // store's manifests off the main thread; no pack = no section.
    val context = LocalContext.current
    val filmPacks by produceState(initialValue = emptyList<FilmPackLicenseRow>()) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                // (2026-12-05 fix) Ensure the built-in pack is installed even if
                // LicensesScreen is opened before the Film panel (or immediately
                // on cold boot); builtinLock serializes with MainActivity startup.
                val store = FilmPackStore.withAssets(context, AndroidUriResolver(context))
                store.installBuiltin()
                filmPackLicenseRows(store.list().packs)
            }.getOrDefault(emptyList())
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = ArrowBack,
                    contentDescription = stringResource(R.string.settings_back),
                    modifier = Modifier.size(24.dp),
                )
            }
            Text(
                text = stringResource(R.string.settings_licenses),
                style = MaterialTheme.typography.headlineSmall,
            )
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = stringResource(R.string.settings_licenses_intro),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            items(LicenseEntries) { e ->
                Column {
                    Text(e.name, style = MaterialTheme.typography.titleMedium)
                    Text(e.license, style = MaterialTheme.typography.bodyMedium)
                    if (e.note.isNotEmpty()) {
                        Text(e.note, style = MaterialTheme.typography.bodySmall)
                    }
                    if (e.url.isNotEmpty()) {
                        Text(e.url, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (filmPacks.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.settings_licenses_film_packs),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    Text(
                        text = stringResource(R.string.settings_licenses_film_packs_note),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                items(filmPacks) { p ->
                    Column {
                        Text(p.title, style = MaterialTheme.typography.titleMedium)
                        for (l in p.licenses) Text(l, style = MaterialTheme.typography.bodyMedium)
                        Text(p.source, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

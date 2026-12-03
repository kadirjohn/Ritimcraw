package com.ritim.ritimcraw.ui.editor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.CameraProfileInfo
import com.ritim.ritimcraw.data.grade2.InputProfileSpec
import com.ritim.ritimcraw.ui.components.ChevronRight
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.components.RitimSheetTrigger
import com.ritim.ritimcraw.ui.components.ritimSheetTrigger
import com.ritim.ritimcraw.util.Format

/**
 * Pure formatting of the `unsupported` bitmask from `rawedit::DcpProfile` into
 * the feature names shown in the sheet's warning line (WP 6.5).
 */
internal fun unsupportedDcpFeatureNames(mask: Int): String {
    val names = ArrayList<String>(4)
    if ((mask and CameraProfileInfo.UNSUPPORTED_RGB_TABLES) != 0) names.add("RGBTables")
    if ((mask and CameraProfileInfo.UNSUPPORTED_PGTM) != 0) names.add("ProfileGainTableMap")
    if ((mask and CameraProfileInfo.UNSUPPORTED_PGTM2) != 0) names.add("ProfileGainTableMap2")
    if ((mask and CameraProfileInfo.UNSUPPORTED_HDR_OVERRANGE) != 0) names.add("HDR overrange")
    return names.joinToString(", ")
}

/**
 * Compact clickable row above the Light tab showing the active camera profile
 * ("Embedded (camera)" or the selected imported DCP name) and opening
 * [CameraProfileSheet] on tap (WP 6.5).
 */
@Composable
fun CameraProfileRow(
    selected: InputProfileSpec?,
    profiles: List<CameraProfileInfo>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trigger: RitimSheetTrigger? = null,
) {
    val activeLabel = if (selected == null) {
        stringResource(R.string.camera_profile_embedded)
    } else {
        profiles.find { it.id == selected.id }?.name
            ?: stringResource(R.string.camera_profile_missing, selected.id.take(8))
    }
    val rowMod = if (trigger != null) modifier.ritimSheetTrigger(trigger) else modifier
    Surface(
        modifier = rowMod
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.camera_profile_row_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = activeLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Bottom sheet for choosing, importing, deleting, and configuring DCP camera
 * profiles (WP 6.5, built on the shared [RitimSheet] shell).
 */
@Composable
fun CameraProfileSheet(
    profiles: List<CameraProfileInfo>,
    selected: InputProfileSpec?,
    clipCameraModel: String?,
    importError: String?,
    onSelect: (InputProfileSpec?) -> Unit,
    onImport: () -> Unit,
    onDelete: (CameraProfileInfo) -> Unit,
    onDismiss: () -> Unit,
    trigger: RitimSheetTrigger? = null,
) {
    val sorted = remember(profiles, clipCameraModel) {
        profiles.sortedWith(
            compareByDescending<CameraProfileInfo> { it.matchesCamera(clipCameraModel) }
                .thenBy { it.name.lowercase() },
        )
    }
    val selectedProfile = remember(profiles, selected) {
        selected?.let { s -> profiles.find { it.id == s.id } }
    }

    RitimSheet(
        title = stringResource(R.string.camera_profile_sheet_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        trigger = trigger,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onImport,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.camera_profile_import), maxLines = 1)
            }

            if (!importError.isNullOrBlank()) {
                Text(
                    text = stringResource(R.string.camera_profile_import_failed, importError),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            // Embedded (camera) default option
            ProfileChoiceRow(
                title = stringResource(R.string.camera_profile_embedded),
                subtitle = stringResource(R.string.camera_profile_embedded_hint),
                selected = selected == null,
                matchesCamera = false,
                onClick = { onSelect(null) },
                onDelete = null,
            )

            HorizontalDivider()

            if (sorted.isEmpty()) {
                Text(
                    text = stringResource(R.string.camera_profile_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                )
            } else {
                for (profile in sorted) {
                    val isSelected = selected?.id == profile.id
                    val illumLabel = if (profile.illuminants == 1) {
                        stringResource(R.string.camera_profile_illuminant_one)
                    } else {
                        stringResource(R.string.camera_profile_illuminants_many, profile.illuminants)
                    }
                    val subtitle = if (profile.uniqueCameraModel.isNotBlank()) {
                        "${profile.uniqueCameraModel} · $illumLabel"
                    } else {
                        illumLabel
                    }
                    val deleteDesc = stringResource(R.string.camera_profile_delete_desc, profile.name)
                    ProfileChoiceRow(
                        title = profile.name,
                        subtitle = subtitle,
                        selected = isSelected,
                        matchesCamera = profile.matchesCamera(clipCameraModel),
                        onClick = {
                            if (!isSelected) {
                                onSelect(
                                    InputProfileSpec(
                                        id = profile.id,
                                        look = false,
                                        tone = false,
                                        exposureOffset = true,
                                    ),
                                )
                            }
                        },
                        onDelete = { onDelete(profile) },
                        deleteDesc = deleteDesc,
                    )
                }
            }

            // Options and warnings for the currently selected imported profile
            if (selected != null && selectedProfile != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    text = stringResource(R.string.camera_profile_options_heading),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                if (selectedProfile.hasUnsupportedFeatures) {
                    val names = unsupportedDcpFeatureNames(selectedProfile.unsupported)
                    WarningBanner(
                        text = stringResource(R.string.camera_profile_unsupported_warning, names),
                    )
                }

                if (selectedProfile.embedPolicy >= 3) {
                    WarningBanner(
                        text = stringResource(R.string.camera_profile_embed_policy_no_copy),
                    )
                }

                ProfileOptionSwitch(
                    label = stringResource(R.string.camera_profile_opt_look),
                    subtitle = if (selectedProfile.hasLook) null else stringResource(R.string.camera_profile_opt_look_absent),
                    checked = selected.look && selectedProfile.hasLook,
                    enabled = selectedProfile.hasLook,
                    onCheckedChange = { onSelect(selected.copy(look = it)) },
                )

                ProfileOptionSwitch(
                    label = stringResource(R.string.camera_profile_opt_tone),
                    subtitle = if (selectedProfile.hasTone) null else stringResource(R.string.camera_profile_opt_tone_absent),
                    checked = selected.tone && selectedProfile.hasTone,
                    enabled = selectedProfile.hasTone,
                    onCheckedChange = { onSelect(selected.copy(tone = it)) },
                )

                val evSubtitle = if (selectedProfile.baselineExposureOffset != 0f) {
                    stringResource(
                        R.string.camera_profile_opt_exposure_offset_value,
                        Format.formatEv(selectedProfile.baselineExposureOffset),
                    )
                } else {
                    null
                }
                ProfileOptionSwitch(
                    label = stringResource(R.string.camera_profile_opt_exposure_offset),
                    subtitle = evSubtitle,
                    checked = selected.exposureOffset,
                    enabled = true,
                    onCheckedChange = { onSelect(selected.copy(exposureOffset = it)) },
                )
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ProfileChoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    matchesCamera: Boolean,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
    deleteDesc: String = "",
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            // WP 13.5: selectable, so TalkBack reads the radio's selected state.
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (matchesCamera) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.camera_profile_match_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        maxLines = 1,
                    )
                }
            }
        }
        if (onDelete != null) {
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = deleteDesc,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun ProfileOptionSwitch(
    label: String,
    subtitle: String?,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            // WP 13.5: toggleable, so TalkBack reads on / off (the subtitle says why when disabled).
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
    }
}

@Composable
private fun WarningBanner(text: String) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}

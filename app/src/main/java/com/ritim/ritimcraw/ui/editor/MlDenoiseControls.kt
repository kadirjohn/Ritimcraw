package com.ritim.ritimcraw.ui.editor

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.ml.MlModelCatalog
import com.ritim.ritimcraw.ml.MlModelController
import com.ritim.ritimcraw.ml.MlModelState
import kotlin.math.roundToInt

/** WP 11.3: the installed model every ML control uses (the first installed catalogue entry), or null. */
@Composable
internal fun rememberMlModelId(): String? {
    val context = LocalContext.current
    val controller = remember { MlModelController.get(context) }
    val states by controller.states.collectAsState()
    return MlModelCatalog.entries.firstOrNull { states[it.id] is MlModelState.Installed }?.id
}

/**
 * WP 11.3: the one ML noise reduction control — a switch row and, while on, the strength slider. With no
 * model installed ([modelReady] false) the whole control is shown disabled with the Settings → AI models
 * hint (the WP 11.2 rule), never hidden.
 */
@Composable
internal fun MlDenoiseControls(
    title: String,
    hint: String?,
    on: Boolean,
    onOn: (Boolean) -> Unit,
    strength: Float,
    onStrength: (Float) -> Unit,
    modelReady: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).alpha(if (modelReady) 1f else 0.5f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                if (hint != null) {
                    Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // WP 13.5: the switch carries the row's name and, while disabled, why.
            val noModel = stringResource(R.string.ml_nr_no_model)
            val switchA11y = if (modelReady) title else stringResource(R.string.a11y_disabled_reason, title, noModel)
            Switch(
                checked = on && modelReady,
                onCheckedChange = onOn,
                enabled = modelReady,
                modifier = Modifier.semantics { contentDescription = switchA11y },
            )
        }
        if (!modelReady) {
            Text(
                stringResource(R.string.ml_nr_no_model),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (on) {
            val label = stringResource(R.string.ml_nr_strength, (strength * 100f).roundToInt())
            Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            val strengthValue = stringResource(R.string.a11y_value_percent, (strength * 100f).roundToInt())
            Slider(
                value = strength,
                onValueChange = onStrength,
                valueRange = 0.05f..1f,
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = title
                    stateDescription = strengthValue
                },
            )
        }
    }
}

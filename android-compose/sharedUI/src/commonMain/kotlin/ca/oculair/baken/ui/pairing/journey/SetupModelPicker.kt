package ca.oculair.baken.ui.pairing.journey

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.ui.components.foundation.LettaCard
import ca.oculair.baken.ui.components.picker.LettaPickerSearchField
import ca.oculair.baken.ui.components.picker.PickerSearch
import ca.oculair.baken.ui.modelcontrol.ModelControlStrings
import ca.oculair.baken.ui.scroll.WheelColumn
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles

@Composable
internal fun SetupModelPicker(models: List<SetUpModel>, choose: (SetUpModel) -> Unit) {
    var query by remember { mutableStateOf("") }
    val matches = remember(models, query) {
        val needle = query.trim()
        models.filter { it.name.contains(needle, ignoreCase = true) || it.id.contains(needle, ignoreCase = true) }
    }
    LettaPickerSearchField(
        query, { query = it }, PickerSearch(ModelControlStrings.SEARCH_MODELS, autoFocus = false),
        Modifier.testTag("setup_search"),
    )
    if (matches.isEmpty()) Hint(ModelControlStrings.noMatch(query.trim()))
    WheelColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = LettaDimens.Pane.modalMaxHeight / 2).testTag("setup_models"),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        items(matches, key = { it.id }) { model ->
            LettaCard(onClick = { choose(model) }, modifier = Modifier.fillMaxWidth().testTag("setup_model_${model.id}")) {
                Column(Modifier.padding(LettaDimens.Space.md)) {
                    Text(model.name, style = LettaTextStyles.titleSemibold)
                    if (model.name != model.id) Text(model.id, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

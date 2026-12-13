package com.lxseek.chat.ui.chat.bottombar

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lxseek.chat.R

internal enum class StockScreenshotRecipe(
    @StringRes val title: Int,
    @StringRes val task: Int,
) {
    CHART(R.string.stock_recipe_chart, R.string.stock_recipe_chart_task),
    HOLDINGS(R.string.stock_recipe_holdings, R.string.stock_recipe_holdings_task),
    COMPARE(R.string.stock_recipe_compare, R.string.stock_recipe_compare_task),
}

internal fun stockDraftPromptSuffix(draftLength: Int, prompt: String): String =
    if (draftLength == 0) prompt else "\n\n$prompt"

@Composable
internal fun StockScreenshotRecipes(
    hasImageAttachment: Boolean,
    onAppendPrompt: (String) -> Unit,
) {
    var selectedRecipe by rememberSaveable { mutableStateOf<String?>(null) }
    HorizontalDivider()
    Text(stringResource(R.string.stock_recipe_title), style = MaterialTheme.typography.titleMedium)
    if (!hasImageAttachment) {
        Text(
            stringResource(R.string.stock_recipe_pick_first),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        StockScreenshotRecipe.entries.forEach { recipe ->
            val selected = selectedRecipe == recipe.name
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .selectable(
                        selected = selected,
                        role = Role.RadioButton,
                        onClick = { selectedRecipe = recipe.name },
                    ),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null)
                Text(stringResource(recipe.title))
            }
        }
    }
    val recipe = StockScreenshotRecipe.entries.firstOrNull { selectedRecipe == it.name } ?: return
    val prompt = stringResource(R.string.stock_recipe_guardrails) + "\n\n" + stringResource(recipe.task)
    Text(stringResource(R.string.stock_recipe_preview), style = MaterialTheme.typography.titleSmall)
    Text(prompt, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    OutlinedButton(
        modifier = Modifier.fillMaxWidth(),
        onClick = { onAppendPrompt(prompt) },
    ) { Text(stringResource(R.string.stock_recipe_append)) }
}

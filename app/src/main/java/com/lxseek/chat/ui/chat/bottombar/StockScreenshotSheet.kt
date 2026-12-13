package com.lxseek.chat.ui.chat.bottombar

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lxseek.chat.R
import com.lxseek.chat.ui.components.DialogWindowEdgeToEdge
import com.lxseek.chat.ui.motion.MotionAwareModalBottomSheet

private const val TONGHUASHUN_STANDARD = "com.hexin.plat.android"
private const val TONGHUASHUN_SUPREME = "com.hexin.plat.android.supremacy"

/** Only open a verified launcher entry. Prefer the standard edition if both are installed. */
internal fun openSupportedStockApp(open: (String) -> Boolean): Boolean =
    open(TONGHUASHUN_STANDARD) || open(TONGHUASHUN_SUPREME)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StockScreenshotSheet(
    hasImageAttachment: Boolean,
    onDismiss: () -> Unit,
    onPickImage: () -> Unit,
    onAppendPrompt: (String) -> Unit,
) {
    val context = LocalContext.current
    var unavailable by rememberSaveable { mutableStateOf(false) }
    var watchlistOpen by rememberSaveable { mutableStateOf(false) }
    MotionAwareModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        DialogWindowEdgeToEdge()
        if (watchlistOpen) {
            Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        stringResource(R.string.stock_watchlist_title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { watchlistOpen = false }) {
                        Text(stringResource(R.string.stock_watchlist_back))
                    }
                }
                StockWatchlistContent(
                    Modifier.heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.65f),
                )
            }
            return@MotionAwareModalBottomSheet
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.stock_watchlist_assistant),
                style = MaterialTheme.typography.titleLarge,
            )
            OutlinedButton(
                onClick = { watchlistOpen = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.stock_watchlist_title))
            }
            Text(
                stringResource(R.string.stock_screenshot_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(R.string.stock_screenshot_steps),
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = {
                    unavailable = !openSupportedStockApp { packageName ->
                        try {
                            val launch = context.packageManager.getLaunchIntentForPackage(packageName)
                            if (launch == null) {
                                false
                            } else {
                                context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                true
                            }
                        } catch (_: ActivityNotFoundException) {
                            false
                        } catch (_: SecurityException) {
                            false
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.stock_screenshot_open_app)) }
            if (unavailable) {
                Text(
                    stringResource(R.string.stock_screenshot_app_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Button(onClick = onPickImage, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.stock_screenshot_pick_image))
            }
            Text(
                stringResource(R.string.stock_screenshot_privacy),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StockScreenshotRecipes(
                hasImageAttachment = hasImageAttachment,
                onAppendPrompt = onAppendPrompt,
            )
        }
    }
}

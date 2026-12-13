package com.lxseek.chat.ui.chat.bottombar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lxseek.chat.R
import com.lxseek.chat.stock.StockMarket
import com.lxseek.chat.stock.StockWatchlist
import com.lxseek.chat.stock.StockWatchlistStore
import com.lxseek.chat.stock.WatchedStock
import com.lxseek.chat.stock.WatchlistAddResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StockWatchlistContent(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { StockWatchlistStore(context) }
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<WatchedStock>?>(null) }
    var readFailed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var writing by remember { mutableStateOf(false) }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var market by rememberSaveable { mutableStateOf(StockMarket.A_SHARE) }
    var symbol by rememberSaveable { mutableStateOf("") }
    var label by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(store, reload) {
        readFailed = false
        store.items.catch { readFailed = true }.collect { entries = it }
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text(
                stringResource(R.string.stock_watchlist_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (readFailed) {
            item {
                Text(stringResource(R.string.stock_watchlist_read_error), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { reload++ }) { Text(stringResource(R.string.stock_watchlist_retry)) }
            }
        } else if (entries == null) {
            item { Text(stringResource(R.string.stock_watchlist_loading)) }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StockMarket.entries.forEach { choice ->
                        FilterChip(
                            selected = market == choice,
                            onClick = {
                                market = choice
                                errorRes = null
                            },
                            enabled = !writing,
                            label = { Text(stringResource(choice.labelRes())) },
                        )
                    }
                }
                OutlinedTextField(
                    value = symbol,
                    onValueChange = {
                        symbol = it.take(16)
                        errorRes = null
                    },
                    label = { Text(stringResource(R.string.stock_watchlist_symbol)) },
                    singleLine = true,
                    enabled = !writing,
                    isError = errorRes == R.string.stock_watchlist_invalid,
                    keyboardOptions = KeyboardOptions(
                        capitalization = if (market == StockMarket.UNITED_STATES) KeyboardCapitalization.Characters
                        else KeyboardCapitalization.None,
                        keyboardType = if (market == StockMarket.UNITED_STATES) KeyboardType.Ascii else KeyboardType.Number,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(StockWatchlist.MAX_LABEL_LENGTH) },
                    label = { Text(stringResource(R.string.stock_watchlist_optional_label)) },
                    singleLine = true,
                    enabled = !writing,
                    modifier = Modifier.fillMaxWidth(),
                )
                errorRes?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    enabled = symbol.isNotBlank() && entries != null && !readFailed && !writing,
                    onClick = {
                        writing = true
                        errorRes = null
                        scope.launch {
                            try {
                                errorRes = when (store.add(market, symbol, label)) {
                                    WatchlistAddResult.ADDED -> {
                                        symbol = ""
                                        label = ""
                                        null
                                    }
                                    WatchlistAddResult.INVALID_SYMBOL -> R.string.stock_watchlist_invalid
                                    WatchlistAddResult.ALREADY_SAVED -> R.string.stock_watchlist_duplicate
                                    WatchlistAddResult.LIMIT_REACHED -> R.string.stock_watchlist_limit
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                errorRes = R.string.stock_watchlist_write_error
                            } finally {
                                writing = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.stock_watchlist_add)) }
            }
        }
        if (entries?.isEmpty() == true && !readFailed) {
            item {
                Text(
                    stringResource(R.string.stock_watchlist_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(entries.orEmpty(), key = { it.key }) { stock ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stock.label.ifBlank { stock.symbol }, style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (stock.label.isBlank()) stringResource(stock.market.labelRes())
                        else stringResource(
                            R.string.stock_watchlist_entry,
                            stringResource(stock.market.labelRes()),
                            stock.symbol,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    enabled = !writing && !readFailed,
                    onClick = {
                        writing = true
                        errorRes = null
                        scope.launch {
                            try {
                                store.remove(stock)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                errorRes = R.string.stock_watchlist_write_error
                            } finally {
                                writing = false
                            }
                        }
                    },
                ) {
                    Icon(Icons.Default.Delete, contentDescription = stringResource(
                        R.string.stock_watchlist_remove, stringResource(stock.market.labelRes()), stock.symbol,
                    ))
                }
            }
        }
    }
}

private fun StockMarket.labelRes(): Int = when (this) {
    StockMarket.A_SHARE -> R.string.stock_watchlist_market_a
    StockMarket.HONG_KONG -> R.string.stock_watchlist_market_hk
    StockMarket.UNITED_STATES -> R.string.stock_watchlist_market_us
}

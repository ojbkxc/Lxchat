package com.lxseek.chat.stock

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.stockWatchlistDataStore by preferencesDataStore(name = "stock_watchlist")
private val STOCKS = stringPreferencesKey("stocks_json_v1")

internal class StockWatchlistStore(context: Context) {
    private val store = context.applicationContext.stockWatchlistDataStore
    val items: Flow<List<WatchedStock>> = store.data.map { prefs ->
        StockWatchlist.decode(prefs[STOCKS])
    }

    suspend fun add(market: StockMarket, symbol: String, label: String): WatchlistAddResult {
        val item = StockWatchlist.item(market, symbol, label) ?: return WatchlistAddResult.INVALID_SYMBOL
        var result = WatchlistAddResult.ALREADY_SAVED
        store.edit { prefs ->
            val old = StockWatchlist.decode(prefs[STOCKS])
            result = StockWatchlist.addResult(old, item)
            if (result == WatchlistAddResult.ADDED) {
                prefs[STOCKS] = StockWatchlist.encode(old + item)
            }
        }
        return result
    }

    suspend fun remove(item: WatchedStock) {
        store.edit { prefs ->
            val old = StockWatchlist.decode(prefs[STOCKS])
            val next = old.filterNot { it.key == item.key }
            if (next.size != old.size) prefs[STOCKS] = StockWatchlist.encode(next)
        }
    }
}

package com.lxseek.chat.stock

import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal enum class StockMarket {
    @SerialName("a")
    A_SHARE,
    @SerialName("hk")
    HONG_KONG,
    @SerialName("us")
    UNITED_STATES,
}

@Serializable
internal data class WatchedStock(
    val market: StockMarket,
    val symbol: String,
    val label: String = "",
) {
    val key: String get() = "${market.name}:$symbol"
}

internal enum class WatchlistAddResult {
    ADDED,
    INVALID_SYMBOL,
    ALREADY_SAVED,
    LIMIT_REACHED,
}

internal object StockWatchlist {
    const val MAX_ITEMS = 100
    const val MAX_LABEL_LENGTH = 40
    private val aShare = Regex("[0-9]{6}")
    private val hongKong = Regex("[0-9]{1,5}")
    private val unitedStates = Regex("[A-Z][A-Z0-9]{0,6}([.-][A-Z0-9]{1,2})?")
    private val json = Json { ignoreUnknownKeys = true }

    fun item(market: StockMarket, rawSymbol: String, rawLabel: String): WatchedStock? {
        val candidate = rawSymbol.trim().uppercase(Locale.ROOT)
        val symbol = when (market) {
            StockMarket.A_SHARE -> candidate.takeIf { aShare.matches(it) && it.any { digit -> digit != '0' } }
            StockMarket.HONG_KONG -> candidate
                .takeIf { hongKong.matches(it) && it.any { digit -> digit != '0' } }
                ?.padStart(5, '0')
            StockMarket.UNITED_STATES -> candidate.takeIf { unitedStates.matches(it) }
        } ?: return null
        return WatchedStock(market, symbol, rawLabel.trim().take(MAX_LABEL_LENGTH))
    }

    fun addResult(items: List<WatchedStock>, item: WatchedStock): WatchlistAddResult = when {
        items.any { it.key == item.key } -> WatchlistAddResult.ALREADY_SAVED
        items.size >= MAX_ITEMS -> WatchlistAddResult.LIMIT_REACHED
        else -> WatchlistAddResult.ADDED
    }

    fun encode(items: List<WatchedStock>): String = json.encodeToString(items)

    fun decode(raw: String?): List<WatchedStock> =
        if (raw == null) emptyList() else json.decodeFromString(raw)
}

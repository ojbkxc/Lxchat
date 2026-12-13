package com.lxseek.chat.stock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StockWatchlistTest {
    @Test
    fun `symbol formats are market specific and Hong Kong retains leading zeros`() {
        assertEquals("00700", StockWatchlist.item(StockMarket.HONG_KONG, " 700 ", "")?.symbol)
        assertEquals("00700", StockWatchlist.item(StockMarket.HONG_KONG, "00700", "")?.symbol)
        assertEquals("000001", StockWatchlist.item(StockMarket.A_SHARE, "000001", "")?.symbol)
        assertEquals("BRK.B", StockWatchlist.item(StockMarket.UNITED_STATES, " brk.b ", "")?.symbol)
        assertNull(StockWatchlist.item(StockMarket.A_SHARE, "700", ""))
        assertNull(StockWatchlist.item(StockMarket.HONG_KONG, "000000", ""))
        assertNull(StockWatchlist.item(StockMarket.HONG_KONG, "00-12", ""))
        assertNull(StockWatchlist.item(StockMarket.UNITED_STATES, "12", ""))
    }

    @Test
    fun `duplicate check uses normalized market and symbol without replacing labels`() {
        val original = requireNotNull(StockWatchlist.item(StockMarket.HONG_KONG, "700", "  Tencent  "))
        val alias = requireNotNull(StockWatchlist.item(StockMarket.HONG_KONG, "00700", "different"))
        assertEquals("Tencent", original.label)
        assertEquals(WatchlistAddResult.ALREADY_SAVED, StockWatchlist.addResult(listOf(original), alias))
        assertNotEquals(WatchedStock(StockMarket.A_SHARE, "00001").key, WatchedStock(StockMarket.HONG_KONG, "00001").key)
        val full = List(StockWatchlist.MAX_ITEMS) { WatchedStock(StockMarket.UNITED_STATES, "TEST$it") }
        assertEquals(WatchlistAddResult.LIMIT_REACHED, StockWatchlist.addResult(full, original))
    }

    @Test
    fun `persistence round trip preserves order market and optional labels`() {
        val items = listOf(
            WatchedStock(StockMarket.A_SHARE, "000001"),
            WatchedStock(StockMarket.HONG_KONG, "00700", "腾讯"),
            WatchedStock(StockMarket.UNITED_STATES, "BRK.B", "Berkshire"),
        )
        assertEquals(items, StockWatchlist.decode(StockWatchlist.encode(items)))
        assertEquals(emptyList<WatchedStock>(), StockWatchlist.decode(null))
    }
}

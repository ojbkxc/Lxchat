package com.lxseek.chat.membership

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 金额展示/比较规范化（H3a）：必须按十进制值比较，而不是字符串。 */
class PlanCatalogAmountTest {

    @Test
    fun canonicalAmountUsesTwoDecimals() {
        assertEquals("8.80", PlanCatalog.canonicalAmount("8.8"))
        assertEquals("19.80", PlanCatalog.canonicalAmount("19.80"))
        assertEquals("0.99", PlanCatalog.canonicalAmount(" 0.99 "))
        assertNull(PlanCatalog.canonicalAmount(null))
        assertNull(PlanCatalog.canonicalAmount(""))
        assertNull(PlanCatalog.canonicalAmount("abc"))
    }

    @Test
    fun amountsMatchUsesDecimalSemantics() {
        assertTrue(PlanCatalog.amountsMatch("8.8", "8.80"))
        assertTrue(PlanCatalog.amountsMatch("19.8", "19.800"))
        assertTrue(PlanCatalog.amountsMatch("0.99", "0.990"))
        assertFalse(PlanCatalog.amountsMatch("19.8", "19.9"))
        assertFalse(PlanCatalog.amountsMatch(null, "1"))
        assertFalse(PlanCatalog.amountsMatch("", "1"))
        assertFalse(PlanCatalog.amountsMatch("abc", "1"))
    }

    @Test
    fun planAmountsRemainServerExactStrings() {
        // 服务端 #4 改为数值匹配前，amount 必须与 config plans[].price 逐字节一致。
        assertEquals("0.99", PlanCatalog.monthly.amount)
        assertEquals("1.99", PlanCatalog.quarterly.amount)
        assertEquals("4.99", PlanCatalog.halfYear.amount)
        assertEquals("8.8", PlanCatalog.yearly.amount)
        assertEquals("19.8", PlanCatalog.lifetime.amount)
    }
}

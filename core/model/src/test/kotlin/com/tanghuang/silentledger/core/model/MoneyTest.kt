package com.tanghuang.silentledger.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MoneyTest {
    @Test
    fun `parses decimal strings into exact integer minor units`() {
        val cny = Money.fromDecimalString("1,234.56", CurrencyCode.CNY)
        assertEquals(123_456L, cny.amountMinor)
        assertEquals("¥1234.56", cny.toDisplayString())

        val jpy = Money.fromDecimalString("3,500", CurrencyCode.JPY)
        assertEquals(3_500L, jpy.amountMinor)
        assertEquals("JP¥3500", jpy.toDisplayString())
    }

    @Test
    fun `converts foreign currency to cny fen using big decimal half up`() {
        val usd = Money.fromDecimalString("12.99", CurrencyCode.USD)
        val result = FxConverter.toCnyFen(usd, rateToCnyMicros = 7_250_000L, rateSource = "test")
        // 12.99 * 7.25 = 94.1775 -> 9418 fen
        assertEquals(9_418L, result.amountCnyFen)
    }
}

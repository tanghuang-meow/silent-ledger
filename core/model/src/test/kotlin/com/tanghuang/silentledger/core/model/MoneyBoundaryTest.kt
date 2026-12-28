package com.tanghuang.silentledger.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class MoneyBoundaryTest {
    @ParameterizedTest
    @CsvSource(
        "CNY, 0, 0, ¥0.00",
        "CNY, 0.0100, 1, ¥0.01",
        "HKD, ' 12,345,678.9 ', 1234567890, HK\$12345678.90",
        "KRW, '23,000.00', 23000, ₩23000",
        "JPY, 1, 1, JP¥1",
        "CNY, '92,233,720,368,547,758.07', 9223372036854775807, ¥92233720368547758.07",
    )
    fun exactMinorUnitsAndDisplay(currency: CurrencyCode, input: String, expected: Long, display: String) {
        val money = Money.fromDecimalString(input, currency)
        assertEquals(expected, money.amountMinor)
        assertEquals(display, money.toDisplayString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "  ", "-1", "+24", "12,34.56", "1,,000", "0123,456", "1e3", "NaN", "1.2.3", "0.005"])
    fun malformedInputNeverSilentlyChangesValue(input: String) {
        assertThrows(IllegalArgumentException::class.java) { Money.fromDecimalString(input) }
    }

    @Test
    fun zeroDecimalCurrenciesRejectFractionalMinorUnits() {
        for (currency in listOf(CurrencyCode.KRW, CurrencyCode.JPY)) {
            assertThrows(IllegalArgumentException::class.java) { Money.fromDecimalString("100.01", currency) }
        }
    }

    @Test
    fun negativeAmountsAreExpressedByEntryTypeOnly() {
        assertThrows(IllegalArgumentException::class.java) { Money(-1L) }
    }

    @Test
    fun parsedAmountsAndConvertedValuesFailOnOverflow() {
        assertThrows(ArithmeticException::class.java) { Money.fromDecimalString("92233720368547758.08") }
        assertThrows(ArithmeticException::class.java) {
            FxConverter.toCnyFen(Money(Long.MAX_VALUE, CurrencyCode.USD), 1_000_001L, "test")
        }
    }

    @ParameterizedTest
    @CsvSource(
        "USD, 1, 7499999, 7",
        "USD, 1, 7500000, 8",
        "JPY, 1, 45000, 5",
        "JPY, 20000, 48000, 96000",
        "KRW, 12000, 5200, 6240",
        "HKD, 9007199254740993, 1000000, 9007199254740993",
    )
    fun halfUpRoundsExactlyOnceAtTheFenBoundary(code: CurrencyCode, minor: Long, micros: Long, fen: Long) {
        assertEquals(
            FxConversionResult(fen, micros, "quote"),
            FxConverter.toCnyFen(Money(minor, code), micros, "quote"),
        )
    }

    @Test
    fun cnyIgnoresForeignRateAndStoresNativeQuote() {
        assertEquals(
            FxConversionResult(Long.MAX_VALUE, 1_000_000L, "native-cny"),
            FxConverter.toCnyFen(Money(Long.MAX_VALUE), 7_200_000L, "not-used"),
        )
    }

    @Test
    fun quotesMustBePositiveAndIdentifiable() {
        val usd = Money(100, CurrencyCode.USD)
        assertThrows(IllegalArgumentException::class.java) { FxConverter.toCnyFen(usd, 0L, "quote") }
        assertThrows(IllegalArgumentException::class.java) { FxConverter.toCnyFen(usd, -1L, "quote") }
        assertThrows(IllegalArgumentException::class.java) { FxConverter.toCnyFen(usd, 1L, "   ") }
    }

    @Test
    fun codeLookupToleratesWhitespaceAndCaseWithoutGuessing() {
        assertEquals(CurrencyCode.TWD, CurrencyCode.fromCodeOrNull(" twd\t"))
        assertNull(CurrencyCode.fromCodeOrNull("TW"))
        assertNull(CurrencyCode.fromCodeOrNull("JPY/CNY"))
    }

    @Test fun explicitSettlementRetainsBankFenWhenRoundedRateIsNotReversible() {
        val foreign = Money(1_000_000L, CurrencyCode.KRW)
        val quote = FxConverter.fromSettlement(foreign, 533_329L)
        assertEquals(FxConversionResult(533_329, 5333, "explicit-cny"), quote)
        assertEquals(533_300L, FxConverter.toCnyFen(foreign, quote.rateToCnyMicros).amountCnyFen)
    }

    @Test fun nativeAndInvalidSettlementsAreCheckedBeforeConversion() {
        assertEquals(FxConverter.toCnyFen(Money(1999)), FxConverter.fromSettlement(Money(1999), 1999))
        assertThrows(IllegalArgumentException::class.java) { FxConverter.fromSettlement(Money(1999), 1998) }
        assertThrows(IllegalArgumentException::class.java) { FxConverter.fromSettlement(Money(0), 1) }
        assertThrows(IllegalArgumentException::class.java) { FxConverter.fromSettlement(Money(10, CurrencyCode.USD), 0) }
    }
}

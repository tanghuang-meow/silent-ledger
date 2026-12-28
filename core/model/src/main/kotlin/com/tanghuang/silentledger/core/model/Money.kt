package com.tanghuang.silentledger.core.model

import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Supported currency definitions with explicit ISO-4217 minor unit scale.
 * All monetary amounts are stored as exact integer minor units — NEVER Float/Double.
 */
@Serializable
enum class CurrencyCode(
    val code: String,
    val symbol: String,
    val minorUnitDigits: Int,
    val defaultRateToCnyMicros: Long, // 1 unit of currency in CNY * 1_000_000
) {
    CNY("CNY", "¥", 2, 1_000_000L),
    USD("USD", "$", 2, 7_250_000L),
    HKD("HKD", "HK$", 2, 930_000L),
    JPY("JPY", "JP¥", 0, 48_000L),
    EUR("EUR", "€", 2, 7_850_000L),
    GBP("GBP", "£", 2, 9_200_000L),
    SGD("SGD", "S$", 2, 5_400_000L),
    AUD("AUD", "A$", 2, 4_750_000L),
    CAD("CAD", "C$", 2, 5_200_000L),
    KRW("KRW", "₩", 0, 5_200L),
    THB("THB", "฿", 2, 210_000L),
    TWD("TWD", "NT$", 2, 225_000L),
    MOP("MOP", "MOP$", 2, 900_000L),
    ;

    companion object {
        fun fromCodeOrNull(raw: String): CurrencyCode? =
            entries.firstOrNull { it.code.equals(raw.trim(), ignoreCase = true) }
    }
}

@Serializable
data class Money(
    val amountMinor: Long,
    val currency: CurrencyCode = CurrencyCode.CNY,
) {
    init {
        require(amountMinor >= 0L) { "Money.amountMinor must be non-negative; sign is represented by EntryType." }
    }

    fun toDisplayString(): String {
        if (currency.minorUnitDigits == 0) {
            return "${currency.symbol}$amountMinor"
        }
        val divisor = BigDecimal.TEN.pow(currency.minorUnitDigits)
        val decimal = BigDecimal(amountMinor).divide(divisor, currency.minorUnitDigits, RoundingMode.UNNECESSARY)
        return "${currency.symbol}${decimal.toPlainString()}"
    }

    companion object {
        private val DECIMAL = Regex("""(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\.[0-9]+)?""")

        fun fromDecimalString(raw: String, currency: CurrencyCode = CurrencyCode.CNY): Money {
            val decimal = raw.trim()
            require(decimal.length in 1..64 && DECIMAL.matches(decimal)) { "Invalid decimal amount" }
            val cleaned = decimal.replace(",", "")
            val parsed = BigDecimal(cleaned)
            require(parsed.stripTrailingZeros().scale() <= currency.minorUnitDigits) { "Fractional minor unit" }
            val scaled = parsed
                .movePointRight(currency.minorUnitDigits)
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
            return Money(amountMinor = scaled, currency = currency)
        }
    }
}

@Serializable
data class FxConversionResult(
    val amountCnyFen: Long,
    val rateToCnyMicros: Long,
    val rateSource: String,
)

object FxConverter {
    private val MICROS = BigDecimal(1_000_000L)

    /** Snapshot an actual bank settlement without rounding the posted amount a second time. */
    fun fromSettlement(money: Money, settlementCnyFen: Long): FxConversionResult {
        require(money.amountMinor > 0 && settlementCnyFen > 0)
        if (money.currency == CurrencyCode.CNY) {
            require(money.amountMinor == settlementCnyFen)
            return toCnyFen(money)
        }
        val micros = BigDecimal.valueOf(settlementCnyFen, 2).movePointRight(6)
            .divide(BigDecimal.valueOf(money.amountMinor, money.currency.minorUnitDigits), 0, RoundingMode.HALF_UP)
            .longValueExact()
        require(micros > 0)
        return FxConversionResult(settlementCnyFen, micros, "explicit-cny")
    }

    fun toCnyFen(
        money: Money,
        rateToCnyMicros: Long = money.currency.defaultRateToCnyMicros,
        rateSource: String = "builtin-default",
    ): FxConversionResult {
        if (money.currency == CurrencyCode.CNY) {
            return FxConversionResult(
                amountCnyFen = money.amountMinor,
                rateToCnyMicros = 1_000_000L,
                rateSource = "native-cny",
            )
        }
        require(rateToCnyMicros > 0 && rateSource.isNotBlank()) { "Invalid FX quote" }
        val majorAmount = BigDecimal(money.amountMinor).movePointLeft(money.currency.minorUnitDigits)
        val rate = BigDecimal(rateToCnyMicros).divide(MICROS, 8, RoundingMode.HALF_UP)
        val cnyFen = majorAmount
            .multiply(rate)
            .movePointRight(CurrencyCode.CNY.minorUnitDigits)
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
        return FxConversionResult(
            amountCnyFen = cnyFen,
            rateToCnyMicros = rateToCnyMicros,
            rateSource = rateSource,
        )
    }
}

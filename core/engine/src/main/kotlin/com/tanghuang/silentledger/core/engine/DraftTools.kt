package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.text.Normalizer

/** Length-prefixed fields prevent delimiter collisions even in arbitrary merchant names. */
internal fun stableFingerprint(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part.toByteArray(Charsets.UTF_8)
        digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
        digest.update(':'.code.toByte())
        digest.update(bytes)
    }
    val alphabet = "0123456789abcdef"
    return buildString(64) {
        for (byte in digest.digest()) {
            append(alphabet[(byte.toInt() and 255) ushr 4])
            append(alphabet[byte.toInt() and 15])
        }
    }
}

private val privateText = Regex("""(?i)\S+@\S+|https?://\S+|(?:\d[ -]?){5,}|\d{3,4}(?:\*+|X{2,})\d+""")
private val spaces = Regex("""[\s\p{Z}\p{Cc}]+""")
internal fun redactedSnippet(text: String): String =
    privateText.replace(spaces.replace(text.take(1024), " "), "***").trim().take(140)

internal fun normalizeName(text: String): String =
    Normalizer.normalize(text.take(512), Normalizer.Form.NFKC).lowercase()
        .filter { it.isLetterOrDigit() }

object BuiltinFxRateProvider : FxRateProvider {
    override fun rateToCnyMicros(currency: CurrencyCode) = currency.defaultRateToCnyMicros
    override fun rateSourceName() = "builtin-estimate"
}

/** Freeze this result at ingest (also for pending reviews). A bank settlement wins over estimates. */
fun ParsedTransactionDraft.resolveFx(provider: FxRateProvider = BuiltinFxRateProvider): FxConversionResult {
    require(originalAmountMinor > 0)
    val money = Money(originalAmountMinor, currency)
    if (currency == CurrencyCode.CNY) {
        require(explicitCnyFen == null || explicitCnyFen == originalAmountMinor)
        return FxConverter.toCnyFen(money)
    }
    val settlement = explicitCnyFen
    if (settlement != null) {
        require(settlement > 0)
        val micros = BigDecimal.valueOf(settlement, 2).movePointRight(6)
            .divide(BigDecimal.valueOf(originalAmountMinor, currency.minorUnitDigits), 0, RoundingMode.HALF_UP)
            .longValueExact()
        require(micros > 0)
        return FxConversionResult(settlement, micros, "explicit-cny")
    }
    return FxConverter.toCnyFen(money, provider.rateToCnyMicros(currency), provider.rateSourceName())
}

fun SourceType.platform(): String = when (this) {
    SourceType.WECHAT_ACCESSIBILITY, SourceType.WECHAT_BILL_IMPORT -> "wechat"
    SourceType.ALIPAY_ACCESSIBILITY, SourceType.ALIPAY_BILL_IMPORT -> "alipay"
    else -> name
}

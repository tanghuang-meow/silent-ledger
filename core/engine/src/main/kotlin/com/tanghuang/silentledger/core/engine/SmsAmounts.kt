package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.Money

/** Extract explicitly denominated amounts only. Reject rather than guess on conflicting prices. */
internal object SmsAmounts {
    data class Price(val money: Money, val range: IntRange)

    /** null Quote = invalid settlement field; Quote(null) = no settlement supplied. */
    class Quote(val fen: Long?)

    private val currencies = buildMap {
        fun names(currency: CurrencyCode, vararg names: String) {
            put(currency.code, currency)
            names.forEach { put(it.uppercase(), currency) }
        }
        names(CurrencyCode.USD, "美元", "美金", "美圆", "美刀", "US$", "$", "US dollar", "US dollars", "U.S. dollars")
        names(CurrencyCode.HKD, "港币", "港元", "港圆", "HK$", "Hong Kong dollar", "Hong Kong dollars")
        names(CurrencyCode.JPY, "日币", "日元", "日圆", "JP¥", "JPY¥", "Japanese yen", "yen")
        names(CurrencyCode.EUR, "欧元", "欧币", "€", "Euro", "Euros")
        names(CurrencyCode.GBP, "英镑", "£", "British pound", "British pounds", "pounds sterling")
        names(CurrencyCode.SGD, "新加坡元", "新加坡币", "新元", "新币", "S$", "SG$", "Singapore dollars", "Singapore dollar")
        names(CurrencyCode.AUD, "澳大利亚元", "澳元", "澳币", "澳大利亚币", "A$", "AU$", "Australian dollars", "Australian dollar")
        names(CurrencyCode.CAD, "加拿大元", "加元", "加币", "CA$", "C$", "Canadian dollars", "Canadian dollar")
        names(CurrencyCode.KRW, "韩元", "韩币", "韩国元", "₩", "Korean won", "South Korean won")
        names(CurrencyCode.THB, "泰铢", "฿", "Thai baht")
        names(CurrencyCode.TWD, "新台币", "台币", "新臺幣", "NT$", "Taiwan dollars", "New Taiwan dollars")
        names(CurrencyCode.MOP, "澳门元", "澳门币", "澳门圆", "澳門元", "MOP$", "Macau patacas", "Macanese pataca")
    }

    private val unit = currencies.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
    private val unitToken = Regex("""(?<![a-zA-Z])(?:$unit|¥)(?![a-zA-Z])""", RegexOption.IGNORE_CASE)
    private val japanese = Regex("""日本|日元|日币|日圆|東京|东京|\b(?:Japan|Tokyo|Osaka|yen|JPY)\b""", RegexOption.IGNORE_CASE)
    private val auxiliary = Regex(
        """可用|剩余|余额|限额|额度|累计|合计|手续费|原始金额|原消费|原交易|折合|折算|积分|奖励|美元账户|""" +
            """\b(?:foreign exchange|exchange rate|equivalent|available|balance|limit|fee|total|original amount|cash back)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val domestic = Regex("""人民币|CNY|RMB|[0-9]\s*元|¥""", RegexOption.IGNORE_CASE)
    // Keep malformed grouping and extra decimal places together so Money rejects the whole field.
    // Long minor units need at most 19 significant digits. Bound the number of
    // groups and use possessive quantifiers to avoid recursion on malformed bodies.
    private const val DIGITS = """[0-9]++(?:[,.][0-9]++){0,20}+"""
    private val right = Regex("""^\s*[:=]?\s*[+\-]?\s*($DIGITS)(?![A-Za-z0-9]|[.,][0-9]|\s+[0-9]{3}\b)""")
    private val left = Regex("""(?<![\d.,:])(?<!\d\s)($DIGITS)\s*$""")
    private val settlement = Regex(
        """(?:折合|折算(?:为)?|折人民币|折为|约合|等值(?:于)?|合计人民币|equiv(?:alent)?\.?(?: to)?|CNY equivalent|RMB equivalent)""" +
            """(?:金额|约|为|成|共|计|\s|:|=|人民币|RMB|CNY|¥){0,16}($DIGITS)(?![.,][0-9]|\s+[0-9]{3}\b)\s*(?:元|人民币|CNY|RMB)?(?![a-zA-Z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val followingBalance = Regex(
        """^\s*(?:为|是|乃|is|as)?\s*(?:当前|账户|可用|剩余|账面|账户可用)?(?:余额|额度|限额|available\b|balance\b|remaining\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val settlementMarker = Regex(
        """(?:折合|折算为?|折为|约合|等值|equiv(?:alent)?\.?(?: to)?)\s*[:=]?\s*(?:人民币|CNY|RMB|¥)|(?:CNY|RMB) equivalent""",
        RegexOption.IGNORE_CASE,
    )

    fun foreign(text: String, event: IntRange): Price? {
        val prices = mutableListOf<Price>()
        for (unitMatch in unitToken.findAll(text)) {
            val unitText = unitMatch.value.uppercase()
            val currency = currencies[unitText] ?: if (japanese.containsMatchIn(text)) CurrencyCode.JPY else continue
            val before = text.substring(maxOf(0, unitMatch.range.first - 64), unitMatch.range.first)
            val after = text.substring(unitMatch.range.last + 1)
            val prefix = right.find(after)
            val numeric = prefix ?: left.find(before) ?: continue
            val range = if (prefix != null) {
                unitMatch.range.first..(unitMatch.range.last + 1 + numeric.range.last)
            } else {
                (unitMatch.range.first - before.length + numeric.range.first)..unitMatch.range.last
            }
            val distance = maxOf(range.first - event.last, event.first - range.last)
            if (distance > 110) continue
            if (range.last < event.first && followingBalance.containsMatchIn(
                    text.substring(range.last + 1, event.first)
                )
            ) continue
            val context = if (range.first > event.last) {
                text.substring(event.last + 1, range.first)
            } else {
                text.substring(maxOf(0, range.first - 35), range.first).substringAfterLast(',')
            }
            if (auxiliary.containsMatchIn(context) || domestic.containsMatchIn(context)) continue
            val amount = moneyOrNull(numeric.groupValues[1], currency) ?: return null
            // "JPY ¥1,000" and "¥1,000日元" repeat the same price marker.
            val last = prices.lastOrNull()
            if (last != null && last.money == amount && range.first <= last.range.last) continue
            prices += Price(amount, range)
        }
        return prices.singleOrNull()
    }

    fun cnyQuote(text: String): Quote? {
        val amounts = mutableSetOf<Long>()
        val excludes = settlementMarker.findAll(text)
            .filterNot { auxiliaryBefore(text, it.range.first) }
            .map { it.range.first }
            .toMutableSet()
        for (match in settlement.findAll(text)) {
            if (auxiliaryBefore(text, match.range.first)) continue
            val field = match.value
            if (!domestic.containsMatchIn(field) && !field.startsWith("折人民币")) continue
            amounts += moneyOrNull(match.groupValues[1], CurrencyCode.CNY)?.amountMinor ?: return null
            excludes.remove(match.range.first)
        }
        if (amounts.size > 1 || excludes.isNotEmpty()) return null
        return Quote(amounts.singleOrNull())
    }

    private fun auxiliaryBefore(text: String, index: Int): Boolean {
        val clause = text.substring(maxOf(0, index - 32), index)
            .substringAfterLast(',').substringAfterLast('。').substringAfterLast(';')
        return auxiliary.containsMatchIn(clause)
    }

    private fun moneyOrNull(raw: String, currency: CurrencyCode): Money? {
        return try {
            Money.fromDecimalString(raw, currency).takeIf { it.amountMinor > 0 }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }
}

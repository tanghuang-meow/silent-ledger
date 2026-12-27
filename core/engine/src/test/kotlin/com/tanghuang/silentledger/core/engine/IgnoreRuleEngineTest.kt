package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class IgnoreRuleEngineTest {
    private val swipe = ParsedTransactionDraft(
        EntryType.EXPENSE, 0, CurrencyCode.CNY, 0, "山泉自助服务", "通用小票",
        1_800_000_000_000, SourceType.ALIPAY_BILL_IMPORT, fingerprint = "receipt-1",
    )
    private val paid = swipe.copy(originalAmountMinor = 1000, explicitCnyFen = 1000, fingerprint = "top-up")
    private val zeroOff = IgnoreRule.zero.copy(enabled = false)
    private val custom = IgnoreRule("water", "山泉", paymentChannelContains = "小票")

    @Test fun newLedgerAndOldBackupUseSameDefaults() {
        val engine = IgnoreRuleEngine()
        assertEquals(listOf(IgnoreRule.zero), engine.effectiveRules)
        val result = engine.apply(swipe)
        assertEquals(EntryType.IGNORED, result.type)
        assertEquals(EntryType.EXPENSE, result.originalType)
        assertEquals("零元预付/小票记录", result.ignoreReason)
        assertEquals(paid, engine.apply(paid))
        assertEquals(result, engine.apply(result))
    }

    @Test fun userCanNarrowToOnePaymentChannelWhileKeepingTopUps() {
        val rules = IgnoreRuleEngine(listOf(zeroOff, custom))
        assertEquals(EntryType.IGNORED, rules.apply(swipe).type)
        assertEquals(paid, rules.apply(paid))
        assertEquals(EntryType.EXPENSE, rules.apply(swipe.copy(paymentChannel = "校园卡")).type)
        assertEquals(EntryType.EXPENSE, rules.apply(swipe.copy(paymentChannel = null)).type)
        assertEquals(EntryType.EXPENSE, rules.apply(swipe.copy(merchant = "校园服务")).type)
    }

    @Test fun releasePreclassifiedDraftWhenDefaultDisabled() {
        val flagged = IgnoreRuleEngine().apply(swipe.copy(type = EntryType.TRANSFER))
        assertEquals(swipe.copy(type = EntryType.TRANSFER), IgnoreRuleEngine(listOf(zeroOff)).apply(flagged))
    }

    @Test fun positiveExpensesAreOnlySilencedByExplicitMerchantOverride() {
        val override = custom.copy(onlyZeroAmount = false, paymentChannelContains = null)
        val result = IgnoreRuleEngine(listOf(override)).apply(paid)
        assertEquals(EntryType.IGNORED, result.type)
        assertTrue(result.ignoreReason!!.contains("山泉"))
        assertEquals(paid, IgnoreRuleEngine(listOf(override.copy(enabled = false))).apply(paid))
        assertEquals(paid, IgnoreRuleEngine(listOf(override.copy(deletedAtEpochMs = 42))).apply(paid))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "  ", "\t"])
    fun blankCustomMerchantCannotSilenceEveryTransaction(pattern: String) {
        assertThrows(IllegalArgumentException::class.java) {
            IgnoreRuleEngine(listOf(custom.copy(merchantKeyword = pattern, onlyZeroAmount = false)))
        }
    }

    @Test fun builtInCannotBeRepurposedToHideAllPaidEntries() {
        assertThrows(IllegalArgumentException::class.java) {
            IgnoreRuleEngine(listOf(IgnoreRule.zero.copy(onlyZeroAmount = false)))
        }
    }

    @Test fun zeroIsDeterminedByOriginalCurrencyNotRoundedCny() {
        val foreign = paid.copy(currency = CurrencyCode.KRW, originalAmountMinor = 1L, explicitCnyFen = null)
        assertEquals(EntryType.EXPENSE, IgnoreRuleEngine().apply(foreign).type)
    }
}

package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.IgnoreRule
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft

/** Evaluated once per batch. Absence of the built-in preference means enabled, including v1 upgrades. */
class IgnoreRuleEngine(rules: List<IgnoreRule> = emptyList()) {
    val effectiveRules: List<IgnoreRule> = buildList {
        add(rules.firstOrNull { it.id == IgnoreRule.ZERO_ID } ?: IgnoreRule.zero)
        addAll(rules.filter { it.id != IgnoreRule.ZERO_ID && it.deletedAtEpochMs == null }.sortedBy { it.id })
    }
    private val custom = effectiveRules.drop(1).filter { it.enabled }
    private val zeroEnabled = effectiveRules.first().let { it.enabled && it.deletedAtEpochMs == null }

    init { effectiveRules.forEach(::validate) }

    /** A parser flags zero receipts provisionally. An explicit user override can release them. */
    fun apply(draft: ParsedTransactionDraft): ParsedTransactionDraft {
        val zero = draft.originalAmountMinor == 0L
        val original = if (draft.type == EntryType.IGNORED) draft.originalType ?: EntryType.EXPENSE else draft.type
        require(original != EntryType.IGNORED)
        val matched = custom.firstOrNull {
            (!it.onlyZeroAmount || zero) &&
                draft.merchant.contains(it.merchantKeyword.trim(), ignoreCase = true) &&
                draft.paymentChannel.orEmpty().contains(it.paymentChannelContains.orEmpty().trim(), ignoreCase = true)
        }
        val reason = when {
            matched != null -> "商户隔离规则 · " + matched.merchantKeyword.trim()
            zero && zeroEnabled -> "零元预付/小票记录"
            !zero && draft.type == EntryType.IGNORED -> draft.ignoreReason?.takeIf { it.isNotBlank() } ?: "手动隔离"
            else -> null
        }
        return if (reason == null) {
            draft.copy(type = original, originalType = null, ignoreReason = null)
        } else {
            draft.copy(type = EntryType.IGNORED, originalType = original, ignoreReason = reason)
        }
    }

    companion object {
        fun validate(rule: IgnoreRule) {
            require(rule.id.isNotBlank() && rule.id.length <= 128)
            require(rule.merchantKeyword.length <= 128 && rule.paymentChannelContains.orEmpty().length <= 128)
            if (rule.id == IgnoreRule.ZERO_ID) {
                require(rule.onlyZeroAmount && rule.merchantKeyword.isEmpty() && rule.paymentChannelContains == null)
                require(rule.deletedAtEpochMs == null)
            } else require(rule.merchantKeyword.isNotBlank()) { "请填写商户关键词" }
        }
    }
}

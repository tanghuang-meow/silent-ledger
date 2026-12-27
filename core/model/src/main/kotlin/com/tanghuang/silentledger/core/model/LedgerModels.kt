package com.tanghuang.silentledger.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class EntryType {
    EXPENSE,
    INCOME,
    REFUND,
    TRANSFER,
    IGNORED,
}

@Serializable
enum class SourceType {
    WECHAT_ACCESSIBILITY,
    ALIPAY_ACCESSIBILITY,
    BANK_SMS_OVERSEAS,
    WECHAT_BILL_IMPORT,
    ALIPAY_BILL_IMPORT,
    MANUAL,
    RECURRING,
    JD_ACCESSIBILITY,
    MEITUAN_ACCESSIBILITY,
    DOUYIN_ACCESSIBILITY,
}

@Serializable
enum class ReviewStatus {
    PENDING,
    MERGED,
    KEPT_BOTH,
    DISMISSED,
}

@Serializable
enum class MatchMode {
    CONTAINS,
    EXACT,
    REGEX,
}

@Serializable
data class LedgerEntry(
    val id: String,
    val type: EntryType,
    val originalAmountMinor: Long,
    val currency: CurrencyCode = CurrencyCode.CNY,
    val amountCnyFen: Long,
    val fxRateToCnyMicros: Long = 1_000_000L,
    val fxRateSource: String = "native-cny",
    val merchant: String,
    val categoryId: String,
    val accountName: String,
    val note: String = "",
    val occurredAtEpochMs: Long,
    val linkedEntryId: String? = null,
    val needsCategoryReview: Boolean = false,
    val isRecurring: Boolean = false,
    val reimbursableCnyFen: Long = 0L,
    val tags: List<String> = emptyList(),
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val deletedAtEpochMs: Long? = null,
    val originalType: EntryType? = null,
    val ignoreReason: String? = null,
)

@Serializable
data class EntrySource(
    val id: String,
    val entryId: String,
    val sourceType: SourceType,
    val externalTradeNo: String? = null,
    val paymentChannel: String? = null,
    val rawMerchant: String,
    val rawTimestampEpochMs: Long,
    val fingerprint: String,
    val rawSnippet: String = "",
    val confidence: Float = 1.0f,
    val merchantOrderNo: String? = null,
    val relatedExternalTradeNo: String? = null,
    val createdAtEpochMs: Long = rawTimestampEpochMs,
    val updatedAtEpochMs: Long = createdAtEpochMs,
    val deletedAtEpochMs: Long? = null,
)

@Serializable
data class ParsedTransactionDraft(
    val type: EntryType,
    val originalAmountMinor: Long,
    val currency: CurrencyCode,
    val explicitCnyFen: Long? = null,
    val merchant: String,
    val paymentChannel: String? = null,
    val occurredAtEpochMs: Long,
    val sourceType: SourceType,
    val externalTradeNo: String? = null,
    val relatedExternalTradeNo: String? = null,
    val fingerprint: String,
    val rawSnippet: String = "",
    val note: String = "",
    val confidence: Float = 1.0f,
    val merchantOrderNo: String? = null,
    val originalType: EntryType? = null,
    val ignoreReason: String? = null,
)

/** Blank merchant is reserved for the built-in all-zero rule. Rules affect new observations only. */
@Serializable
data class IgnoreRule(
    val id: String,
    val merchantKeyword: String,
    val paymentChannelContains: String? = null,
    val onlyZeroAmount: Boolean = true,
    val enabled: Boolean = true,
    val createdAtEpochMs: Long = 0,
    val updatedAtEpochMs: Long = createdAtEpochMs,
    val deletedAtEpochMs: Long? = null,
) {
    companion object {
        const val ZERO_ID = "builtin-zero"
        val zero = IgnoreRule(ZERO_ID, "")
    }
}

@Serializable
data class DuplicateCandidate(
    val id: String,
    val existingEntryId: String,
    val incomingDraft: ParsedTransactionDraft,
    val score: Int,
    val reasons: List<String>,
    val pairFingerprint: String,
    val status: ReviewStatus = ReviewStatus.PENDING,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long = createdAtEpochMs,
    val deletedAtEpochMs: Long? = null,
    val pendingFx: FxConversionResult? = null,
)

@Serializable
data class CategoryRule(
    val id: String,
    val name: String,
    val merchantPattern: String,
    val matchMode: MatchMode = MatchMode.CONTAINS,
    val sourceFilter: SourceType? = null,
    val paymentChannelContains: String? = null,
    val timeWindowStartMinute: Int? = null, // 0..1439
    val timeWindowEndMinute: Int? = null,   // 0..1439
    val minAmountCnyFen: Long? = null,
    val maxAmountCnyFen: Long? = null,
    val targetCategoryId: String,
    val targetNote: String? = null,
    val priority: Int = 100,
    val enabled: Boolean = true,
    val createdAtEpochMs: Long = 0,
    val updatedAtEpochMs: Long = createdAtEpochMs,
    val deletedAtEpochMs: Long? = null,
)

@Serializable
data class FixedExpenseItem(
    val id: String,
    val title: String,
    val amountCnyFen: Long,
    val dueDayOfMonth: Int,
    val categoryId: String,
    val matchMerchantKeyword: String? = null,
    val enabled: Boolean = true,
    val createdAtEpochMs: Long = 0,
    val updatedAtEpochMs: Long = createdAtEpochMs,
    val deletedAtEpochMs: Long? = null,
)

@Serializable
data class CategoryDefinition(
    val id: String,
    val name: String,
    val iconKey: String,
    val colorHex: Long,
    val sortOrder: Int,
    val isSystem: Boolean = true,
)

@Serializable
data class UiNodeSnapshot(
    val text: String? = null,
    val contentDescription: String? = null,
    val viewIdResourceName: String? = null,
    val className: String? = null,
    val boundsLeft: Int = 0,
    val boundsTop: Int = 0,
    val boundsRight: Int = 0,
    val boundsBottom: Int = 0,
    val isClickable: Boolean = false,
)

@Serializable
data class ScreenSnapshot(
    val packageName: String,
    val windowClassName: String? = null,
    val capturedAtEpochMs: Long,
    val nodes: List<UiNodeSnapshot>,
)

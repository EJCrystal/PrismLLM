package dev.soven.prismllm.admin.domain

import dev.soven.prismllm.shared.redaction.RedactionHitSummary

/** 一次请求的脱敏元数据；不保存提示词、响应正文或任何原值。 */
data class RedactionRequestRecord(
    val id: Long,
    val requestId: String,
    val createdAt: Long,
    val clientKeyId: String?,
    val clientKeyName: String?,
    val modelAlias: String,
    val protocol: String,
    val hitCount: Int,
    val maskedCount: Int,
    val warnedCount: Int,
    val restoredCount: Int,
    val unrecoveredCount: Int,
    val blocked: Boolean,
    val kinds: Map<String, Int>,
    val hits: List<RedactionHitSummary>,
)

data class RedactionKindCount(val kind: String, val count: Long)

data class RedactionGroupCount(
    val id: String?,
    val name: String,
    val requests: Long,
    val maskedCount: Long,
)

data class RedactionDailyPoint(
    val bucketStart: Long,
    val requests: Long,
    val maskedCount: Long,
    val warnedCount: Long = 0,
    val blockedRequests: Long = 0,
)

data class RedactionValueRecord(
    val placeholder: String,
    val kind: String,
    val count: Long,
    val restoredCount: Long,
    val lastSeenAt: Long,
    val requestCount: Long = 0,
    val unrecoveredRequests: Long = 0,
)

data class RedactionStatsRecord(
    val from: Long,
    val to: Long,
    val days: Int,
    val requests: Long,
    val maskedCount: Long,
    val warnedCount: Long,
    val distinctValues: Long,
    val restoredCount: Long,
    val unrecoveredCount: Long,
    val blockedRequests: Long,
    val byKind: List<RedactionKindCount>,
    val byModel: List<RedactionGroupCount>,
    val byClientKey: List<RedactionGroupCount>,
    val daily: List<RedactionDailyPoint>,
    val topValues: List<RedactionValueRecord>,
    val hourly: List<RedactionDailyPoint> = emptyList(),
    val availableModels: List<String> = emptyList(),
    val availableClientKeys: List<RedactionGroupCount> = emptyList(),
)

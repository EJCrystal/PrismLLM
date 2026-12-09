package dev.soven.prismllm.admin.domain

/** 上游模型目录定时同步的全局计划。 */
data class UpstreamModelSyncSettingsRecord(
    val cronExpression: String,
    val updatedAt: Long,
)

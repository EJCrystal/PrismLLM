package dev.soven.prismllm.channel.domain

/** 全局模型测试与检测开关配置。 */
data class ModelTestSettingsRecord(
    val defaultPrompt: String,
    val updatedAt: Long,
    val iqTestEnabled: Boolean = true,
    val fingerprintTestEnabled: Boolean = true,
)

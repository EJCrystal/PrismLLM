package dev.soven.prismllm.admin.persistence

import org.jetbrains.exposed.v1.core.Table

/** 上游模型目录定时同步的单行配置。 */
object UpstreamModelSyncSettingsTable : Table("upstream_model_sync_settings") {
    val id = integer("id")
    val cronExpression = varchar("cron_expression", 100)
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

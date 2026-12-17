package dev.soven.prismllm.admin.persistence

import org.jetbrains.exposed.v1.core.Table

object RedactionSettingsTable : Table("redaction_settings") {
    val id = integer("id")
    val settings = text("settings")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

object RedactionRequestLogsTable : Table("redaction_request_logs") {
    val id = long("id").autoIncrement()
    val requestId = varchar("request_id", 64)
    val createdAt = long("created_at")
    val clientKeyId = varchar("client_key_id", 64).nullable()
    val clientKeyName = varchar("client_key_name", 200).nullable()
    val modelAlias = varchar("model_alias", 200)
    val protocol = varchar("protocol", 32)
    val hitCount = integer("hit_count")
    val maskedCount = integer("masked_count")
    val warnedCount = integer("warned_count")
    val restoredCount = integer("restored_count")
    val unrecoveredCount = integer("unrecovered_count")
    val blocked = bool("blocked")
    val kindsJson = text("kinds_json")

    override val primaryKey = PrimaryKey(id)
}

object RedactionHitsTable : Table("redaction_hits") {
    val id = long("id").autoIncrement()
    val requestId = varchar("request_id", 64)
    val createdAt = long("created_at")
    val placeholder = varchar("placeholder", 128)
    val kind = varchar("kind", 64)
    val action = varchar("action", 16)
    val requestCount = integer("request_count")
    val restoredCount = integer("restored_count")

    override val primaryKey = PrimaryKey(id)
}

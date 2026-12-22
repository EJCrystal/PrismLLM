package dev.soven.prismllm.admin.persistence

import dev.soven.prismllm.admin.domain.RedactionDailyPoint
import dev.soven.prismllm.admin.domain.RedactionGroupCount
import dev.soven.prismllm.admin.domain.RedactionKindCount
import dev.soven.prismllm.admin.domain.RedactionRequestRecord
import dev.soven.prismllm.admin.domain.RedactionStatsRecord
import dev.soven.prismllm.admin.domain.RedactionValueRecord
import dev.soven.prismllm.shared.redaction.RedactionHitSummary
import dev.soven.prismllm.shared.redaction.RedactionSessionSummary
import dev.soven.prismllm.shared.redaction.RedactionSettings
import dev.soven.prismllm.shared.redaction.normalizeRedactionSettings
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.upsert
import org.slf4j.LoggerFactory

/**
 * 脱敏设置与统计持久化。
 *
 * 统计只写入请求元数据、占位符、类型和次数；任何原值都不会经过这里。
 */
class RedactionRepository(
    private val database: Database,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(RedactionRepository::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val settingsMutex = Mutex()

    @Volatile
    private var cachedSettings: RedactionSettings? = null

    suspend fun load(): RedactionSettings = settingsMutex.withLock {
        cachedSettings?.let { return@withLock it }
        val loaded = suspendTransaction(database) {
            RedactionSettingsTable.selectAll()
                .where { RedactionSettingsTable.id eq SINGLETON_ID }
                .singleOrNull()
                ?.let { row ->
                    runCatching { json.decodeFromString<RedactionSettings>(row[RedactionSettingsTable.settings]) }
                        .onFailure { logger.warn("redaction settings unreadable; falling back to defaults", it) }
                        .getOrNull()
                }
                ?: RedactionSettings()
        }.let { normalizeSafely(it) }
        cachedSettings = loaded
        loaded
    }

    suspend fun save(input: RedactionSettings): RedactionSettings = settingsMutex.withLock {
        withContext(NonCancellable) {
            val normalized = normalizeRedactionSettings(input)
            val updatedAt = nowMs()
            val saved = normalized.copy(updatedAt = updatedAt)
            val encoded = json.encodeToString(saved)
            suspendTransaction(database) {
                RedactionSettingsTable.upsert(RedactionSettingsTable.id) {
                    it[id] = SINGLETON_ID
                    it[settings] = encoded
                    it[RedactionSettingsTable.updatedAt] = updatedAt
                }
            }
            cachedSettings = saved
            saved
        }
    }

    suspend fun record(
        requestId: String,
        createdAt: Long,
        clientKeyId: String?,
        clientKeyName: String?,
        modelAlias: String,
        protocol: String,
        summary: RedactionSessionSummary,
    ): Long? {
        if (summary.hitCount <= 0) return null
        val kindsJson = buildJsonObject {
            summary.kinds.forEach { (kind, count) -> put(kind, count) }
        }.toString()
        return try {
            suspendTransaction(database) {
                val id = RedactionRequestLogsTable.insert {
                    it[RedactionRequestLogsTable.requestId] = requestId.take(64)
                    it[RedactionRequestLogsTable.createdAt] = createdAt
                    it[RedactionRequestLogsTable.clientKeyId] = clientKeyId?.take(64)
                    it[RedactionRequestLogsTable.clientKeyName] = clientKeyName?.take(200)
                    it[RedactionRequestLogsTable.modelAlias] = modelAlias.take(200)
                    it[RedactionRequestLogsTable.protocol] = protocol.take(32)
                    it[hitCount] = summary.hitCount
                    it[maskedCount] = summary.maskedCount
                    it[warnedCount] = summary.warnedCount
                    it[restoredCount] = summary.restoredCount
                    it[unrecoveredCount] = summary.unrecoveredCount
                    it[blocked] = summary.blocked
                    it[RedactionRequestLogsTable.kindsJson] = kindsJson
                } get RedactionRequestLogsTable.id
                for (hit in summary.hits) {
                    RedactionHitsTable.insert {
                        it[RedactionHitsTable.requestId] = requestId.take(64)
                        it[RedactionHitsTable.createdAt] = createdAt
                        it[placeholder] = hit.placeholder.take(128)
                        it[kind] = hit.kind.take(64)
                        it[action] = hit.action.take(16)
                        it[requestCount] = hit.requestCount
                        it[restoredCount] = hit.restoredCount
                    }
                }
                id
            }
        } catch (cause: kotlinx.coroutines.CancellationException) {
            throw cause
        } catch (cause: Exception) {
            logger.warn("redaction stats write failed, requestId={}", requestId, cause)
            null
        }
    }

    suspend fun stats(
        days: Int,
        timezoneOffsetMinutes: Int = 0,
        timezone: String? = null,
    ): RedactionStatsRecord = suspendTransaction(database) {
        val to = nowMs()
        val windowDays = days.coerceIn(1, 90)
        val zone = timezone?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
            runCatching { ZoneId.of(name) }.getOrNull()
        }
        val offset = timezoneOffsetMinutes.coerceIn(-840, 840) * 60_000L
        val from = windowStartMs(to, windowDays, zone, offset)
        val summary = exec(
            """
            select count(*) as requests,
                   coalesce(sum(masked_count), 0) as masked_count,
                   coalesce(sum(warned_count), 0) as warned_count,
                   coalesce(sum(restored_count), 0) as restored_count,
                   coalesce(sum(unrecovered_count), 0) as unrecovered_count,
                   coalesce(sum(case when blocked then 1 else 0 end), 0) as blocked_requests
            from redaction_request_logs
            where created_at >= ?
            """.trimIndent(),
            listOf(LongColumnType() to from),
        ) { result ->
            if (!result.next()) null else RedactionSummaryRow(
                requests = result.getLong("requests"),
                maskedCount = result.getLong("masked_count"),
                warnedCount = result.getLong("warned_count"),
                restoredCount = result.getLong("restored_count"),
                unrecoveredCount = result.getLong("unrecovered_count"),
                blockedRequests = result.getLong("blocked_requests"),
            )
        } ?: RedactionSummaryRow()

        val distinctValues = exec(
            "select count(distinct placeholder) as value_count from redaction_hits where created_at >= ?",
            listOf(LongColumnType() to from),
        ) { result -> if (result.next()) result.getLong("value_count") else 0L } ?: 0L

        val byKind = exec(
            "select kind, coalesce(sum(request_count), 0) as count from redaction_hits where created_at >= ? group by kind order by count desc, kind",
            listOf(LongColumnType() to from),
        ) { result ->
            buildList {
                while (result.next()) add(RedactionKindCount(result.getString("kind"), result.getLong("count")))
            }
        }.orEmpty()

        val allModels = exec(
            """
            select model_alias as name, count(*) as requests, coalesce(sum(masked_count), 0) as masked_count
            from redaction_request_logs where created_at >= ?
            group by model_alias order by masked_count desc, requests desc, model_alias limit 200
            """.trimIndent(),
            listOf(LongColumnType() to from),
        ) { result ->
            buildList {
                while (result.next()) add(RedactionGroupCount(null, result.getString("name"), result.getLong("requests"), result.getLong("masked_count")))
            }
        }.orEmpty()
        val byModel = allModels.take(10)

        val allClientKeys = exec(
            """
            select coalesce(client_key_id, '$UNASSIGNED_CLIENT_KEY') as id,
                   coalesce(max(client_key_name), client_key_id, '未知密钥') as name,
                   count(*) as requests, coalesce(sum(masked_count), 0) as masked_count
            from redaction_request_logs where created_at >= ?
            group by client_key_id order by masked_count desc, requests desc limit 200
            """.trimIndent(),
            listOf(LongColumnType() to from),
        ) { result ->
            buildList {
                while (result.next()) add(
                    RedactionGroupCount(
                        id = result.getString("id"),
                        name = result.getString("name"),
                        requests = result.getLong("requests"),
                        maskedCount = result.getLong("masked_count"),
                    ),
                )
            }
        }.orEmpty()
        val byClientKey = allClientKeys.take(10)

        val daily = if (zone != null) {
            exec(
                """
                select (to_timestamp(created_at / 1000.0) at time zone ?)::date as day,
                       count(*) as requests,
                       coalesce(sum(masked_count), 0) as masked_count,
                       coalesce(sum(warned_count), 0) as warned_count,
                       coalesce(sum(case when blocked then 1 else 0 end), 0) as blocked_requests
                from redaction_request_logs where created_at >= ?
                group by day order by day
                """.trimIndent(),
                listOf(TextColumnType() to zone.id, LongColumnType() to from),
            ) { result ->
                buildList {
                    while (result.next()) {
                        val day = LocalDate.parse(result.getString("day"))
                        add(
                            RedactionDailyPoint(
                                bucketStart = day.atStartOfDay(zone).toInstant().toEpochMilli(),
                                requests = result.getLong("requests"),
                                maskedCount = result.getLong("masked_count"),
                                warnedCount = result.getLong("warned_count"),
                                blockedRequests = result.getLong("blocked_requests"),
                            ),
                        )
                    }
                }
            }.orEmpty()
        } else {
            val width = DAY_MS
            val firstBucket = Math.floorDiv(from + offset, width)
            exec(
                """
                select ((created_at + ?) / ? - ?) as bucket,
                       count(*) as requests,
                       coalesce(sum(masked_count), 0) as masked_count,
                       coalesce(sum(warned_count), 0) as warned_count,
                       coalesce(sum(case when blocked then 1 else 0 end), 0) as blocked_requests
                from redaction_request_logs where created_at >= ?
                group by bucket order by bucket
                """.trimIndent(),
                listOf(
                    LongColumnType() to offset,
                    LongColumnType() to width,
                    LongColumnType() to firstBucket,
                    LongColumnType() to from,
                ),
            ) { result ->
                buildList {
                    while (result.next()) add(
                        RedactionDailyPoint(
                            bucketStart = (firstBucket + result.getLong("bucket")) * width - offset,
                            requests = result.getLong("requests"),
                            maskedCount = result.getLong("masked_count"),
                            warnedCount = result.getLong("warned_count"),
                            blockedRequests = result.getLong("blocked_requests"),
                        ),
                    )
                }
            }.orEmpty()
        }

        val hourly = if (windowDays == 1) {
            if (zone != null) {
                exec(
                    """
                    select (created_at - (
                               extract(minute from (to_timestamp(created_at / 1000.0) at time zone ?))::bigint * 60000
                               + floor(extract(second from (to_timestamp(created_at / 1000.0) at time zone ?)))::bigint * 1000
                               + (((created_at % 1000) + 1000) % 1000)
                           )) as bucket_start,
                           count(*) as requests,
                           coalesce(sum(masked_count), 0) as masked_count,
                           coalesce(sum(warned_count), 0) as warned_count,
                           coalesce(sum(case when blocked then 1 else 0 end), 0) as blocked_requests
                    from redaction_request_logs where created_at >= ?
                    group by bucket_start order by bucket_start
                    """.trimIndent(),
                    listOf(TextColumnType() to zone.id, TextColumnType() to zone.id, LongColumnType() to from),
                ) { result ->
                    buildList {
                        while (result.next()) add(
                            RedactionDailyPoint(
                                bucketStart = result.getLong("bucket_start"),
                                requests = result.getLong("requests"),
                                maskedCount = result.getLong("masked_count"),
                                warnedCount = result.getLong("warned_count"),
                                blockedRequests = result.getLong("blocked_requests"),
                            ),
                        )
                    }
                }.orEmpty()
            } else {
                val width = HOUR_MS
                val firstBucket = Math.floorDiv(from + offset, width)
                exec(
                    """
                    select ((created_at + ?) / ? - ?) as bucket,
                           count(*) as requests,
                           coalesce(sum(masked_count), 0) as masked_count,
                           coalesce(sum(warned_count), 0) as warned_count,
                           coalesce(sum(case when blocked then 1 else 0 end), 0) as blocked_requests
                    from redaction_request_logs where created_at >= ?
                    group by bucket order by bucket
                    """.trimIndent(),
                    listOf(
                        LongColumnType() to offset,
                        LongColumnType() to width,
                        LongColumnType() to firstBucket,
                        LongColumnType() to from,
                    ),
                ) { result ->
                    buildList {
                        while (result.next()) add(
                            RedactionDailyPoint(
                                bucketStart = (firstBucket + result.getLong("bucket")) * width - offset,
                                requests = result.getLong("requests"),
                                maskedCount = result.getLong("masked_count"),
                                warnedCount = result.getLong("warned_count"),
                                blockedRequests = result.getLong("blocked_requests"),
                            ),
                        )
                    }
                }.orEmpty()
            }
        } else {
            emptyList()
        }

        val topValues = exec(
            """
            select placeholder, kind, coalesce(sum(request_count), 0) as count,
                   coalesce(sum(restored_count), 0) as restored_count, max(created_at) as last_seen,
                   count(*) as request_count,
                   coalesce(sum(case when action = 'mask' and restored_count = 0 then 1 else 0 end), 0) as unrecovered_requests
            from redaction_hits where created_at >= ?
            group by placeholder, kind order by count desc, last_seen desc limit 10
            """.trimIndent(),
            listOf(LongColumnType() to from),
        ) { result ->
            buildList {
                while (result.next()) add(
                    RedactionValueRecord(
                        placeholder = result.getString("placeholder"),
                        kind = result.getString("kind"),
                        count = result.getLong("count"),
                        restoredCount = result.getLong("restored_count"),
                        lastSeenAt = result.getLong("last_seen"),
                        requestCount = result.getLong("request_count"),
                        unrecoveredRequests = result.getLong("unrecovered_requests"),
                    ),
                )
            }
        }.orEmpty()

        RedactionStatsRecord(
            from = from,
            to = to,
            days = windowDays,
            requests = summary.requests,
            maskedCount = summary.maskedCount,
            warnedCount = summary.warnedCount,
            distinctValues = distinctValues,
            restoredCount = summary.restoredCount,
            unrecoveredCount = summary.unrecoveredCount,
            blockedRequests = summary.blockedRequests,
            byKind = byKind,
            byModel = byModel,
            byClientKey = byClientKey,
            daily = daily,
            topValues = topValues,
            hourly = hourly,
            availableModels = allModels.map { it.name },
            availableClientKeys = allClientKeys,
        )
    }

    suspend fun listRequests(
        days: Int,
        limit: Int,
        model: String? = null,
        clientKeyId: String? = null,
        query: String? = null,
        beforeId: Long? = null,
        beforeCreatedAt: Long? = null,
        kind: String? = null,
        protocol: String? = null,
        action: String? = null,
        blocked: Boolean? = null,
        unrecoveredOnly: Boolean = false,
        fromOverride: Long? = null,
        toOverride: Long? = null,
        timezoneOffsetMinutes: Int = 0,
        timezone: String? = null,
    ): List<RedactionRequestRecord> = suspendTransaction(database) {
        val windowDays = days.coerceIn(1, 90)
        val zone = timezone?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
            runCatching { ZoneId.of(name) }.getOrNull()
        }
        val offset = timezoneOffsetMinutes.coerceIn(-840, 840) * 60_000L
        val from = fromOverride ?: windowStartMs(nowMs(), windowDays, zone, offset)
        val conditions = mutableListOf("r.created_at >= ?")
        val args = mutableListOf<Pair<org.jetbrains.exposed.v1.core.IColumnType<*>, Any?>>(LongColumnType() to from)
        if (toOverride != null) {
            conditions += "r.created_at < ?"
            args += LongColumnType() to toOverride
        }
        if (beforeId != null) {
            if (beforeCreatedAt != null) {
                conditions += "(r.created_at, r.id) < (?, ?)"
                args += LongColumnType() to beforeCreatedAt
                args += LongColumnType() to beforeId
            } else {
                conditions += "(r.created_at, r.id) < (select created_at, id from redaction_request_logs where id = ?)"
                args += LongColumnType() to beforeId
            }
        }
        if (!model.isNullOrBlank()) {
            conditions += "r.model_alias = ?"
            args += TextColumnType() to model.trim()
        }
        if (!clientKeyId.isNullOrBlank()) {
            val trimmed = clientKeyId.trim()
            if (trimmed == UNASSIGNED_CLIENT_KEY) {
                conditions += "r.client_key_id is null"
            } else {
                conditions += "r.client_key_id = ?"
                args += TextColumnType() to trimmed
            }
        }
        if (!protocol.isNullOrBlank()) {
            conditions += "r.protocol = ?"
            args += TextColumnType() to protocol.trim()
        }
        if (!kind.isNullOrBlank()) {
            conditions += "jsonb_exists(r.kinds_json::jsonb, ?)"
            args += TextColumnType() to kind.trim().uppercase()
        }
        when (action?.trim()?.lowercase()) {
            "block" -> conditions += "r.blocked = true"
            "warn" -> conditions += "r.warned_count > 0"
            "mask" -> conditions += "((not r.blocked and r.masked_count > 0) or exists (select 1 from redaction_hits h where h.request_id = r.request_id and h.created_at = r.created_at and h.action = 'mask'))"
        }
        if (blocked != null) {
            conditions += "r.blocked = ?"
            args += org.jetbrains.exposed.v1.core.BooleanColumnType() to blocked
        }
        if (unrecoveredOnly) {
            conditions += "r.unrecovered_count > 0"
        }
        if (!query.isNullOrBlank()) {
            val like = "%" + escapeLike(query.trim()) + "%"
            conditions += "(r.request_id ilike ? escape '\\' or exists (select 1 from redaction_hits h where h.request_id = r.request_id and (h.placeholder ilike ? escape '\\' or h.kind ilike ? escape '\\')))"
            args += TextColumnType() to like
            args += TextColumnType() to like
            args += TextColumnType() to like
        }
        val sql = """
            select r.id, r.request_id, r.created_at, r.client_key_id, r.client_key_name, r.model_alias, r.protocol,
                   r.hit_count, r.masked_count, r.warned_count, r.restored_count, r.unrecovered_count, r.blocked, r.kinds_json
            from redaction_request_logs r
            where ${conditions.joinToString(" and ")}
            order by r.created_at desc, r.id desc
            limit ?
        """.trimIndent()
        args += org.jetbrains.exposed.v1.core.IntegerColumnType() to limit.coerceIn(1, 200)
        val rows = exec(sql, args) { result ->
            buildList {
                while (result.next()) {
                    add(
                        RawRequestRow(
                            id = result.getLong("id"),
                            requestId = result.getString("request_id"),
                            createdAt = result.getLong("created_at"),
                            clientKeyId = result.getString("client_key_id"),
                            clientKeyName = result.getString("client_key_name"),
                            modelAlias = result.getString("model_alias"),
                            protocol = result.getString("protocol"),
                            hitCount = result.getInt("hit_count"),
                            maskedCount = result.getInt("masked_count"),
                            warnedCount = result.getInt("warned_count"),
                            restoredCount = result.getInt("restored_count"),
                            unrecoveredCount = result.getInt("unrecovered_count"),
                            blocked = result.getBoolean("blocked"),
                            kindsJson = result.getString("kinds_json"),
                        ),
                    )
                }
            }
        }.orEmpty()
        if (rows.isEmpty()) return@suspendTransaction emptyList()
        val requestIds = rows.map { it.requestId }
        val hitsByRequest = LinkedHashMap<String, MutableList<RedactionHitSummary>>()
        val placeholders = requestIds.joinToString(",") { "?" }
        val hitArgs = requestIds.map { TextColumnType() to it }
        exec(
            "select request_id, placeholder, kind, action, request_count, restored_count from redaction_hits where request_id in ($placeholders) order by id",
            hitArgs,
        ) { result ->
            while (result.next()) {
                val requestId = result.getString("request_id")
                hitsByRequest.getOrPut(requestId) { ArrayList() } += RedactionHitSummary(
                    placeholder = result.getString("placeholder"),
                    kind = result.getString("kind"),
                    action = result.getString("action"),
                    requestCount = result.getInt("request_count"),
                    restoredCount = result.getInt("restored_count"),
                )
            }
        }
        rows.map { row ->
            RedactionRequestRecord(
                id = row.id,
                requestId = row.requestId,
                createdAt = row.createdAt,
                clientKeyId = row.clientKeyId,
                clientKeyName = row.clientKeyName,
                modelAlias = row.modelAlias,
                protocol = row.protocol,
                hitCount = row.hitCount,
                maskedCount = row.maskedCount,
                warnedCount = row.warnedCount,
                restoredCount = row.restoredCount,
                unrecoveredCount = row.unrecoveredCount,
                blocked = row.blocked,
                kinds = parseKinds(row.kindsJson),
                hits = hitsByRequest[row.requestId].orEmpty(),
            )
        }
    }

    suspend fun listValues(
        days: Int,
        limit: Int,
        offset: Int = 0,
        kind: String? = null,
        query: String? = null,
        sort: String? = null,
        unrecoveredOnly: Boolean = false,
        timezoneOffsetMinutes: Int = 0,
        timezone: String? = null,
    ): List<RedactionValueRecord> = suspendTransaction(database) {
        val windowDays = days.coerceIn(1, 90)
        val zone = timezone?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
            runCatching { ZoneId.of(name) }.getOrNull()
        }
        val tzOffset = timezoneOffsetMinutes.coerceIn(-840, 840) * 60_000L
        val from = windowStartMs(nowMs(), windowDays, zone, tzOffset)
        val conditions = mutableListOf("created_at >= ?")
        val args = mutableListOf<Pair<org.jetbrains.exposed.v1.core.IColumnType<*>, Any?>>(LongColumnType() to from)
        if (!kind.isNullOrBlank()) {
            conditions += "kind = ?"
            args += TextColumnType() to kind.trim().uppercase()
        }
        if (!query.isNullOrBlank()) {
            val like = "%" + escapeLike(query.trim()) + "%"
            conditions += "(placeholder ilike ? escape '\\' or kind ilike ? escape '\\')"
            args += TextColumnType() to like
            args += TextColumnType() to like
        }
        val havingClause = if (unrecoveredOnly) {
            "having coalesce(sum(case when action = 'mask' and restored_count = 0 then 1 else 0 end), 0) > 0"
        } else {
            ""
        }
        val orderBy = when (sort?.trim()?.lowercase()) {
            "recent" -> "last_seen desc, count desc, placeholder asc"
            "unrecovered" -> "unrecovered_requests desc, count desc, last_seen desc, placeholder asc"
            "requests" -> "request_count desc, count desc, last_seen desc, placeholder asc"
            else -> "count desc, last_seen desc, placeholder asc"
        }
        val sql = """
            select placeholder, kind, coalesce(sum(request_count), 0) as count,
                   coalesce(sum(restored_count), 0) as restored_count, max(created_at) as last_seen,
                   count(*) as request_count,
                   coalesce(sum(case when action = 'mask' and restored_count = 0 then 1 else 0 end), 0) as unrecovered_requests
            from redaction_hits where ${conditions.joinToString(" and ")}
            group by placeholder, kind
            $havingClause
            order by $orderBy
            limit ? offset ?
        """.trimIndent()
        args += org.jetbrains.exposed.v1.core.IntegerColumnType() to limit.coerceIn(1, 200)
        args += org.jetbrains.exposed.v1.core.IntegerColumnType() to offset.coerceAtLeast(0)
        exec(sql, args) { result ->
            buildList {
                while (result.next()) add(
                    RedactionValueRecord(
                        placeholder = result.getString("placeholder"),
                        kind = result.getString("kind"),
                        count = result.getLong("count"),
                        restoredCount = result.getLong("restored_count"),
                        lastSeenAt = result.getLong("last_seen"),
                        requestCount = result.getLong("request_count"),
                        unrecoveredRequests = result.getLong("unrecovered_requests"),
                    ),
                )
            }
        }.orEmpty()
    }

    private fun windowStartMs(now: Long, windowDays: Int, zone: ZoneId?, offsetMs: Long): Long {
        if (windowDays <= 1) return now - DAY_MS
        return if (zone != null) {
            Instant.ofEpochMilli(now)
                .atZone(zone)
                .toLocalDate()
                .minusDays((windowDays - 1).toLong())
                .atStartOfDay(zone)
                .toInstant()
                .toEpochMilli()
        } else {
            (Math.floorDiv(now + offsetMs, DAY_MS) - (windowDays - 1).toLong()) * DAY_MS - offsetMs
        }
    }

    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    suspend fun deleteOlderThan(cutoff: Long): Long = suspendTransaction(database) {
        RedactionHitsTable.deleteWhere { createdAt less cutoff }.toLong() +
            RedactionRequestLogsTable.deleteWhere { createdAt less cutoff }.toLong()
    }

    private fun normalizeSafely(input: RedactionSettings): RedactionSettings = try {
        normalizeRedactionSettings(input).copy(updatedAt = input.updatedAt)
    } catch (cause: IllegalArgumentException) {
        logger.warn("stored redaction settings invalid; falling back to defaults: {}", cause.message)
        RedactionSettings()
    }

    private fun parseKinds(raw: String): Map<String, Int> = runCatching {
        val obj = Json.parseToJsonElement(raw) as? JsonObject ?: return@runCatching emptyMap()
        obj.mapValues { (_, value) -> value.jsonPrimitive.int }
    }.getOrDefault(emptyMap())

    private data class RedactionSummaryRow(
        val requests: Long = 0,
        val maskedCount: Long = 0,
        val warnedCount: Long = 0,
        val restoredCount: Long = 0,
        val unrecoveredCount: Long = 0,
        val blockedRequests: Long = 0,
    )

    private data class RawRequestRow(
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
        val kindsJson: String,
    )

    private companion object {
        const val SINGLETON_ID = 1
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 86_400_000L
        const val UNASSIGNED_CLIENT_KEY = "__unassigned_key__"
    }
}

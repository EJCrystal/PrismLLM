package dev.soven.prismllm.requestlog.persistence

import dev.soven.prismllm.requestlog.domain.partialCost
import dev.soven.prismllm.requestlog.domain.attemptOutcome
import dev.soven.prismllm.shared.domain.FailureStage
import dev.soven.prismllm.shared.domain.GatewayProtocol
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.requestlog.domain.RequestLogQuery
import dev.soven.prismllm.requestlog.domain.RequestLogFilterOption
import dev.soven.prismllm.requestlog.domain.RequestLogFilterOptions
import dev.soven.prismllm.requestlog.domain.UpstreamAttemptRecord
import dev.soven.prismllm.requestlog.infra.RequestBodyCodec
import dev.soven.prismllm.requestlog.infra.UpstreamAttemptCodec
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.pricing.persistence.PricingTierCodec
import dev.soven.prismllm.requestlog.domain.CleanupResult
import dev.soven.prismllm.requestlog.domain.UsageGroup
import dev.soven.prismllm.requestlog.domain.UsageReport
import dev.soven.prismllm.requestlog.domain.UsageReportQuery
import dev.soven.prismllm.requestlog.domain.UsageTotal
import dev.soven.prismllm.requestlog.domain.UsageTrendPoint
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.avg
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.countDistinct
import org.jetbrains.exposed.v1.core.div
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.minus
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.math.BigDecimal
import java.util.Base64
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

data class LegacyRequestBodyRow(val logId: Long, val bodyBase64: String)

/**
 * 请求日志持久化。请求正文在单独表中按需保存，成功响应正文不保存。
 *
 * @author 文杰
 * @since 2026-10-21
 */
class RequestLogRepository(
    private val database: Database,
    private val nameResolver: RequestLogNameResolver,
) {
    private val logger = LoggerFactory.getLogger(RequestLogRepository::class.java)
    private val failoverAggregate: org.jetbrains.exposed.v1.core.Expression<Long?> = run {
        val attempts = coalesce(RequestLogs.upstreamAttempts, org.jetbrains.exposed.v1.core.intLiteral(1))
            .castTo(LongColumnType())
        val normalized = Case()
            .When(attempts less org.jetbrains.exposed.v1.core.longLiteral(1L), org.jetbrains.exposed.v1.core.longLiteral(1L))
            .Else(attempts)
        normalized.sum() - RequestLogs.id.count()
    }

    private companion object {
        const val UNASSIGNED_CLIENT_KEY = "__unassigned_key__"
        const val UNASSIGNED_CHANNEL = "__unrouted__"
        const val UNASSIGNED_MODEL = "__unresolved_model__"
        const val UNASSIGNED_CHANNEL_KEY = "__unassigned_channel_key__"
        const val UNASSIGNED_PROTOCOL = "__unknown_protocol__"
    }

    suspend fun insert(record: RequestLogRecord, eventId: String? = null): Boolean =
        insertWithId(record, eventId) != null

    suspend fun insertWithId(record: RequestLogRecord, eventId: String? = null): Long? = suspendTransaction(database) {
        if (eventId != null) {
            maxAttempts = 1
            queryTimeout = 3
            exec("SET LOCAL statement_timeout = '3s'")
            val inserted = exec(
                "insert into durable_request_log_receipts (event_id, created_at) values (?, ?) " +
                    "on conflict (event_id) do nothing returning event_id",
                listOf(TextColumnType() to eventId, LongColumnType() to System.currentTimeMillis()),
                org.jetbrains.exposed.v1.core.statements.StatementType.SELECT,
            ) { it.next() } ?: false
            if (!inserted) return@suspendTransaction null
        }
        val logId = RequestLogs.insert {
            it[requestId] = record.requestId
            it[traceId] = record.traceId
            it[clientKeyId] = record.clientKeyId
            it[clientKeyName] = record.clientKeyName
            it[clientIp] = record.clientIp
            it[clientUserAgent] = record.clientUserAgent
            it[alias] = record.alias
            it[channelId] = record.channelId
            it[channelName] = record.channelName
            it[channelKeyId] = record.channelKeyId
            it[channelKeyName] = record.channelKeyName
            it[upstreamModel] = record.upstreamModel
            it[protocol] = record.protocol.value
            it[upstreamProtocol] = record.upstreamProtocol?.value
            it[stream] = record.stream
            it[statusCode] = record.statusCode
            it[firstTokenMs] = record.firstTokenMs
            it[totalMs] = record.totalMs
            it[inputTokens] = record.inputTokens
            it[outputTokens] = record.outputTokens
            it[cachedTokens] = record.cachedTokens
            it[cachedWriteTokens] = record.cachedWriteTokens
            it[reasoningTokens] = record.reasoningTokens
            it[reasoningEffort] = record.reasoningEffort
            it[reasoningMode] = record.reasoningMode
            it[totalTokens] = record.totalTokens
            it[usageKnown] = record.usageKnown
            it[costAmount] = record.costAmount
            it[partialCost] = record.partialCost
            it[costCurrency] = record.costCurrency
            it[inputPricePerMillion] = record.inputPricePerMillion
            it[outputPricePerMillion] = record.outputPricePerMillion
            it[cachedInputPricePerMillion] = record.cachedInputPricePerMillion
            it[cachedInputWritePricePerMillion] = record.cachedInputWritePricePerMillion
            it[pricingMode] = record.pricingMode.value
            it[perRequestPrice] = record.perRequestPrice
            it[priceTiersJson] = PricingTierCodec.encode(record.priceTiers)
            it[errorCode] = record.errorCode
            it[failureStage] = record.failureStage?.value
            it[errorMessage] = record.errorMessage
            it[upstreamErrorCode] = record.upstreamErrorCode
            it[upstreamErrorBody] = record.upstreamErrorBody
            it[upstreamAttempts] = record.upstreamAttempts
            it[attemptsJson] = UpstreamAttemptCodec.encode(record.attempts)
            it[requestBodySizeBytes] = record.requestBodySizeBytes
            it[requestBodySizeExact] = record.requestBodySizeExact
            it[requestBodyCaptured] = record.requestBody != null
            it[requestBodyTruncated] = record.requestBodyTruncated
            it[createdAt] = record.createdAt
            it[healthIndexed] = true
        }[RequestLogs.id]
        record.requestBody?.let { body ->
            RequestLogBodies.insert {
                it[RequestLogBodies.logId] = logId
                it[bodyBase64] = null
                it[bodyGzip] = RequestBodyCodec.compress(body)
            }
        }
        indexAttempts(logId, record)
        logId
    }

    suspend fun findRequestBody(logId: Long): String? = suspendTransaction(database) {
        RequestLogBodies.select(RequestLogBodies.bodyBase64, RequestLogBodies.bodyGzip)
            .where { RequestLogBodies.logId eq logId }
            .singleOrNull()
            ?.let { row ->
                row[RequestLogBodies.bodyGzip]?.let(RequestBodyCodec::decompress)
                    ?: row[RequestLogBodies.bodyBase64]?.let {
                        Base64.getDecoder().decode(it).toString(Charsets.UTF_8)
                    }
            }
    }

    suspend fun countLegacyRequestBodyRows(): Long = suspendTransaction(database) {
        RequestLogBodies.select(RequestLogBodies.logId)
            .where { RequestLogBodies.bodyGzip.isNull() and RequestLogBodies.bodyBase64.isNotNull() }
            .count()
    }

    suspend fun nextLegacyRequestBodyBatch(afterLogId: Long, limit: Int): List<LegacyRequestBodyRow> {
        require(limit in 1..100) { "limit must be between 1 and 100" }
        return suspendTransaction(database) {
            RequestLogBodies.select(RequestLogBodies.logId, RequestLogBodies.bodyBase64)
                .where {
                    RequestLogBodies.bodyGzip.isNull() and
                        RequestLogBodies.bodyBase64.isNotNull() and
                        (RequestLogBodies.logId greater afterLogId)
                }
                .orderBy(RequestLogBodies.logId to SortOrder.ASC)
                .limit(limit)
                .mapNotNull { row ->
                    row[RequestLogBodies.bodyBase64]?.let { body ->
                        LegacyRequestBodyRow(row[RequestLogBodies.logId], body)
                    }
                }
        }
    }

    /** 只压缩仍为 Base64 的行；并发或重试已处理的行返回 false，可安全跳过。 */
    suspend fun replaceLegacyRequestBody(logId: Long, gzip: ByteArray): Boolean = suspendTransaction(database) {
        RequestLogBodies.update({
            (RequestLogBodies.logId eq logId) and
                RequestLogBodies.bodyGzip.isNull() and
                RequestLogBodies.bodyBase64.isNotNull()
        }) {
            it[bodyGzip] = gzip
            it[bodyBase64] = null
        } > 0
    }

    /** Bounded, restart-safe historical indexing; live writes are indexed atomically above. */
    suspend fun indexHealthBatch(cutoff: Long, limit: Int = 250): Int {
        // Health indexing does not need pricing metadata. Read only the health
        // projection so damaged historical price tiers cannot block the batch.
        val ids = suspendTransaction(database) {
            RequestLogs.select(RequestLogs.id)
                .where { (RequestLogs.healthIndexed eq false) and (RequestLogs.createdAt greaterEq cutoff) }
                .orderBy(RequestLogs.createdAt to SortOrder.DESC, RequestLogs.id to SortOrder.DESC)
                .limit(limit).map { it[RequestLogs.id] }
        }
        return indexSelectedHealthBatch(ids)
    }

    /** Process IDs selected by one batch, even if another gateway indexes them first. */
    suspend fun indexSelectedHealthBatch(ids: List<Long>): Int {
        var firstFailure: Exception? = null
        for (id in ids) {
            try {
                indexHealthRecord(id)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                // A failed row transaction must not roll back or block its batch peers.
                logger.warn("Could not index channel health for request log {}", id, cause)
                if (firstFailure == null) firstFailure = cause
            }
        }
        firstFailure?.let { throw it }
        // A row may already have been indexed by another instance after this
        // batch selected it. The batch is still non-empty and the caller must
        // continue scanning rather than treating it as the end of the backlog.
        return ids.size
    }

    private suspend fun indexHealthRecord(id: Long): Boolean = suspendTransaction(database) {
        val row = RequestLogs.select(
            RequestLogs.id, RequestLogs.attemptsJson, RequestLogs.stream,
            RequestLogs.outputTokens, RequestLogs.usageKnown, RequestLogs.createdAt, RequestLogs.healthIndexed,
        ).where { RequestLogs.id eq id }.singleOrNull() ?: return@suspendTransaction false
        if (row[RequestLogs.healthIndexed]) return@suspendTransaction false
        indexAttempts(
            id, UpstreamAttemptCodec.decode(row[RequestLogs.attemptsJson]),
            row[RequestLogs.stream], row[RequestLogs.outputTokens],
            row[RequestLogs.usageKnown], row[RequestLogs.createdAt],
        )
        RequestLogs.update({ RequestLogs.id eq id }) { it[healthIndexed] = true }
        true
    }

    private fun indexAttempts(logId: Long, record: RequestLogRecord) = indexAttempts(
        logId, record.attempts, record.stream, record.outputTokens, record.usageKnown, record.createdAt,
    )

    private fun indexAttempts(
        logId: Long, attempts: List<UpstreamAttemptRecord>, stream: Boolean?,
        outputTokens: Long?, usageKnown: Boolean, createdAt: Long,
    ) {
        val indexed = attempts.filterNot { it.skipped }
        indexed.forEachIndexed { ordinal, attempt ->
            val channel = attempt.channelId ?: return@forEachIndexed
            RequestAttempts.insertIgnore {
                it[this.logId] = logId
                it[attemptIndex] = ordinal + 1
                it[channelId] = channel
                it[channelKeyId] = attempt.channelKeyId
                it[upstreamModel] = attempt.upstreamModel
                it[upstreamProtocol] = attempt.upstreamProtocol?.value
                it[this.stream] = stream
                it[outcome] = attemptOutcome(attempt).name
                it[errorCode] = attempt.upstreamErrorCode ?: attempt.errorCode
                it[statusCode] = attempt.upstreamErrorStatusCode ?: attempt.statusCode
                it[firstTokenMs] = attempt.firstTokenMs
                it[elapsedMs] = attempt.elapsedMs
                it[outputTokensPerAttempt] = true
                it[this.outputTokens] = attempt.billing?.outputTokens
                    ?: outputTokens?.takeIf { indexed.size == 1 && usageKnown && attempt.billing == null }
                it[this.createdAt] = createdAt
            }
        }
    }

    suspend fun list(limit: Int, beforeId: Long? = null): List<RequestLogRecord> = suspendTransaction(database) {
        logQuery(beforeId)
            .orderBy(RequestLogs.id, org.jetbrains.exposed.v1.core.SortOrder.DESC)
            .limit(limit.coerceIn(1, 500))
            .map(::toRecord)
    }

    suspend fun listForDisplay(limit: Int, beforeId: Long? = null, filters: RequestLogQuery = RequestLogQuery()): List<RequestLogRecord> = suspendTransaction(database) {
        val records = logQuery(beforeId).andWhere { listWhere(filters) }
            .orderBy(RequestLogs.id, org.jetbrains.exposed.v1.core.SortOrder.DESC)
            .limit(limit.coerceIn(1, 500))
            .map(::toRecord)
        val clientKeyNames = nameResolver.resolve(RequestLogNameKind.CLIENT_KEY, records.mapNotNull { it.clientKeyId }.toSet())
        val channelNames = nameResolver.resolve(RequestLogNameKind.CHANNEL, records.mapNotNull { it.channelId }.toSet())
        val channelKeyNames = nameResolver.resolve(RequestLogNameKind.CHANNEL_KEY, records.mapNotNull { it.channelKeyId }.toSet())
        records.map { record ->
            record.copy(
                clientKeyName = record.clientKeyId?.let { clientKeyNames[it] }?.takeIf { it.isNotBlank() }
                    ?: record.clientKeyName,
                channelName = record.channelId?.let { channelNames[it] }?.takeIf { it.isNotBlank() }
                    ?: record.channelName,
                channelKeyName = record.channelKeyId?.let { channelKeyNames[it] }?.takeIf { it.isNotBlank() }
                    ?: record.channelKeyName,
            )
        }
    }

    private fun logQuery(beforeId: Long?): Query {
        val query = RequestLogs.selectAll()
        return if (beforeId != null) query.where { RequestLogs.id less beforeId } else query
    }

    suspend fun filterOptions(filters: RequestLogQuery): RequestLogFilterOptions = suspendTransaction(database) {
        val where = listWhere(RequestLogQuery(from = filters.from, to = filters.to))
        val channelRows = RequestLogs.select(RequestLogs.channelId, RequestLogs.channelName).where { where }.withDistinct().toList()
        val names = nameResolver.resolve(RequestLogNameKind.CHANNEL, channelRows.mapNotNull { it[RequestLogs.channelId] }.toSet())
        val channels = channelRows.groupBy { it[RequestLogs.channelId] }.map { (id, rows) ->
            RequestLogFilterOption(id ?: UNASSIGNED_CHANNEL, id?.let { names[it] }
                ?: rows.firstNotNullOfOrNull { it[RequestLogs.channelName]?.takeIf(String::isNotBlank) }
                ?: id ?: "未路由到渠道")
        }
        val counts = channels.groupingBy { it.label }.eachCount()
        RequestLogFilterOptions(
            channels = channels.map { if ((counts[it.label] ?: 0) > 1) it.copy(label = "${it.label} · ${it.value}") else it }.sortedBy { it.label },
            models = RequestLogs.select(RequestLogs.alias).where { where }.withDistinct().map { it[RequestLogs.alias] }
                .distinct().sorted().map { RequestLogFilterOption(it, it) },
            statuses = RequestLogs.select(RequestLogs.statusCode).where { where }.withDistinct().map { it[RequestLogs.statusCode] }
                .sorted().map { RequestLogFilterOption(it.toString(), "HTTP $it") },
        )
    }

    private fun listWhere(filters: RequestLogQuery): Op<Boolean> {
        val conditions = mutableListOf<Op<Boolean>>()
        filters.from?.let { conditions += RequestLogs.createdAt greaterEq it }
        filters.to?.let { conditions += RequestLogs.createdAt less it }
        filters.logId?.let { conditions += RequestLogs.id eq it }
        filters.failedAttemptChannel?.let { channel ->
            // 以尝试为准，保留切换渠道后最终成功的请求，各维度必须命中同一次尝试。
            val predicates = mutableListOf("a.log_id = request_logs.id", "a.channel_id = ?", "a.outcome = 'FAILURE'")
            val values = mutableListOf(channel)
            filters.attemptModel?.let { predicates += "a.upstream_model = ?"; values += it }
            filters.attemptKeyId?.let { predicates += "a.channel_key_id = ?"; values += it }
            filters.attemptError?.let {
                predicates += "coalesce(a.error_code, 'HTTP ' || a.status_code::text, 'unknown') = ?"
                values += it
            }
            conditions += sqlCondition("exists (select 1 from request_attempts a where " + predicates.joinToString(" and ") + ")", values)
        }
        filters.requestId?.let { conditions += RequestLogs.requestId eq it }
        filters.traceId?.let { conditions += RequestLogs.traceId eq it }
        filters.channelId?.let { conditions += if (it == UNASSIGNED_CHANNEL) RequestLogs.channelId.isNull() else RequestLogs.channelId eq it }
        filters.model?.let { conditions += RequestLogs.alias eq it }
        filters.httpStatus?.let {
            conditions += when (it) {
                "2xx" -> (RequestLogs.statusCode greaterEq 200) and (RequestLogs.statusCode less 300)
                "4xx_5xx" -> (RequestLogs.statusCode greaterEq 400) and (RequestLogs.statusCode less 600)
                else -> RequestLogs.statusCode eq it.toInt()
            }
        }
        filters.outcome?.let {
            conditions += if (it == "abnormal") sqlCondition("($outcomeSql) in ('failed', 'cancelled')")
                else sqlCondition("($outcomeSql) = ?", listOf(it))
        }
        filters.keyword?.takeIf { it.isNotEmpty() }?.let { keyword ->
            val fields = "request_id, trace_id, alias, channel_id, channel_name, channel_key_name, upstream_model, protocol, upstream_protocol, status_code, error_code, error_message, failure_stage, upstream_error_code, reasoning_effort, reasoning_mode, client_key_name, client_ip, client_user_agent"
            var matches = sqlCondition("strpos(lower(concat_ws(' ', $fields)), ?) > 0", listOf(keyword.lowercase()))
            listOf(RequestLogNameKind.CHANNEL to RequestLogs.channelId, RequestLogNameKind.CLIENT_KEY to RequestLogs.clientKeyId,
                RequestLogNameKind.CHANNEL_KEY to RequestLogs.channelKeyId).forEach { (kind, column) ->
                val ids = nameResolver.matchingIds(kind, keyword)
                if (ids.isNotEmpty()) matches = matches or (column inList ids)
            }
            conditions += matches
        }
        return conditions.reduceOrNull { left, right -> left and right } ?: Op.TRUE
    }

    private fun sqlCondition(sql: String, arguments: List<String> = emptyList()): Op<Boolean> = object : Op<Boolean>() {
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            val parts = sql.split('?')
            parts.forEachIndexed { index, part ->
                queryBuilder.append(part)
                if (index < arguments.size) queryBuilder.registerArgument(TextColumnType(), arguments[index])
            }
        }
    }

    private val outcomeSql = """
        case
          when status_code = 499 or error_code in ('client_disconnect', 'client_cancelled') then 'cancelled'
          when status_code >= 400 or coalesce(error_code, '') <> '' or coalesce(upstream_error_code, '') <> '' then 'failed'
          when status_code not between 200 and 299 then 'other'
          when coalesce(upstream_attempts, 0) > 1 or exists (
            select 1 from jsonb_array_elements((case
              when attempts_json is json array and pg_input_is_valid(attempts_json, 'jsonb') then attempts_json
              else '[]'
            end)::jsonb) attempt
            where coalesce(attempt->>'skipped', 'false') <> 'true'
            having count(*) > 1 or coalesce(bool_or(
              coalesce(attempt->>'errorCode', '') <> ''
              or (jsonb_typeof(attempt->'statusCode') = 'number' and attempt->'statusCode' >= '400'::jsonb)
              or (jsonb_typeof(attempt->'upstreamErrorStatusCode') = 'number' and attempt->'upstreamErrorStatusCode' >= '400'::jsonb)
            ), false)
          ) then 'recovered'
          else 'success'
        end
    """.trimIndent()

    /** 环比只需总量，跳过百分位排序、时间序列、分组和名称解析。 */
    suspend fun report(query: UsageReportQuery, summaryOnly: Boolean = false): UsageReport = suspendTransaction(database) {
        val where = reportWhere(query)
        val totals = totalQuery(where).singleOrNull()?.toUsageTotal() ?: UsageTotal()
        if (summaryOnly) return@suspendTransaction UsageReport(
            from = query.from, to = query.to, granularity = reportGranularity(query.from, query.to), total = totals,
            trend = emptyList(), byClientKey = emptyList(), byChannel = emptyList(), byModel = emptyList(),
            byChannelKey = emptyList(), byProtocol = emptyList(), byErrorCode = emptyList(),
        )
        val latency = latencyQuery(this, query)
        UsageReport(
            from = query.from,
            to = query.to,
            granularity = reportGranularity(query.from, query.to),
            total = totals.copy(
                successfulLatencySamples = latency.samples,
                p50TotalMs = latency.p50,
                p90TotalMs = latency.p90,
                p99TotalMs = latency.p99,
            ),
            trend = trendQuery(this, query),
            byClientKey = groupedQuery(
                RequestLogs.clientKeyId,
                RequestLogs.clientKeyName,
                where,
                unassignedId = UNASSIGNED_CLIENT_KEY,
                resolveCurrentNames = { ids -> nameResolver.resolve(RequestLogNameKind.CLIENT_KEY, ids) },
            ),
            byChannel = groupedQuery(
                RequestLogs.channelId,
                RequestLogs.channelName,
                where,
                unassignedId = UNASSIGNED_CHANNEL,
                resolveCurrentNames = { ids -> nameResolver.resolve(RequestLogNameKind.CHANNEL, ids) },
            ),
            byModel = groupedQuery(RequestLogs.upstreamModel, RequestLogs.upstreamModel, where, unassignedId = UNASSIGNED_MODEL),
            byChannelKey = groupedQuery(
                RequestLogs.channelKeyId,
                RequestLogs.channelKeyName,
                where,
                unassignedId = UNASSIGNED_CHANNEL_KEY,
                resolveCurrentNames = { ids -> nameResolver.resolve(RequestLogNameKind.CHANNEL_KEY, ids) },
            ),
            byProtocol = groupedQuery(RequestLogs.protocol, RequestLogs.protocol, where, unassignedId = UNASSIGNED_PROTOCOL),
            byErrorCode = errorQuery(this, query),
        )
    }

    private fun reportWhere(query: UsageReportQuery): Op<Boolean> {
        val conditions = buildList {
            add((RequestLogs.createdAt greaterEq query.from) and (RequestLogs.createdAt lessEq query.to))
            query.clientKeyId?.let { add(RequestLogs.clientKeyId eq it) }
            query.channelId?.let { add(RequestLogs.channelId eq it) }
            query.model?.let { add(RequestLogs.upstreamModel eq it) }
            query.protocol?.let { add(RequestLogs.protocol eq it) }
        }
        return conditions.reduce { left, right -> left and right }
    }

    private data class LatencyPercentiles(
        val samples: Long = 0,
        val p50: Double? = null,
        val p90: Double? = null,
        val p99: Double? = null,
    )

    private fun latencyQuery(transaction: JdbcTransaction, query: UsageReportQuery): LatencyPercentiles {
        val filter = rawFilter(query)
        val sql = """
            select count(*) as samples,
              percentile_cont(0.5) within group(order by total_ms) as p50,
              percentile_cont(0.9) within group(order by total_ms) as p90,
              percentile_cont(0.99) within group(order by total_ms) as p99
            from request_logs
            where ${filter.sql} and status_code between 200 and 299
              and coalesce(error_code, '') = '' and coalesce(upstream_error_code, '') = ''
              and total_ms >= 0
        """.trimIndent()
        return transaction.exec(sql, filter.args) { result ->
            if (!result.next()) LatencyPercentiles() else LatencyPercentiles(
                samples = result.getLong("samples"),
                p50 = result.getDouble("p50").takeUnless { result.wasNull() },
                p90 = result.getDouble("p90").takeUnless { result.wasNull() },
                p99 = result.getDouble("p99").takeUnless { result.wasNull() },
            )
        } ?: LatencyPercentiles()
    }

    private fun reportGranularity(from: Long, to: Long): String {
        val range = (to - from).coerceAtLeast(0)
        return when {
            range <= 2 * 86_400_000L -> "hour"
            range <= 62 * 86_400_000L -> "day"
            else -> "week"
        }
    }

    // 从未发往上游的拒绝请求不算漏计费。按次计费的零金额仍是已知费用。
    // V16 之前没有尝试次数，V39 才有尝试明细。旧记录只采信用量或上游错误作为转发证据。
    private val forwarded = (RequestLogs.upstreamAttempts greater 0) or
        (RequestLogs.upstreamAttempts.isNull() and ((RequestLogs.usageKnown eq true) or RequestLogs.upstreamErrorCode.isNotNull()))
    private fun missingCost(known: Boolean) = Case()
        .When(forwarded and (RequestLogs.costAmount.isNull() or (RequestLogs.partialCost eq true)) and
            (RequestLogs.usageKnown eq known), org.jetbrains.exposed.v1.core.longLiteral(1L))
        .Else(org.jetbrains.exposed.v1.core.longLiteral(0L)).sum()
    private val completePrices = Case()
        .When(RequestLogs.costAmount.isNotNull() and (RequestLogs.partialCost eq false), org.jetbrains.exposed.v1.core.longLiteral(1L))
        .Else(org.jetbrains.exposed.v1.core.longLiteral(0L)).sum()
    private val unpricedCount = missingCost(true)
    private val unknownUsageCount = missingCost(false)

    private fun totalQuery(where: Op<Boolean>): Query {
        val failure = (RequestLogs.statusCode greaterEq 400) or (RequestLogs.errorCode.isNotNull())
        val errorCount = Case()
            .When(failure, org.jetbrains.exposed.v1.core.longLiteral(1L))
            .Else(org.jetbrains.exposed.v1.core.longLiteral(0L))
            .sum()
        val failovers = failoverAggregate
        return RequestLogs.select(
            RequestLogs.id.count(),
            errorCount,
            RequestLogs.inputTokens.sum(),
            RequestLogs.outputTokens.sum(),
            RequestLogs.cachedTokens.sum(),
            RequestLogs.cachedWriteTokens.sum(),
            RequestLogs.reasoningTokens.sum(),
            RequestLogs.totalTokens.sum(),
            RequestLogs.costAmount.sum(),
            completePrices, unpricedCount, unknownUsageCount,
            RequestLogs.clientKeyId.countDistinct(),
            failovers,
            RequestLogs.firstTokenMs.avg(),
            RequestLogs.totalMs.avg(),
        ).where { where }
    }

    private fun ResultRow.toUsageTotal(): UsageTotal {
        val failure = (RequestLogs.statusCode greaterEq 400) or (RequestLogs.errorCode.isNotNull())
        val errorCount = Case()
            .When(failure, org.jetbrains.exposed.v1.core.longLiteral(1L))
            .Else(org.jetbrains.exposed.v1.core.longLiteral(0L))
            .sum()
        return UsageTotal(
            requests = this[RequestLogs.id.count()],
            errors = this[errorCount] ?: 0L,
            inputTokens = this[RequestLogs.inputTokens.sum()] ?: 0L,
            outputTokens = this[RequestLogs.outputTokens.sum()] ?: 0L,
            cachedTokens = this[RequestLogs.cachedTokens.sum()] ?: 0L,
            cachedWriteTokens = this[RequestLogs.cachedWriteTokens.sum()] ?: 0L,
            reasoningTokens = this[RequestLogs.reasoningTokens.sum()] ?: 0L,
            totalTokens = this[RequestLogs.totalTokens.sum()] ?: 0L,
            activeClientKeys = this[RequestLogs.clientKeyId.countDistinct()],
            failovers = (this[failoverAggregate]?.toLong() ?: 0L).coerceAtLeast(0L),
            avgFirstTokenMs = this[RequestLogs.firstTokenMs.avg()]?.toLong(),
            avgTotalMs = this[RequestLogs.totalMs.avg()]?.toLong(),
            costUsd = this[RequestLogs.costAmount.sum()],
            pricedRequests = this[completePrices] ?: 0L,
            unpricedRequests = this[unpricedCount] ?: 0L,
            unknownUsageRequests = this[unknownUsageCount] ?: 0L,
        )
    }

    private fun <T : String?> groupedQuery(
        idColumn: Column<T>,
        nameColumn: Column<T>,
        where: Op<Boolean>,
        unassignedId: String = UNASSIGNED_CLIENT_KEY,
        resolveCurrentNames: (Set<String>) -> Map<String, String> = { emptyMap() },
    ): List<UsageGroup> {
        val count = RequestLogs.id.count()
        val failure = (RequestLogs.statusCode greaterEq 400) or (RequestLogs.errorCode.isNotNull())
        val errors = Case()
            .When(failure, org.jetbrains.exposed.v1.core.longLiteral(1L))
            .Else(org.jetbrains.exposed.v1.core.longLiteral(0L))
            .sum()
        val input = RequestLogs.inputTokens.sum()
        val output = RequestLogs.outputTokens.sum()
        val cached = RequestLogs.cachedTokens.sum()
        val cachedWrite = RequestLogs.cachedWriteTokens.sum()
        val reasoning = RequestLogs.reasoningTokens.sum()
        val tokens = RequestLogs.totalTokens.sum()
        val failovers = failoverAggregate
        val firstTokenSum = RequestLogs.firstTokenMs.sum()
        val firstTokenCount = RequestLogs.firstTokenMs.count()
        val totalSum = RequestLogs.totalMs.sum()
        val totalCount = RequestLogs.totalMs.count()
        val cost = RequestLogs.costAmount.sum()
        val priced = completePrices
        val measured = RequestLogs.totalTokens.count()
        val rows = RequestLogs.select(
            idColumn,
            nameColumn,
            count,
            errors,
            input,
            output,
            cached,
            cachedWrite,
            reasoning,
            tokens,
            failovers,
            firstTokenSum,
            firstTokenCount,
            totalSum,
            totalCount,
            cost,
            priced,
            measured,
        )
            .where { where }
            .groupBy(idColumn, nameColumn)
            .toList()
        val groups = rows.groupBy { row ->
            row[idColumn]?.takeIf { it.isNotBlank() } ?: unassignedId
        }
        // 只查询当前分组实际出现的实体，避免每次报表读取整张配置表。
        val currentNames = resolveCurrentNames(groups.keys - unassignedId)
        return groups.map { (id, grouped) ->
            val groupRequests = grouped.sumOf { it[count] }
            UsageGroup(
                id = id,
                name = currentNames[id]?.takeIf { it.isNotBlank() }
                    ?: grouped.firstNotNullOfOrNull { it[nameColumn]?.takeIf { value -> value.isNotBlank() } },
                requests = groupRequests,
                errors = grouped.sumOf { it[errors] ?: 0L },
                inputTokens = grouped.sumOf { it[input] ?: 0L },
                outputTokens = grouped.sumOf { it[output] ?: 0L },
                cachedTokens = grouped.sumOf { it[cached] ?: 0L },
                cachedWriteTokens = grouped.sumOf { it[cachedWrite] ?: 0L },
                reasoningTokens = grouped.sumOf { it[reasoning] ?: 0L },
                totalTokens = grouped.sumOf { it[tokens] ?: 0L },
                failovers = grouped.sumOf { it[failovers]?.toLong() ?: 0L }.coerceAtLeast(0L),
                avgFirstTokenMs = grouped.sumOf { it[firstTokenCount] }.takeIf { it > 0 }
                    ?.let { count -> grouped.sumOf { row -> row[firstTokenSum] ?: 0L } / count },
                avgTotalMs = grouped.sumOf { it[totalCount] }.takeIf { it > 0 }
                    ?.let { count -> grouped.sumOf { row -> row[totalSum] ?: 0L } / count },
                // 同一 ID 可能有多个历史名称。合并金额时区分没有计价和实际零费用。
                costUsd = grouped.mapNotNull { it[cost] }.reduceOrNull(BigDecimal::add),
                costCoverageComplete = grouped.all { it[priced] == it[count] && it[measured] == it[count] },
            )
        }.sortedByDescending { it.totalTokens }
    }

    private fun trendQuery(transaction: JdbcTransaction, query: UsageReportQuery): List<UsageTrendPoint> {
        val granularity = reportGranularity(query.from, query.to)
        val width = when (granularity) {
            "hour" -> 3_600_000L
            "week" -> 7 * 86_400_000L
            else -> 86_400_000L
        }
        val offset = query.timezoneOffsetMinutes * 60_000L
        val firstBucket = Math.floorDiv(query.from + offset, width)
        val filter = rawFilter(query)
        val sql = """
            select ((created_at + ?) / ? - ?) as bucket,
                   count(*) as requests,
                   sum(case when status_code >= 400 or error_code is not null then 1 else 0 end) as errors,
                   coalesce(sum(input_tokens), 0) as input_tokens,
                   coalesce(sum(output_tokens), 0) as output_tokens,
                   coalesce(sum(cached_tokens), 0) as cached_tokens,
                   coalesce(sum(cached_write_tokens), 0) as cached_write_tokens,
                   coalesce(sum(reasoning_tokens), 0) as reasoning_tokens,
                   coalesce(sum(total_tokens), 0) as total_tokens,
                   count(*) filter (where (cost_amount is null or partial_cost) and (upstream_attempts > 0 or
                       (upstream_attempts is null and (usage_known or upstream_error_code is not null)))) as missing_costs,
                   sum(cost_amount) as cost_amount
            from request_logs
            where ${filter.sql}
            group by bucket
            order by bucket
        """.trimIndent()
        val args = listOf(
            LongColumnType() to offset,
            LongColumnType() to width,
            LongColumnType() to firstBucket,
        ) + filter.args
        val rows = transaction.exec(sql, args) { result ->
            buildList {
                while (result.next()) {
                    add(
                        TrendRow(
                            bucket = result.getLong("bucket"),
                            requests = result.getLong("requests"),
                            errors = result.getLong("errors"),
                            inputTokens = result.getLong("input_tokens"),
                            outputTokens = result.getLong("output_tokens"),
                            cachedTokens = result.getLong("cached_tokens"),
                            cachedWriteTokens = result.getLong("cached_write_tokens"),
                            reasoningTokens = result.getLong("reasoning_tokens"),
                            totalTokens = result.getLong("total_tokens"),
                            cost = result.getBigDecimal("cost_amount"),
                            missingCosts = result.getLong("missing_costs"),
                        ),
                    )
                }
            }
        }.orEmpty()
        return rows.map { row ->
            UsageTrendPoint(
                bucketStart = (firstBucket + row.bucket) * width - offset,
                requests = row.requests,
                errors = row.errors,
                inputTokens = row.inputTokens,
                outputTokens = row.outputTokens,
                cachedTokens = row.cachedTokens,
                cachedWriteTokens = row.cachedWriteTokens,
                reasoningTokens = row.reasoningTokens,
                totalTokens = row.totalTokens,
                costUsd = row.cost,
                missingCosts = row.missingCosts,
            )
        }.sortedBy { it.bucketStart }
    }

    private fun errorQuery(transaction: JdbcTransaction, query: UsageReportQuery): List<UsageGroup> {
        val filter = rawFilter(query)
        val sql = """
            select coalesce(error_code, status_code::text) as code, count(*) as requests
            from request_logs
            where ${filter.sql} and (status_code >= 400 or error_code is not null)
            group by code
            order by requests desc
        """.trimIndent()
        val rows = transaction.exec(sql, filter.args) { result ->
            buildList {
                while (result.next()) {
                    add(result.getString("code") to result.getLong("requests"))
                }
            }
        }.orEmpty()
        return rows.map { (code, requests) ->
            val label = code?.takeIf { it.isNotBlank() } ?: "unknown_error"
            UsageGroup(
                id = label,
                name = label,
                requests = requests,
                errors = requests,
                inputTokens = 0,
                outputTokens = 0,
                totalTokens = 0,
                costUsd = null,
            )
        }
    }

    private fun rawFilter(query: UsageReportQuery): RawFilter {
        val conditions = mutableListOf("created_at >= ?", "created_at <= ?")
        val args = mutableListOf<Pair<org.jetbrains.exposed.v1.core.IColumnType<*>, Any?>>(
            LongColumnType() to query.from,
            LongColumnType() to query.to,
        )
        query.clientKeyId?.let {
            conditions += "client_key_id = ?"
            args += TextColumnType() to it
        }
        query.channelId?.let {
            conditions += "channel_id = ?"
            args += TextColumnType() to it
        }
        query.model?.let {
            conditions += "upstream_model = ?"
            args += TextColumnType() to it
        }
        query.protocol?.let {
            conditions += "protocol = ?"
            args += TextColumnType() to it
        }
        return RawFilter(conditions.joinToString(" and "), args)
    }

    private data class RawFilter(
        val sql: String,
        val args: List<Pair<org.jetbrains.exposed.v1.core.IColumnType<*>, Any?>>,
    )

    private data class TrendRow(
        val bucket: Long,
        val requests: Long,
        val errors: Long,
        val inputTokens: Long,
        val outputTokens: Long,
        val cachedTokens: Long,
        val cachedWriteTokens: Long,
        val reasoningTokens: Long,
        val totalTokens: Long,
        val cost: BigDecimal?,
        val missingCosts: Long,
    )

    suspend fun deleteOlderThan(cutoff: Long, batchSize: Int): CleanupResult = suspendTransaction(database) {
        val ids = RequestLogs.select(RequestLogs.id)
            .where { RequestLogs.createdAt less cutoff }
            .orderBy(RequestLogs.id)
            .limit(batchSize.coerceIn(100, 100_000))
            .map { it[RequestLogs.id] }
        if (ids.isEmpty()) return@suspendTransaction CleanupResult(0, cutoff)
        val deleted = ids.chunked(10_000).sumOf { chunk ->
            RequestLogs.deleteWhere { RequestLogs.id inList chunk }
        }
        CleanupResult(deleted.toLong(), cutoff)
    }

    private fun toRecord(row: ResultRow) = RequestLogRecord(
        requestId = row[RequestLogs.requestId],
        traceId = row[RequestLogs.traceId],
        clientKeyId = row[RequestLogs.clientKeyId],
        clientKeyName = row[RequestLogs.clientKeyName],
        clientIp = row[RequestLogs.clientIp],
        clientUserAgent = row[RequestLogs.clientUserAgent],
        alias = row[RequestLogs.alias],
        channelId = row[RequestLogs.channelId],
        channelName = row[RequestLogs.channelName],
        channelKeyId = row[RequestLogs.channelKeyId],
        channelKeyName = row[RequestLogs.channelKeyName],
        upstreamModel = row[RequestLogs.upstreamModel],
        protocol = GatewayProtocol.fromValue(row[RequestLogs.protocol]) ?: GatewayProtocol.CHAT_COMPLETIONS,
        upstreamProtocol = row[RequestLogs.upstreamProtocol]?.let(GatewayProtocol::fromValue),
        stream = row[RequestLogs.stream],
        statusCode = row[RequestLogs.statusCode],
        firstTokenMs = row[RequestLogs.firstTokenMs],
        totalMs = row[RequestLogs.totalMs],
        inputTokens = row[RequestLogs.inputTokens],
        outputTokens = row[RequestLogs.outputTokens],
        cachedTokens = row[RequestLogs.cachedTokens],
        cachedWriteTokens = row[RequestLogs.cachedWriteTokens],
        reasoningTokens = row[RequestLogs.reasoningTokens],
        reasoningEffort = row[RequestLogs.reasoningEffort],
        reasoningMode = row[RequestLogs.reasoningMode],
        totalTokens = row[RequestLogs.totalTokens],
        usageKnown = row[RequestLogs.usageKnown],
        costAmount = row[RequestLogs.costAmount],
        costCurrency = row[RequestLogs.costCurrency],
        inputPricePerMillion = row[RequestLogs.inputPricePerMillion],
        outputPricePerMillion = row[RequestLogs.outputPricePerMillion],
        cachedInputPricePerMillion = row[RequestLogs.cachedInputPricePerMillion],
        cachedInputWritePricePerMillion = row[RequestLogs.cachedInputWritePricePerMillion],
        pricingMode = PricingMode.fromValue(row[RequestLogs.pricingMode]),
        perRequestPrice = row[RequestLogs.perRequestPrice],
        priceTiers = PricingTierCodec.decode(row[RequestLogs.priceTiersJson]),
        errorCode = row[RequestLogs.errorCode],
        failureStage = FailureStage.fromValue(row[RequestLogs.failureStage]),
        errorMessage = row[RequestLogs.errorMessage],
        upstreamErrorCode = row[RequestLogs.upstreamErrorCode],
        upstreamErrorBody = row[RequestLogs.upstreamErrorBody],
        createdAt = row[RequestLogs.createdAt],
        upstreamAttempts = row[RequestLogs.upstreamAttempts],
        attempts = UpstreamAttemptCodec.decode(row[RequestLogs.attemptsJson]),
        id = row[RequestLogs.id],
        requestBodySizeBytes = row[RequestLogs.requestBodySizeBytes],
        requestBodySizeExact = row[RequestLogs.requestBodySizeExact],
        requestBodyCaptured = row[RequestLogs.requestBodyCaptured],
        requestBodyTruncated = row[RequestLogs.requestBodyTruncated],
    )

}

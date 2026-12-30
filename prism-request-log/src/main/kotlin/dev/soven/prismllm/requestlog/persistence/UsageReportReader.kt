package dev.soven.prismllm.requestlog.persistence

import dev.soven.prismllm.requestlog.domain.UsageGroup
import dev.soven.prismllm.requestlog.domain.UsageReport
import dev.soven.prismllm.requestlog.domain.UsageReportQuery
import dev.soven.prismllm.requestlog.domain.UsageTotal
import dev.soven.prismllm.requestlog.domain.UsageTrendPoint
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.ResultSet

internal const val UNASSIGNED_CHANNEL = "__unrouted__"
// 与 requestOutcome 的 isNullOrEmpty 对齐。日志单列取消，报表将其计入错误总数。
internal const val REPORT_FAILED_SQL =
    "status_code >= 400 or coalesce(error_code, '') <> '' or coalesce(upstream_error_code, '') <> ''"
internal const val REPORT_ERROR_CODE_SQL =
    "case when status_code >= 400 and coalesce(error_code, '') = '' then status_code::text " +
        "else coalesce(nullif(btrim(error_code, E' \\t\\n\\r\\f\\013'), ''), 'unknown_error') end"

/** 报表只读取当前事务的快照。所有统计共享时间闭区间及维度筛选。 */
internal class UsageReportReader(
    private val transaction: JdbcTransaction,
    private val nameResolver: RequestLogNameResolver,
    private val query: UsageReportQuery,
) {
    private val filter = rawFilter(query)
    private val granularity = reportGranularity(query.from, query.to)

    fun read(summaryOnly: Boolean): UsageReport {
        if (summaryOnly) return UsageReport(
            from = query.from, to = query.to, granularity = granularity, total = totals(summaryOnly = true),
            trend = emptyList(), byClientKey = emptyList(), byChannel = emptyList(), byModel = emptyList(),
            byChannelKey = emptyList(), byProtocol = emptyList(), byErrorCode = emptyList(),
        )
        val rows = dimensions()
        // 完整报告已有按原始 client_key_id 去重的行，空串参与计数，NULL 不参与。
        val activeClientKeys = rows[Dimension.CLIENT_KEY].orEmpty().count { it.id != null }.toLong()
        val total = totals(summaryOnly = false).copy(activeClientKeys = activeClientKeys)
        return UsageReport(
            from = query.from, to = query.to, granularity = granularity, total = total,
            trend = trend(),
            byClientKey = groups(rows, Dimension.CLIENT_KEY),
            byChannel = groups(rows, Dimension.CHANNEL),
            byModel = groups(rows, Dimension.MODEL),
            byChannelKey = groups(rows, Dimension.CHANNEL_KEY),
            byProtocol = groups(rows, Dimension.PROTOCOL),
            byErrorCode = groups(rows, Dimension.ERROR),
        )
    }

    private val completePrice = "cost_amount is not null and not partial_cost"
    // 历史日志可能没有 total。显式 0 仍是已上报值，三者皆空才表示未知。
    private val tokenTotal = "coalesce(total_tokens, input_tokens + output_tokens, input_tokens, output_tokens)"
    private val commonMetrics = """
        count(*) as requests,
        count(*) filter (where $REPORT_FAILED_SQL) as errors,
        sum(input_tokens) as input_tokens,
        sum(output_tokens) as output_tokens,
        sum(cached_tokens) as cached_tokens,
        sum(cached_write_tokens) as cached_write_tokens,
        sum(reasoning_tokens) as reasoning_tokens,
        sum($tokenTotal) as total_tokens,
        sum(cost_amount) as cost_amount
    """.trimIndent()
    // PG 的 greatest 忽略 NULL。无尝试或没有尝试次数字段时均无故障切换。
    private val failovers = "sum(greatest(upstream_attempts, 1) - 1) as failovers"
    // 没有发往上游的本地拒绝不算漏计费。V16 前的日志仅采信用量或上游错误作为转发证据。
    private val missingCost = """
        (cost_amount is null or partial_cost) and (upstream_attempts > 0 or
            (upstream_attempts is null and (usage_known or upstream_error_code is not null)))
    """.trimIndent()
    private val latencySample = "status_code between 200 and 299 and not ($REPORT_FAILED_SQL) and total_ms >= 0"

    private fun totals(summaryOnly: Boolean): UsageTotal {
        // 分位数与去重需要排序，只在各自的查询中执行，避免为每个维度重复排序。
        val extra = if (summaryOnly) "count(distinct client_key_id) as active_client_keys" else """
            count(*) filter (where $latencySample) as samples,
            percentile_cont(array[0.5, 0.9, 0.99]) within group (order by total_ms)
                filter (where $latencySample) as percentiles
        """.trimIndent()
        val sql = """
            select $commonMetrics, $failovers,
                avg(first_token_ms) as first_token_ms, avg(total_ms) as total_ms,
                count(*) filter (where $completePrice) as priced,
                count(*) filter (where $missingCost and usage_known) as unpriced,
                count(*) filter (where $missingCost and not usage_known) as unknown_usage,
                $extra
            from request_logs where ${filter.sql}
        """.trimIndent()
        return transaction.exec(sql, filter.args) { result ->
            check(result.next())
            val percentiles = if (summaryOnly) null else result.getArray("percentiles")?.array as? Array<*>
            UsageTotal(
                requests = result.getLong("requests"),
                errors = result.getLong("errors"),
                inputTokens = result.getLong("input_tokens"),
                outputTokens = result.getLong("output_tokens"),
                cachedTokens = result.getLong("cached_tokens"),
                cachedWriteTokens = result.getLong("cached_write_tokens"),
                reasoningTokens = result.getLong("reasoning_tokens"),
                totalTokens = result.getLong("total_tokens"),
                activeClientKeys = if (summaryOnly) result.getLong("active_client_keys") else 0,
                failovers = result.getLong("failovers"),
                avgFirstTokenMs = result.getBigDecimal("first_token_ms")?.setScale(2, RoundingMode.HALF_EVEN)?.toLong(),
                avgTotalMs = result.getBigDecimal("total_ms")?.setScale(2, RoundingMode.HALF_EVEN)?.toLong(),
                costUsd = result.getBigDecimal("cost_amount"),
                pricedRequests = result.getLong("priced"),
                unpricedRequests = result.getLong("unpriced"),
                unknownUsageRequests = result.getLong("unknown_usage"),
                successfulLatencySamples = if (summaryOnly) 0 else result.getLong("samples"),
                p50TotalMs = percentiles?.get(0) as Double?,
                p90TotalMs = percentiles?.get(1) as Double?,
                p99TotalMs = percentiles?.get(2) as Double?,
            )
        } ?: UsageTotal()
    }

    private enum class Dimension(val unassignedId: String, val kind: RequestLogNameKind? = null) {
        CLIENT_KEY("__unassigned_key__", RequestLogNameKind.CLIENT_KEY),
        CHANNEL(UNASSIGNED_CHANNEL, RequestLogNameKind.CHANNEL),
        MODEL("__unresolved_model__"),
        CHANNEL_KEY("__unassigned_channel_key__", RequestLogNameKind.CHANNEL_KEY),
        PROTOCOL("__unknown_protocol__"),
        ERROR("unknown_error"),
    }

    private class DimensionRow(result: ResultSet) {
        val id: String? = result.getString("group_id")
        val name: String? = result.getString("group_name")
        val requests = result.getLong("requests")
        val errors = result.getLong("errors")
        val input = result.getLong("input_tokens")
        val output = result.getLong("output_tokens")
        val cached = result.getLong("cached_tokens")
        val cachedWrite = result.getLong("cached_write_tokens")
        val reasoning = result.getLong("reasoning_tokens")
        val tokens = result.getLong("total_tokens")
        val failovers = result.getLong("failovers")
        val firstTokenSum = result.getLong("first_token_sum")
        val firstTokenCount = result.getLong("first_token_count")
        val totalMsSum = result.getLong("total_ms_sum")
        val totalMsCount = result.getLong("total_ms_count")
        val cost: BigDecimal? = result.getBigDecimal("cost_amount")
        val covered = result.getBoolean("covered")
    }

    /** 错误码与其他维度共享聚合口径，成功请求不进入错误分组。 */
    private fun dimensions(): Map<Dimension, List<DimensionRow>> {
        val sql = """
            select case
                when grouping(client_key_id) = 0 then 'CLIENT_KEY'
                when grouping(channel_id) = 0 then 'CHANNEL'
                when grouping(upstream_model) = 0 then 'MODEL'
                when grouping(channel_key_id) = 0 then 'CHANNEL_KEY'
                when grouping(protocol) = 0 then 'PROTOCOL'
                when grouping(report_error) = 0 then 'ERROR'
            end as dimension,
                coalesce(client_key_id, channel_id, upstream_model, channel_key_id, protocol, report_error) as group_id,
                case
                    when grouping(client_key_id) = 0 then any_value(nullif(client_key_name, ''))
                    when grouping(channel_id) = 0 then any_value(nullif(channel_name, ''))
                    when grouping(channel_key_id) = 0 then any_value(nullif(channel_key_name, ''))
                    else coalesce(upstream_model, protocol, report_error) end as group_name,
                $commonMetrics, $failovers,
                sum(first_token_ms) as first_token_sum,
                count(first_token_ms) as first_token_count,
                sum(total_ms) as total_ms_sum,
                count(total_ms) as total_ms_count,
                bool_and($completePrice and $tokenTotal is not null) as covered
            from (
                select *, case when $REPORT_FAILED_SQL then $REPORT_ERROR_CODE_SQL end as report_error
                from request_logs where ${filter.sql}
            ) as filtered
            group by grouping sets ((client_key_id), (channel_id), (upstream_model), (channel_key_id), (protocol), (report_error))
            having not (grouping(report_error) = 0 and report_error is null)
        """.trimIndent()
        val rows = mutableMapOf<Dimension, MutableList<DimensionRow>>()
        transaction.exec(sql, filter.args) { result ->
            while (result.next()) {
                val dimension = Dimension.valueOf(result.getString("dimension"))
                rows.getOrPut(dimension) { mutableListOf() }.add(DimensionRow(result))
            }
        }
        return rows
    }

    private fun groups(rows: Map<Dimension, List<DimensionRow>>, dimension: Dimension): List<UsageGroup> {
        // NULL 与空白 ID 需要归到同一个未分配组，合并时使用样本数加权。
        val groups = rows[dimension].orEmpty().groupBy { it.id?.takeIf(String::isNotBlank) ?: dimension.unassignedId }
        val currentNames = dimension.kind?.let { nameResolver.resolve(it, groups.keys - dimension.unassignedId) }.orEmpty()
        return groups.map { (id, grouped) ->
            val requests = grouped.sumOf { it.requests }
            val firstCount = grouped.sumOf { it.firstTokenCount }
            val totalCount = grouped.sumOf { it.totalMsCount }
            UsageGroup(
                id = id,
                name = currentNames[id]?.takeIf(String::isNotBlank)
                    ?: grouped.firstNotNullOfOrNull { it.name?.takeIf(String::isNotBlank) },
                requests = requests,
                errors = grouped.sumOf { it.errors },
                inputTokens = grouped.sumOf { it.input },
                outputTokens = grouped.sumOf { it.output },
                cachedTokens = grouped.sumOf { it.cached },
                cachedWriteTokens = grouped.sumOf { it.cachedWrite },
                reasoningTokens = grouped.sumOf { it.reasoning },
                totalTokens = grouped.sumOf { it.tokens },
                failovers = grouped.sumOf { it.failovers },
                avgFirstTokenMs = if (firstCount > 0) grouped.sumOf { it.firstTokenSum } / firstCount else null,
                avgTotalMs = if (totalCount > 0) grouped.sumOf { it.totalMsSum } / totalCount else null,
                costUsd = grouped.mapNotNull { it.cost }.reduceOrNull(BigDecimal::add),
                costCoverageComplete = grouped.all { it.covered },
            )
        }.sortedByDescending { if (dimension == Dimension.ERROR) it.requests else it.totalTokens }
    }

    private fun trend(): List<UsageTrendPoint> {
        val width = when (granularity) {
            "hour" -> 3_600_000L
            "week" -> 7 * 86_400_000L
            else -> 86_400_000L
        }
        val offset = query.timezoneOffsetMinutes * 60_000L
        val sql = """
            select (created_at + ?) / ? as bucket,
                $commonMetrics,
                count(*) filter (where $missingCost) as missing_costs,
                bool_and($completePrice and $tokenTotal is not null) as covered
            from request_logs where ${filter.sql}
            group by bucket order by bucket
        """.trimIndent()
        val args = listOf(LongColumnType() to offset, LongColumnType() to width) + filter.args
        return transaction.exec(sql, args) { result ->
            buildList {
                while (result.next()) {
                    add(UsageTrendPoint(
                        bucketStart = result.getLong("bucket") * width - offset,
                        requests = result.getLong("requests"),
                        errors = result.getLong("errors"),
                        inputTokens = result.getLong("input_tokens"),
                        outputTokens = result.getLong("output_tokens"),
                        cachedTokens = result.getLong("cached_tokens"),
                        cachedWriteTokens = result.getLong("cached_write_tokens"),
                        reasoningTokens = result.getLong("reasoning_tokens"),
                        totalTokens = result.getLong("total_tokens"),
                        costUsd = result.getBigDecimal("cost_amount"),
                        missingCosts = result.getLong("missing_costs"),
                        costCoverageComplete = result.getBoolean("covered"),
                    ))
                }
            }
        }.orEmpty()
    }

    private fun rawFilter(query: UsageReportQuery): RawFilter {
        val conditions = mutableListOf("created_at >= ?", "created_at <= ?")
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>(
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
        val args: List<Pair<IColumnType<*>, Any?>>,
    )

    private fun reportGranularity(from: Long, to: Long): String {
        val range = (to - from).coerceAtLeast(0)
        return when {
            range <= 2 * 86_400_000L -> "hour"
            range <= 62 * 86_400_000L -> "day"
            else -> "week"
        }
    }
}

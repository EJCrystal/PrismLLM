package dev.soven.prismllm.repo

import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingPolicy
import dev.soven.prismllm.routing.domain.scheduling.RoutingPriorityMode
import dev.soven.prismllm.routing.domain.scheduling.RoutingStrategy
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update

object ModelRoutingPolicies : Table("model_routing_policies") {
    val modelId = varchar("model_id", 200)
    val strategy = varchar("strategy", 16)
    val priorityMode = varchar("priority_mode", 16)
    val topK = integer("top_k")
    val revision = long("revision")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(modelId)
}

class ModelRoutingPolicyRevisionChangedException : RuntimeException("模型调度策略已变化，请刷新后重试")

class ModelRoutingPolicyRepository(
    private val database: Database,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun find(modelId: String): ModelRoutingPolicy? = suspendTransaction(database) { findInTransaction(modelId) }

    fun findInTransaction(modelId: String): ModelRoutingPolicy? {
        requireTransaction()
        return ModelRoutingPolicies.selectAll().where { ModelRoutingPolicies.modelId eq modelId }.singleOrNull()?.let(::toPolicy)
    }

    suspend fun list(): List<ModelRoutingPolicy> = suspendTransaction(database) { listInTransaction() }

    fun listInTransaction(): List<ModelRoutingPolicy> {
        requireTransaction()
        return ModelRoutingPolicies.selectAll().map(::toPolicy)
    }

    suspend fun save(
        modelId: String,
        strategy: RoutingStrategy,
        priorityMode: RoutingPriorityMode,
        topK: Int,
        expectedRevision: Long,
    ): ModelRoutingPolicy = suspendTransaction(database) {
        val now = nowMs()
        ModelRoutingPolicies.insertIgnore {
            it[ModelRoutingPolicies.modelId] = modelId
            it[ModelRoutingPolicies.strategy] = strategy.value
            it[ModelRoutingPolicies.priorityMode] = priorityMode.value
            it[ModelRoutingPolicies.topK] = topK
            it[revision] = 0
            it[updatedAt] = now
        }
        val existing = ModelRoutingPolicies.selectAll()
            .where { ModelRoutingPolicies.modelId eq modelId }
            .forUpdate()
            .single()
        if (existing[ModelRoutingPolicies.revision] != expectedRevision) {
            throw ModelRoutingPolicyRevisionChangedException()
        }
        ModelRoutingPolicies.update({ ModelRoutingPolicies.modelId eq modelId }) {
            it[ModelRoutingPolicies.strategy] = strategy.value
            it[ModelRoutingPolicies.priorityMode] = priorityMode.value
            it[ModelRoutingPolicies.topK] = topK
            it[revision] = expectedRevision + 1
            it[updatedAt] = now
        }
        ModelRoutingPolicy(modelId, strategy, priorityMode, topK, expectedRevision + 1)
    }

    private fun toPolicy(row: org.jetbrains.exposed.v1.core.ResultRow) = ModelRoutingPolicy(
        modelId = row[ModelRoutingPolicies.modelId],
        strategy = RoutingStrategy.fromValue(row[ModelRoutingPolicies.strategy]) ?: RoutingStrategy.ORDERED,
        priorityMode = RoutingPriorityMode.fromValue(row[ModelRoutingPolicies.priorityMode]) ?: RoutingPriorityMode.HARD,
        topK = row[ModelRoutingPolicies.topK],
        revision = row[ModelRoutingPolicies.revision],
    )

    private fun requireTransaction() {
        check(TransactionManager.current().db === database) { "model routing policy transaction database mismatch" }
    }
}

package dev.soven.prismllm.routing.domain.scheduling

/** Candidate ordering strategy for a model route. */
enum class RoutingStrategy(val value: String) {
    ORDERED("ordered"),
    WEIGHTED("weighted"),
    ADAPTIVE("adaptive"),
    ROUND_ROBIN("round_robin"),
    LEAST_BUSY("least_busy"),
    ;

    companion object {
        fun fromValue(value: String): RoutingStrategy? = entries.firstOrNull { it.value == value }
    }
}

/** Whether priority is a hard bucket boundary or a soft score input. */
enum class RoutingPriorityMode(val value: String) {
    HARD("hard"),
    SOFT("soft"),
    ;

    companion object {
        fun fromValue(value: String): RoutingPriorityMode? = entries.firstOrNull { it.value == value }
    }
}

/** Global defaults and switches shared by every public model. */
data class ModelRoutingSettings(
    val autoRouteEnabled: Boolean = false,
    val schedulerEnabled: Boolean = true,
    val defaultStrategy: RoutingStrategy = RoutingStrategy.ADAPTIVE,
    val defaultPriorityMode: RoutingPriorityMode = RoutingPriorityMode.HARD,
    val updatedAt: Long = 0,
)

/** Per-model scheduler override; absent means the global defaults apply. */
data class ModelRoutingPolicy(
    val modelId: String,
    val strategy: RoutingStrategy,
    val priorityMode: RoutingPriorityMode,
    val topK: Int,
    val revision: Long,
)

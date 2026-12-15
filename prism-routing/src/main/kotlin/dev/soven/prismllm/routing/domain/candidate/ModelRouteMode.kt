package dev.soven.prismllm.routing.domain.candidate

/** How a public model's credential list is produced. */
enum class ModelRouteMode(val value: String) {
    MANUAL("manual"),
    AUTO("auto"),
    RULES("rules"),
    AUGMENT("augment"),
    DISABLED("disabled"),
    ;

    companion object {
        fun fromValue(value: String): ModelRouteMode? = entries.firstOrNull { it.value == value }
    }
}

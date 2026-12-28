package dev.soven.prismllm.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("unit")
class ResponsesOutcomeTest {
    @Test
    fun successfulEventNamesCannotOverrideFailureOrPartialOutput() {
        for ((body, outcome) in listOf(
            """{"status":"failed"}""" to ResponsesOutcome.FAILED,
            """{"status":"completed","error":{"message":"failed"}}""" to ResponsesOutcome.FAILED,
            """{"status":"incomplete"}""" to ResponsesOutcome.INCOMPLETE,
            """{"status":"cancelled"}""" to ResponsesOutcome.CANCELLED,
            """{"status":"canceled"}""" to ResponsesOutcome.CANCELLED,
            """{"status":"completed","error":null}""" to ResponsesOutcome.COMPLETED,
            """{"id":"resp_1"}""" to ResponsesOutcome.COMPLETED,
        )) {
            assertEquals(outcome, ResponsesOutcome.fromBody(Json.parseToJsonElement(body).jsonObject))
            for (type in listOf("response.done", "response.completed")) {
                val frame = Json.parseToJsonElement("""{"type":"$type","response":$body}""").jsonObject
                assertEquals(outcome, ResponsesOutcome.fromEvent(frame))
            }
        }
    }

    @Test
    fun createdAndDeltaEventsNeverEndATurn() {
        for (type in listOf("response.created", "response.output_text.delta", "response.output_item.done")) {
            val frame = Json.parseToJsonElement("""{"type":"$type","response":{"status":"in_progress"}}""").jsonObject
            assertNull(ResponsesOutcome.fromEvent(frame))
        }
    }
}

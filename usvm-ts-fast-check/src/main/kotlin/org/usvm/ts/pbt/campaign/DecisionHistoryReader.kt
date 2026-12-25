package org.usvm.ts.pbt.campaign

import kotlinx.serialization.json.Json
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunResult
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.usvm.DecisionHistory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

private const val BYTE_MASK = 0xff

/** Research control for campaigns replaying a complete, frozen, integer fast-check history. */
internal fun decisionHistoryForExamples(
    configuration: PropertyRunConfiguration,
    concrete: PropertyRunResult?,
): DecisionHistory? {
    val location = System.getProperty("usvm.pbt.decisionHistory") ?: return null
    val count = configuration.examples.size
    val complete = configuration.numRuns == count && concrete?.status == PropertyRunStatus.SUCCESS &&
        concrete.numRuns == count && concrete.numSkips == 0 && configuration.replayPath == null
    if (!complete) return null

    val file = Path.of(location)
    val history = Json.decodeFromString<DecisionHistory>(Files.readString(file))
    val encoded = configuration.examples.joinToString("\n") { row ->
        row.joinToString(",") { value -> requireNotNull((value as JsConcreteValue.Number).number.bits) }
    }
    val hash = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray())
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and BYTE_MASK) }
    require(history.count == count && hash == history.inputHash) { "Decision history does not match explicit inputs" }

    val singles = java.lang.Boolean.getBoolean("usvm.pbt.singleDecisions")
    val cascade = java.lang.Boolean.getBoolean("usvm.pbt.cascadeDecisions")
    val observe = java.lang.Boolean.getBoolean("usvm.pbt.observeDecisions")
    val enabled = listOf(singles, cascade, observe).count { it }
    require(enabled <= 1)
    if (enabled == 0) return history

    require(history.mode == "full")
    val mode = when {
        singles -> "single"
        cascade -> "cascade"
        else -> "observe"
    }
    return history.copy(mode = mode)
}

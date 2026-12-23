package org.usvm.ts.calls

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.jacodb.ets.utils.DEFAULT_ARK_METHOD_NAME
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

private const val SCENARIO_SOURCE_FILE = "__usvm_lifecycle_scenario.ts"

/** TypeScript driver with an ordinary top-level function. Its imports are relative to the project root. */
@Serializable
internal data class CallsClassLifecycleScenario(val source: String, val entryFunction: String) {
    init {
        require(source.isNotBlank()) { "Lifecycle scenario source must be nonempty" }
        require(entryFunction.isNotBlank() && entryFunction != DEFAULT_ARK_METHOD_NAME) {
            "Lifecycle scenario must name a top-level entry function"
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
private val tsconfigJson = Json {
    allowComments = true
    allowTrailingComma = true
}

/** Adds the driver to the copied source tree and the compiler roots without editing application source. */
internal fun prepareClassLifecycleScenario(scope: Path, scenario: CallsClassLifecycleScenario): Path {
    val configPath = scope.resolve("tsconfig.json")
    val config = if (Files.isRegularFile(configPath)) {
        tsconfigJson.parseToJsonElement(Files.readString(configPath)).jsonObject
    } else {
        null
    }
    val configWithScenario = config?.let {
        val roots = it["files"]?.jsonArray
        require(roots != null || "extends" !in it) {
            "Lifecycle scenarios using an inherited tsconfig must explicitly list the project roots in files"
        }

        val updated = it.toMutableMap()
        if (roots == null && "include" !in it) {
            // Specifying files would otherwise turn off TypeScript's implicit include glob.
            updated["include"] = JsonArray(listOf(JsonPrimitive("**/*")))
        }
        updated["files"] = JsonArray(roots.orEmpty() + JsonPrimitive(SCENARIO_SOURCE_FILE))
        JsonObject(updated)
    }

    val sourcePath = scope.resolve(SCENARIO_SOURCE_FILE)
    Files.writeString(sourcePath, scenario.source, StandardOpenOption.CREATE_NEW)
    configWithScenario?.let { Files.writeString(configPath, it.toString()) }

    return sourcePath
}

internal fun classLifecycleEntryPoint(scene: EtsScene, scenario: CallsClassLifecycleScenario): EtsMethod {
    val files = scene.projectFiles.filter { it.name == SCENARIO_SOURCE_FILE }
    val entries = files.flatMap { file ->
        file.classes.filter { it.name == DEFAULT_ARK_CLASS_NAME }.flatMap { it.methods }
    }.filter { method ->
        method.name == scenario.entryFunction && method.cfg.stmts.isNotEmpty()
    }

    require(entries.size == 1) {
        "Expected one executable top-level function '${scenario.entryFunction}' in $SCENARIO_SOURCE_FILE, " +
            "found ${entries.size}"
    }
    return entries.single()
}

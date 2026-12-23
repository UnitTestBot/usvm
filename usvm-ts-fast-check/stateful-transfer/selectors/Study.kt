package org.usvm.ts.pbt.usvm

import kotlinx.serialization.json.*
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.generateEtsIR
import org.jacodb.ets.utils.loadEtsProjectFromIR
import org.usvm.SolverType
import org.usvm.UMachineOptions
import org.usvm.machine.state.TsState
import org.usvm.ts.pbt.backend.*
import org.usvm.ts.pbt.coverage.captureCoverageIdentity
import org.usvm.ts.pbt.fastcheck.FastCheckBackend
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import org.usvm.ts.pbt.manifest.toManifest
import org.usvm.ts.pbt.mapping.PropertyEtsMapper
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import java.io.File
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// A single-threaded experiment. Reset for every new machine.
internal object Trial {
    var arm = ""
    var steps = 0
    var removed = 0
    var stopped = false
    var keep: (TsState, EtsStmt) -> Boolean = { _, _ -> true }

    fun reset(label: String) {
        arm = label
        steps = 0
        removed = 0
        stopped = false
        keep = { _, _ -> true }
    }
}

private val codec = PropertyManifestJson.json
private fun loadScene(root: Path): EtsScene {
    val folder = generateEtsIR(
        keepPartialOutputOnFailure = false, projectPath = root, isProject = true,
        loadEntrypoints = false, useArkAnalyzerTypeInference = 1, timeout = 40.seconds,
        provider = EtsIrProvider.TS_FRONTEND,
    )
    try {
        return loadEtsProjectFromIR(projectFilesPath = folder, sdkFilesPath = null)
    } finally {
        folder.toFile().deleteRecursively()
    }
}

private fun numbers(input: List<JsConcreteValue>): JsonArray = JsonArray(input.map {
    val value = (it as JsConcreteValue.Number).number.toDouble()
    check(value.toLong().toDouble() == value)
    JsonPrimitive(value.toLong())
})

private class Subject(private val directory: File) {
    private val root = directory.resolve("src").toPath().toRealPath()
    private val scene = loadScene(root)
    private val backend = FastCheckBackend(listOf(root))
    private val replays = mutableMapOf<List<JsConcreteValue>, PropertyRunResult>()

    fun run(arm: String, seed: Int, limit: Int): JsonObject {
        val data = codec.parseToJsonElement(directory.resolve("$seed.json").readText()).jsonObject
        val property = codec.decodeFromJsonElement<PropertyDefinition>(data.getValue("property"))
        val manifest = property.toManifest()
        val mapping = PropertyEtsMapper(scene = scene, sourceRoots = listOf(root)).map(manifest)
        val prev = data.getValue("root").jsonPrimitive.content
        val coverage = codec.decodeFromString<PropertyCoverageArtifact>(
            data.getValue("coverage").toString().replace(prev, root.toString())
        )
        check(coverage.identity == captureCoverageIdentity(manifest, listOf(root)))
        val events = mutableListOf<JsonObject>()
        var replayNanos = 0L
        var calls = 0
        var misses = 0

        fun replay(input: List<JsConcreteValue>): PropertyRunResult {
            val start = System.nanoTime()
            calls++
            val result = replays.getOrPut(input) {
                misses++
                val config = PropertyRunConfiguration(
                    numRuns = 1, examples = listOf(input), exactReplay = true,
                    timeoutMillis = 10_000, coverageRequest = PropertyCoverageRequest(admittedOnly = true),
                )
                val execution = backend.run(property, config)
                check(execution.coverage?.identity == coverage.identity && execution.coverage?.admittedInvocations == 1)
                execution
            }
            replayNanos += System.nanoTime() - start
            return result
        }

        val feedback = UsvmCoverageFeedback(
            initialCoverage = coverage,
            includeStatements = true,
            replay = ::replay,
            maxApproachReroutesPerGoal = if (arm == "MIX") 4 else null,
            prioritizeNativeReplay = true,
        )
        val options = UMachineOptions(
            solverType = SolverType.YICES, solverTimeout = 250.milliseconds, timeout = 60.seconds,
            randomSeed = seed.toLong(), stepLimit = limit.toULong(), useSoftConstraints = true, stopOnCoverage = 0,
        )
        Trial.reset(arm)
        val start = System.nanoTime()
        val result = UsvmPropertySearcher(scene = scene, machineOptions = options).search(
            manifest = manifest, mapping = mapping, concreteCapability = ProjectionCapability(level = ProjectionLevel.EXACT),
            deadlineReached = null, coverageFeedback = feedback, completedInputLimit = 256,
            onCompletedInput = { entry ->
                events.add(buildJsonObject {
                    put("step", Trial.steps)
                    put("searchNs", System.nanoTime() - start - replayNanos)
                    put("args", numbers(entry.inputs))
                    put("outcome", entry.expectedOutcome.name)
                })
            },
        )
        val elapsed = System.nanoTime() - start
        val trace = checkNotNull(result.edgeGuidance)
        check(events.size == result.completedInputs.size)
        check(trace.evidenceStatus in listOf(UsvmCoverageEvidenceStatus.EXACT, UsvmCoverageEvidenceStatus.PARTIAL))
        val stats = checkNotNull(result.solverStatistics)

        return buildJsonObject {
            put("term", directory.name)
            put("seed", seed)
            put("arm", arm)
            put("stepLimit", limit)
            put("steps", Trial.steps)
            put("pruned", Trial.removed)
            put("closed", Trial.stopped)
            put("status", result.status.name)
            put("mapping", trace.evidenceStatus.name)
            put("initial", trace.initialGoals.size + trace.initialStatementGoals.size)
            put("remaining", trace.remainingGoals.size + trace.remainingStatementGoals.size)
            put("replay", calls)
            put("newReplays", misses)
            put("replayNs", replayNanos)
            put("replayStatus", JsonArray(trace.replays.map { JsonPrimitive(it.status.name) }))
            put("searchNs", elapsed - replayNanos)
            put("omitted", result.omittedCompletedInputs)
            put("solver", codec.encodeToJsonElement(stats))
            put("events", JsonArray(events))
            put("diagnostics", JsonArray(result.diagnostics.map { JsonPrimitive(it.message) }))
        }
    }
}

fun main(args: Array<String>) {
    val base = File(args[0])
    val jobs = base.resolve(args[1]).readLines()
    val target = base.resolve(args[2])
    check(target.createNewFile())
    val clients = mutableMapOf<String, Subject>()
    for (job in jobs) {
        val (term, seed, arm, steps) = job.split(" ")
        val client = clients.getOrPut(term) { Subject(base.resolve("cases/$term")) }
        val result = client.run(arm, seed.toInt(), steps.toInt())
        target.appendText(result.toString() + "\n")
        println("$job ${result["status"]} ${result["steps"]} steps")
    }
}

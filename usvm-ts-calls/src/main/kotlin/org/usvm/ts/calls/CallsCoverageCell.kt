package org.usvm.ts.calls

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import org.usvm.SolverType
import org.usvm.ts.pbt.model.encodeToUtf8SafeString
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

@Serializable
internal data class CallsCoverageUniverseIdentity(
    val toolRevision: String,
    val nativeFrontendRevision: String,
    val sourceManifest: String,
    val sourceIdentity: CallsCoverageSourceIdentity,
    val projectIndex: Int,
    val functionIndex: Int,
    val sourceFile: String,
)

@Serializable
internal data class CallsCoverageUniverseRecord(
    val identity: CallsCoverageUniverseIdentity,
    val universe: CallsCoverageUniverse,
)

@Serializable
internal data class CallsCoverageCellIdentity(
    val schemaVersion: Int,
    val toolRevision: String,
    val nativeFrontendRevision: String,
    val sourceManifest: String,
    val sourceIdentity: CallsCoverageSourceIdentity,
    val solver: String,
    val projectIndex: Int,
    val functionIndex: Int,
    val profile: CallsExperimentProfile,
    val seed: Long,
    val budgetMillis: Long,
    val solverLimitMillis: Long,
    val candidateCap: Int,
    val coverageUniverseSha256: String,
)

@Serializable
internal data class CallsCoverageReplayEvent(
    val index: Int,
    val replay: CallsCoverageReplayResult? = null,
    val error: String? = null,
)

@Serializable
internal data class CallsCoverageCheckpoint(
    val searchBudgetMillis: Long,
    val emittedCandidates: Int,
    val replayedCandidates: Int,
    val coveredStatements: Int,
    val totalStatements: Int,
    val coveredIfArms: Int,
)

@Serializable
internal data class CallsCoverageCellResult(
    val identity: CallsCoverageCellIdentity,
    val search: CallsCoverageSearchResult,
    val replayErrors: Int,
    val completionMismatches: Int,
    val replayElapsedMillis: Long,
    val cellElapsedMillis: Long,
    val checkpoints: List<CallsCoverageCheckpoint>,
)

internal fun runCoverageUniverse(
    args: List<String>,
    runtimeToolRevision: String = CallsBuildIdentity.toolRevision,
    runtimeNativeFrontendRevision: String = CallsBuildIdentity.nativeFrontendRevision,
    probeFunction: (CallsCoverageSource) -> CallsCoverageUniverse = { source ->
        OriginalTypeScriptCoverageReplayer(
            sourceRoot = source.sourceRoot,
            function = source.function,
        ).use { replayer -> replayer.probeUniverse(timeoutMillis = REPLAY_TIMEOUT_MILLIS) }
    },
) {
    require(args.size == COVERAGE_UNIVERSE_ARGUMENT_COUNT) { "coverage-universe requires 4 arguments" }
    val arguments = args.iterator()
    val manifestArgument = arguments.next()
    val projectIndex = arguments.next().toInt()
    val functionIndex = arguments.next().toInt()
    val source = CallsCoverageSource.load(
        manifestPath = Path.of(manifestArgument),
        projectIndex = projectIndex,
        functionIndex = functionIndex,
    )
    validateCoverageManifestBuild(
        manifest = source.manifest,
        runtimeToolRevision = runtimeToolRevision,
        runtimeNativeFrontendRevision = runtimeNativeFrontendRevision,
    )
    val output = Path.of(arguments.next()).toAbsolutePath().normalize()
    require(System.getenv("ETS_FRONTEND_SCRIPT") == null) { "ETS_FRONTEND_SCRIPT must be unset" }

    Files.createDirectories(output)
    require(Files.list(output).use { entries -> entries.findAny().isEmpty }) {
        "Coverage universe output directory is not empty"
    }
    val identity = CallsCoverageUniverseIdentity(
        toolRevision = runtimeToolRevision,
        nativeFrontendRevision = runtimeNativeFrontendRevision,
        sourceManifest = source.manifestPath.toString(),
        sourceIdentity = source.identity,
        projectIndex = projectIndex,
        functionIndex = functionIndex,
        sourceFile = source.function.sourceFile,
    )
    require(Regex("[0-9a-f]{40}").matches(identity.toolRevision)) { "Coverage build must be clean" }
    source.verifyUnchanged()
    val universe = probeFunction(source)
    source.verifyUnchanged()
    val record = CallsCoverageUniverseRecord(identity = identity, universe = universe)
    writeCallsArtifactAtomically(output.resolve("universe.json"), encodeCallsArtifact(record))
    System.out.appendLine(encodeCallsArtifact(record))
}

internal fun runCoverageCell(
    args: List<String>,
    runtimeToolRevision: String = CallsBuildIdentity.toolRevision,
    runtimeNativeFrontendRevision: String = CallsBuildIdentity.nativeFrontendRevision,
    searchFunction: (CallsCoverageSearchRequest) -> CallsCoverageSearchResult = CurrentTsCallsCoverageEngine()::search,
) {
    val cellStarted = TimeSource.Monotonic.markNow()
    val request = parseCoverageCellRequest(
        args = args,
        runtimeToolRevision = runtimeToolRevision,
        runtimeNativeFrontendRevision = runtimeNativeFrontendRevision,
    )
    val source = request.source
    val identity = request.identity
    val output = request.output
    require(Regex("[0-9a-f]{40}").matches(identity.toolRevision)) { "Coverage build must be clean" }

    Files.createDirectories(output)
    val identityPath = output.resolve("identity.json")
    val expectedIdentity = encodeCallsArtifact(identity)
    if (Files.exists(identityPath)) {
        require(Files.readString(identityPath).trim() == expectedIdentity) { "Cell identity changed" }
    } else {
        require(Files.list(output).use { entries -> entries.findAny().isEmpty }) { "Output directory is not empty" }
        writeCallsArtifactAtomically(identityPath, expectedIdentity)
    }
    require(!Files.exists(output.resolve("result.json"))) { "Cell already completed" }

    val search = loadOrRunCoverageSearch(
        source = source,
        identity = identity,
        output = output,
        searchFunction = searchFunction,
    )
    val events = replayCoverageCandidates(source = source, search = search, output = output)

    source.verifyUnchanged()
    val result = CallsCoverageCellResult(
        identity = identity,
        search = search,
        replayErrors = events.count { it.error != null },
        completionMismatches = events.indices.count { index ->
            val replayCompletion = events[index].replay?.completion
            replayCompletion != null && replayCompletion != search.candidates[index].completion
        },
        replayElapsedMillis = events.sumOf { event -> event.replay?.replayElapsedMillis ?: 0L },
        cellElapsedMillis = cellStarted.elapsedNow().inWholeMilliseconds,
        checkpoints = coverageCheckpoints(
            search = search,
            events = events,
            universe = request.universe,
            budgetMillis = identity.budgetMillis,
        ),
    )
    writeCallsArtifactAtomically(output.resolve("result.json"), encodeCallsArtifact(result))
    System.out.appendLine(encodeCallsArtifact(result))
}

private data class CoverageCellRequest(
    val source: CallsCoverageSource,
    val identity: CallsCoverageCellIdentity,
    val output: Path,
    val universe: CallsCoverageUniverse,
)

private fun parseCoverageCellRequest(
    args: List<String>,
    runtimeToolRevision: String,
    runtimeNativeFrontendRevision: String,
): CoverageCellRequest {
    require(args.size == COVERAGE_CELL_ARGUMENT_COUNT) {
        "coverage-cell requires $COVERAGE_CELL_ARGUMENT_COUNT arguments"
    }
    val arguments = args.iterator()
    val manifestPath = Path.of(arguments.next())
    val projectIndex = arguments.next().toInt()
    val functionIndex = arguments.next().toInt()
    val source = CallsCoverageSource.load(manifestPath, projectIndex = projectIndex, functionIndex = functionIndex)
    validateCoverageManifestBuild(
        manifest = source.manifest,
        runtimeToolRevision = runtimeToolRevision,
        runtimeNativeFrontendRevision = runtimeNativeFrontendRevision,
    )
    val profile = CallsExperimentProfile.valueOf(arguments.next())
    val seed = arguments.next().toLong()
    val output = Path.of(arguments.next()).toAbsolutePath().normalize()
    val budgetMillis = arguments.next().toLong()
    val solverLimitMillis = arguments.next().toLong()
    val candidateCap = arguments.next().toInt()
    val universeBytes = Files.readAllBytes(Path.of(arguments.next()).toRealPath())
    val universeRecord = CallsExperimentJson.json.decodeFromString<CallsCoverageUniverseRecord>(
        universeBytes.toString(Charsets.UTF_8),
    )
    require(seed in source.manifest.seeds) { "Seed is outside the frozen source manifest" }
    require(budgetMillis > 0 && solverLimitMillis in 1..budgetMillis && candidateCap > 0)
    require(System.getenv("ETS_FRONTEND_SCRIPT") == null) { "ETS_FRONTEND_SCRIPT must be unset" }
    val expectedUniverseIdentity = CallsCoverageUniverseIdentity(
        toolRevision = runtimeToolRevision,
        nativeFrontendRevision = runtimeNativeFrontendRevision,
        sourceManifest = source.manifestPath.toString(),
        sourceIdentity = source.identity,
        projectIndex = projectIndex,
        functionIndex = functionIndex,
        sourceFile = source.function.sourceFile,
    )
    require(universeRecord.identity == expectedUniverseIdentity) { "Coverage universe identity differs" }
    val universe = universeRecord.universe
    val includesEntrySource = source.function.sourceFile in universe.sourceFiles
    val hasSupportedStatements = universe.supportedStatementKeys.isNotEmpty()
    require(includesEntrySource && hasSupportedStatements) {
        "Coverage universe does not include the entry source statements"
    }

    val identity = CallsCoverageCellIdentity(
        schemaVersion = 3,
        toolRevision = runtimeToolRevision,
        nativeFrontendRevision = runtimeNativeFrontendRevision,
        sourceManifest = source.manifestPath.toString(),
        sourceIdentity = source.identity,
        solver = source.manifest.solver,
        projectIndex = projectIndex,
        functionIndex = functionIndex,
        profile = profile,
        seed = seed,
        budgetMillis = budgetMillis,
        solverLimitMillis = solverLimitMillis,
        candidateCap = candidateCap,
        coverageUniverseSha256 = callsArtifactSha256(universeBytes),
    )

    return CoverageCellRequest(source = source, identity = identity, output = output, universe = universe)
}

private fun loadOrRunCoverageSearch(
    source: CallsCoverageSource,
    identity: CallsCoverageCellIdentity,
    output: Path,
    searchFunction: (CallsCoverageSearchRequest) -> CallsCoverageSearchResult,
): CallsCoverageSearchResult {
    val candidatePath = output.resolve("candidates.jsonl")
    val searchPath = output.resolve("search.json")

    return if (Files.exists(searchPath)) {
        CallsExperimentJson.json.decodeFromString<CallsCoverageSearchResult>(Files.readString(searchPath))
    } else {
        require(!Files.exists(candidatePath)) { "Interrupted search requires investigation before restart" }
        source.verifyUnchanged()
        val request = CallsCoverageSearchRequest(
            sourceRoot = source.sourceRoot,
            project = source.project,
            function = source.function,
            profile = identity.profile,
            frozenModelIds = source.manifest.modelSet.ids,
            expectedNativeFrontendRevision = identity.nativeFrontendRevision,
            seed = identity.seed,
            budget = identity.budgetMillis.milliseconds,
            solverQueryLimit = identity.solverLimitMillis.milliseconds,
            solverType = SolverType.valueOf(identity.solver),
            candidateCap = identity.candidateCap,
            onCandidate = { candidate -> appendCallsJournalDurably(candidatePath, encodeCallsArtifact(candidate)) },
        )
        val result = searchFunction(request)
        source.verifyUnchanged()
        val persistedCandidates = readCallsJournal<CallsCoverageCandidate>(candidatePath)
        require(result.candidates == persistedCandidates) { "Persisted candidate journal differs from search result" }
        writeCallsArtifactAtomically(searchPath, encodeCallsArtifact(result))
        result
    }
}

private fun replayCoverageCandidates(
    source: CallsCoverageSource,
    search: CallsCoverageSearchResult,
    output: Path,
): List<CallsCoverageReplayEvent> {
    val replayPath = output.resolve("replays.jsonl")
    val events = readCallsJournal<CallsCoverageReplayEvent>(replayPath).toMutableList()
    require(events.map(CallsCoverageReplayEvent::index) == events.indices.toList()) {
        "Replay journal has missing or duplicate indices"
    }
    source.verifyUnchanged()
    if (search.candidates.isNotEmpty()) {
        OriginalTypeScriptCoverageReplayer(
            sourceRoot = source.sourceRoot,
            function = source.function,
        ).use { replayer ->
            search.candidates.indices.drop(events.size).forEach { index ->
                val candidate = search.candidates[index]
                source.verifyUnchanged()
                val replay = runCatching {
                    replayer.replay(inputs = candidate.inputs, timeoutMillis = REPLAY_TIMEOUT_MILLIS)
                }
                source.verifyUnchanged()
                val event = CallsCoverageReplayEvent(
                    index = index,
                    replay = replay.getOrNull(),
                    error = replay.exceptionOrNull()?.let { error -> error.message ?: error::class.java.name },
                )
                appendCallsJournalDurably(replayPath, encodeCallsArtifact(event))
                events += event
            }
        }
    }

    return events
}

private fun coverageCheckpoints(
    search: CallsCoverageSearchResult,
    events: List<CallsCoverageReplayEvent>,
    universe: CallsCoverageUniverse,
    budgetMillis: Long,
): List<CallsCoverageCheckpoint> {
    return COVERAGE_CHECKPOINT_MILLIS.filter { it <= budgetMillis }.map { checkpoint ->
        val indices = search.candidates.indices.filter { index ->
            search.candidates[index].emittedAtMillis <= checkpoint
        }
        val replayed = indices.mapNotNull { index -> events[index].replay }
        val accepted = indices.mapNotNull { index ->
            val event = events[index]
            val expectedCompletion = search.candidates[index].completion
            event.replay?.takeIf { replay -> event.error == null && replay.completion == expectedCompletion }
        }
        val coveredStatements = accepted.flatMap { it.coveredStatementKeys }.toSet()
        val coveredIfArms = accepted.flatMap { it.coveredIfArmKeys }.toSet()
        require(universe.supportedStatementKeys.containsAll(coveredStatements)) {
            "Replayed statements extend beyond the frozen coverage universe"
        }
        CallsCoverageCheckpoint(
            searchBudgetMillis = checkpoint,
            emittedCandidates = indices.size,
            replayedCandidates = replayed.size,
            coveredStatements = coveredStatements.size,
            totalStatements = universe.supportedStatementKeys.size,
            coveredIfArms = coveredIfArms.size,
        )
    }
}

private fun validateCoverageManifestBuild(
    manifest: CallsExperimentManifest,
    runtimeToolRevision: String,
    runtimeNativeFrontendRevision: String,
) {
    require(manifest.toolRevision == runtimeToolRevision) {
        "Coverage manifest tool revision differs from the running build"
    }
    require(manifest.nativeFrontendRevision == runtimeNativeFrontendRevision) {
        "Coverage manifest frontend revision differs from the running build"
    }
}

internal inline fun <reified T> readCallsJournal(path: Path): List<T> = if (Files.exists(path)) {
    Files.readAllLines(path).filter(String::isNotBlank).map { line ->
        CallsExperimentJson.json.decodeFromString<T>(line)
    }
} else {
    emptyList()
}

internal inline fun <reified T> encodeCallsArtifact(value: T): String =
    CallsExperimentJson.json.encodeToUtf8SafeString(value)

internal fun appendCallsJournalDurably(path: Path, line: String) {
    val bytes = ByteBuffer.wrap((line + "\n").toByteArray(Charsets.UTF_8))
    FileChannel.open(
        path,
        StandardOpenOption.CREATE,
        StandardOpenOption.WRITE,
        StandardOpenOption.APPEND,
    ).use { channel ->
        while (bytes.hasRemaining()) channel.write(bytes)
        channel.force(true)
    }
}

internal fun writeCallsArtifactAtomically(path: Path, contents: String) {
    val temporary = path.resolveSibling("${path.fileName}.tmp")
    Files.writeString(temporary, contents + "\n")
    FileChannel.open(temporary, StandardOpenOption.READ).use { it.force(true) }
    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE)
}

private const val COVERAGE_CELL_ARGUMENT_COUNT = 10
private const val REPLAY_TIMEOUT_MILLIS = 20_000L
private const val FIRST_CHECKPOINT_MILLIS = 30_000L
private const val SECOND_CHECKPOINT_MILLIS = 60_000L
private const val THIRD_CHECKPOINT_MILLIS = 120_000L
private val COVERAGE_CHECKPOINT_MILLIS = listOf(
    FIRST_CHECKPOINT_MILLIS,
    SECOND_CHECKPOINT_MILLIS,
    THIRD_CHECKPOINT_MILLIS,
)

internal fun callsArtifactSha256(bytes: ByteArray): String =
    formatCallsDigest(MessageDigest.getInstance("SHA-256").digest(bytes))

internal fun formatCallsDigest(digest: ByteArray): String = digest
    .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and UNSIGNED_BYTE_MASK) }

private const val COVERAGE_UNIVERSE_ARGUMENT_COUNT = 4
private const val UNSIGNED_BYTE_MASK = 0xff

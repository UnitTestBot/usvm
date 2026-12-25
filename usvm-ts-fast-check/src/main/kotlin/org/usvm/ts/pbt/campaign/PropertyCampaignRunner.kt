package org.usvm.ts.pbt.campaign

import kotlinx.serialization.Serializable
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrGenerationTimeoutException
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.generateEtsIR
import org.jacodb.ets.utils.loadEtsProjectFromIR
import org.usvm.SolverType
import org.usvm.UMachineOptions
import org.usvm.ts.pbt.FastCheckDiagnosticCode
import org.usvm.ts.pbt.backend.ProjectionCapability
import org.usvm.ts.pbt.backend.ProjectionLevel
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.PropertyFailureKind
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunResult
import org.usvm.ts.pbt.backend.WitnessAdmission
import org.usvm.ts.pbt.backend.WitnessEvidenceDelta
import org.usvm.ts.pbt.backend.WitnessReplayConfiguration
import org.usvm.ts.pbt.backend.WitnessReplayDeadline
import org.usvm.ts.pbt.backend.WitnessReplayStatus
import org.usvm.ts.pbt.backend.captureWitness
import org.usvm.ts.pbt.fastcheck.BackendErrorKind
import org.usvm.ts.pbt.fastcheck.FastCheckBackend
import org.usvm.ts.pbt.fastcheck.PbtBackendException
import org.usvm.ts.pbt.manifest.toManifest
import org.usvm.ts.pbt.mapping.PropertyEtsMapper
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.observation.PropertyObservationRequest
import org.usvm.ts.pbt.observation.PropertyObservationSource
import org.usvm.ts.pbt.usvm.UsvmCompletedInput
import org.usvm.ts.pbt.usvm.UsvmCoverageFeedback
import org.usvm.ts.pbt.usvm.UsvmInputHints
import org.usvm.ts.pbt.usvm.UsvmPropertySearchResult
import org.usvm.ts.pbt.usvm.UsvmPropertySearchStatus
import org.usvm.ts.pbt.usvm.UsvmPropertySearcher
import org.usvm.ts.pbt.usvm.UsvmPropertyViolationTarget
import org.usvm.ts.pbt.validation.requireValid
import org.usvm.ts.pbt.validation.validatePropertyDefinition
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CancellationException
import kotlin.time.Duration.Companion.milliseconds

@Serializable
enum class PropertyCampaignMode { PBT_ONLY, SYMBOLIC_ONLY, SEQUENTIAL, COVERAGE_FEEDBACK }

@Serializable
enum class PropertyCampaignPhase { PREPARATION, PBT, SYMBOLIC, CONFIRMATION }

/** COMPLETED describes orchestration; inspect the retained engine results for unsupported or incomplete work. */
@Serializable
enum class PropertyCampaignStop { COMPLETED, DEADLINE, EXECUTION_FAILURE }

internal const val INVALID_COVERED_PATH_LIMIT =
    "Covered paths require COVERAGE_FEEDBACK and a limit of 1..${UsvmInputHints.MAX_RETRIES}, or 0 to disable"

internal fun requireFeedbackMode(mode: PropertyCampaignMode, preferCoverage: Boolean, confirmDuringSearch: Boolean) {
    if (preferCoverage || confirmDuringSearch) {
        require(mode == PropertyCampaignMode.COVERAGE_FEEDBACK) {
            "preferCoverage and confirmDuringSearch require COVERAGE_FEEDBACK"
        }
    }
}

internal fun validCoveredPathLimit(mode: PropertyCampaignMode?, limit: Int): Boolean =
    limit == 0 || (mode == PropertyCampaignMode.COVERAGE_FEEDBACK && limit in 1..UsvmInputHints.MAX_RETRIES)

/** Only native violations count as confirmed; symbolic inputs remain candidates until replay succeeds. */
@Serializable
data class PropertyCampaignResult(
    val propertyId: PropertyId,
    val mode: PropertyCampaignMode,
    val concrete: PropertyRunResult?,
    val symbolic: UsvmPropertySearchResult?,
    val confirmation: WitnessEvidenceDelta?,
    val stop: PropertyCampaignStop,
    val stoppedAt: PropertyCampaignPhase?,
    val elapsedMillis: Long,
    val diagnostic: String?,
    val symbolicInputReplays: List<SymbolicInputReplay> = emptyList(),
    val symbolicGoalReplays: List<SymbolicInputReplay> = emptyList(),
) {
    val confirmedViolation: Boolean
        get() = concrete?.failure?.kind == PropertyFailureKind.PROPERTY ||
            confirmation?.status == WitnessReplayStatus.CONFIRMED_PROPERTY_VIOLATION
}

/** One concrete generation phase followed by the unchanged original-property symbolic query. */
class PropertyCampaignRunner(
    private val sourceRoot: Path,
    private val tsconfig: Path? = null,
    private val nodeExecutable: String = "node",
    private val machineOptions: UMachineOptions = UMachineOptions(solverType = SolverType.YICES),
) {
    /**
     * Keeps phase transitions and retained partial results under the same deadline.
     * [maxCoveredPaths] bounds distinct routes from admitted examples. Zero disables this extra search.
     * [preferCoverage] prioritizes successful scalar inputs that add coverage. An implicit request can
     * capture up to 64 arguments within the existing record and byte limits. Explicit limits always win.
     * [confirmDuringSearch] enables live confirmation even when [maxCoveredPaths] is zero.
     */
    fun runArtifact(
        property: PropertyDefinition,
        mode: PropertyCampaignMode,
        configuration: PropertyRunConfiguration = PropertyRunConfiguration(),
        validationReserveMillis: Long = DEFAULT_VALIDATION_RESERVE_MILLIS,
        pbtAllocationMillis: Long? = null,
        shrinkWitness: Boolean = true,
        completedInputLimit: Int = 0,
        statementCoverageFeedback: Boolean = false,
        maxApproachReroutesPerGoal: Int? = null,
        maxInputRetries: Int = 0,
        maxCoveredPaths: Int = 0,
        preferCoverage: Boolean = false,
        confirmDuringSearch: Boolean = false,
    ): PropertyCampaignArtifact = runArtifact(
        property = property,
        mode = mode,
        configuration = configuration,
        validationReserveMillis = validationReserveMillis,
        pbtAllocationMillis = pbtAllocationMillis,
        shrinkWitness = shrinkWitness,
        completedInputLimit = completedInputLimit,
        statementCoverageFeedback = statementCoverageFeedback,
        maxApproachReroutesPerGoal = maxApproachReroutesPerGoal,
        maxInputRetries = maxInputRetries,
        maxCoveredPaths = maxCoveredPaths,
        preferCoverage = preferCoverage,
        confirmDuringSearch = confirmDuringSearch,
        externalDeadlineEpochMillis = null,
        publicationReserveMillis = 0,
    )

    @Suppress("LongMethod", "LongParameterList")
    internal fun runArtifact(
        property: PropertyDefinition,
        mode: PropertyCampaignMode,
        configuration: PropertyRunConfiguration = PropertyRunConfiguration(),
        validationReserveMillis: Long = DEFAULT_VALIDATION_RESERVE_MILLIS,
        pbtAllocationMillis: Long? = null,
        shrinkWitness: Boolean = true,
        completedInputLimit: Int = 0,
        statementCoverageFeedback: Boolean = false,
        maxApproachReroutesPerGoal: Int? = null,
        maxInputRetries: Int = 0,
        externalDeadlineEpochMillis: Long?,
        publicationReserveMillis: Long = 0,
        maxCoveredPaths: Int = 0,
        preferCoverage: Boolean = false,
        confirmDuringSearch: Boolean = false,
    ): PropertyCampaignArtifact {
        require(externalDeadlineEpochMillis == null || externalDeadlineEpochMillis > 0) {
            "External deadline epoch must be positive"
        }
        require(publicationReserveMillis >= 0) { "Publication reserve must not be negative" }
        require(completedInputLimit >= 0) { "Completed input limit must not be negative" }
        require(completedInputLimit == 0 || mode != PropertyCampaignMode.PBT_ONLY) {
            "Completed input capture requires a symbolic campaign mode"
        }
        validateControls(mode, configuration, validationReserveMillis, pbtAllocationMillis)
        require(validCoveredPathLimit(mode, maxCoveredPaths)) { INVALID_COVERED_PATH_LIMIT }
        val prioritizeCoverage = preferCoverage || configuration.observationRequest?.preferCoverage == true
        requireFeedbackMode(mode, prioritizeCoverage, confirmDuringSearch)

        val guided = mode == PropertyCampaignMode.COVERAGE_FEEDBACK
        require(maxInputRetries in 0..UsvmInputHints.MAX_RETRIES && (guided || maxInputRetries == 0)) {
            "Input retries require coverage feedback and a limit between 0 and ${UsvmInputHints.MAX_RETRIES}"
        }
        if (maxApproachReroutesPerGoal != null) {
            require(guided && maxApproachReroutesPerGoal >= 0) {
                "An approach limit must be non-negative and requires coverage-feedback mode"
            }
        }
        require(!statementCoverageFeedback || guided) {
            "Statement coverage feedback requires coverage-feedback mode"
        }

        val startedAt = System.nanoTime()
        val timeoutMillis = campaignTimeoutMillis(configuration, externalDeadlineEpochMillis, publicationReserveMillis)
        val deadline = if (timeoutMillis > 0) WitnessReplayDeadline(timeoutMillis = timeoutMillis) else null
        requireValid(validatePropertyDefinition(property))

        var usedConfiguration = configuration
        var phaseDiagnostic: String? = null
        var metadata: PropertyCampaignMetadata? = null
        var phase = PropertyCampaignPhase.PREPARATION
        var concrete: PropertyRunResult? = null
        var symbolic: UsvmPropertySearchResult? = null
        var confirmation: WitnessEvidenceDelta? = null
        var inputReplays: SymbolicInputReplayCollector? = null

        fun result(
            stop: PropertyCampaignStop = PropertyCampaignStop.COMPLETED,
            diagnostic: String? = phaseDiagnostic,
        ) = PropertyCampaignArtifact(
            property = property,
            configuration = usedConfiguration,
            validationReserveMillis = validationReserveMillis,
            pbtAllocationMillis = pbtAllocationMillis,
            shrinkWitness = shrinkWitness,
            completedInputLimit = completedInputLimit,
            statementCoverageFeedback = statementCoverageFeedback,
            maxApproachReroutesPerGoal = maxApproachReroutesPerGoal,
            maxInputRetries = maxInputRetries,
            maxCoveredPaths = maxCoveredPaths,
            preferCoverage = prioritizeCoverage,
            confirmDuringSearch = confirmDuringSearch,
            result = PropertyCampaignResult(
                propertyId = property.id,
                mode = mode,
                concrete = concrete,
                symbolic = symbolic,
                confirmation = confirmation,
                symbolicInputReplays = inputReplays?.replays.orEmpty(),
                symbolicGoalReplays = inputReplays?.goalReplays.orEmpty(),
                stop = stop,
                stoppedAt = phase.takeUnless { stop == PropertyCampaignStop.COMPLETED },
                elapsedMillis = (System.nanoTime() - startedAt) / NANOS_PER_MILLISECOND,
                diagnostic = listOfNotNull(phaseDiagnostic, diagnostic).distinct()
                    .joinToString(separator = "; ").takeIf(String::isNotEmpty),
            ),
            metadata = metadata,
        )

        try {
            if (deadline == null) return result(PropertyCampaignStop.DEADLINE)

            val root = sourceRoot.toRealPath()
            if (deadline.remainingMillis() <= 0) return result(PropertyCampaignStop.DEADLINE)

            metadata = captureMetadata(property = property, root = root)
            if (deadline.remainingMillis() <= 0) return result(PropertyCampaignStop.DEADLINE)

            val backend = FastCheckBackend(listOf(root), nodeExecutable = nodeExecutable, tsconfig = tsconfig)
            if (deadline.remainingMillis() <= 0) return result(PropertyCampaignStop.DEADLINE)

            usedConfiguration = evidenceConfiguration(
                configuration = configuration,
                sources = requireNotNull(metadata).sources,
                guided = guided,
                captureNative = completedInputLimit > 0,
                preferCoverage = prioritizeCoverage,
            )

            if (mode != PropertyCampaignMode.SYMBOLIC_ONLY) {
                phase = PropertyCampaignPhase.PBT
                val generation = generate(property, backend, usedConfiguration, deadline, pbtAllocationMillis)
                concrete = generation.getOrNull()
                phaseDiagnostic = generation.exceptionOrNull()?.let { error ->
                    "PBT allocation expired: ${error.message}"
                }

                if (deadline.remainingMillis() <= 0) return result(PropertyCampaignStop.DEADLINE)
                if (concrete?.failure?.kind == PropertyFailureKind.PROPERTY) return result()
                val coverageTimedOut = concrete?.let(::coverageCollectionTimedOut) == true
                val generationTimedOut = concrete?.failure?.kind == PropertyFailureKind.TIMEOUT
                if ((coverageTimedOut || generationTimedOut) && pbtAllocationMillis == null) {
                    return result(PropertyCampaignStop.DEADLINE)
                }
                if (coverageTimedOut || generationTimedOut) {
                    phaseDiagnostic = "PBT allocation ended with incomplete evidence; " +
                        "symbolic search uses the remainder"
                }
                if (mode == PropertyCampaignMode.PBT_ONLY) return result()
            }

            phase = PropertyCampaignPhase.SYMBOLIC
            if (deadline.remainingMillis() <= validationReserveMillis) {
                return result(PropertyCampaignStop.DEADLINE)
            }

            val sources = captureSources(property, root)
            val coverageRequest = usedConfiguration.coverageRequest ?: PropertyCoverageRequest()
            if (guided || completedInputLimit > 0) {
                inputReplays = SymbolicInputReplayCollector(
                    property, backend, root, sources, coverageRequest.copy(admittedOnly = true),
                    deadline, validationReserveMillis, limit = completedInputLimit,
                )
            }

            fun confirmCandidate(candidate: UsvmPropertySearchResult) = confirm(
                backend,
                property,
                candidate,
                inputReplays?.sources ?: sources,
                usedConfiguration,
                deadline,
                validationReserveMillis,
                shrinkWitness,
            )

            val verifyDuringSearch = confirmDuringSearch || maxCoveredPaths > 0
            val online = if (verifyDuringSearch) OnlineConfirmation(::confirmCandidate) else null
            symbolic = search(
                property = property,
                root = root,
                deadline = deadline,
                validationReserveMillis = validationReserveMillis,
                feedback = if (guided) {
                    UsvmCoverageFeedback(
                        initialCoverage = concrete?.coverage,
                        decisionHistory = decisionHistoryForExamples(usedConfiguration, concrete),
                        inputHints = concrete?.observations?.takeIf { maxInputRetries > 0 }?.let {
                            UsvmInputHints.fromObservations(it, limit = maxInputRetries)
                        },
                        coveredPathInputs = concrete?.observations?.takeIf { maxCoveredPaths > 0 }?.let {
                            UsvmInputHints.forCoveredPaths(it, limit = maxCoveredPaths)
                        },
                        verifyViolation = online?.let { it::verify },
                        nativeReplay = requireNotNull(inputReplays)::replayForGuidance,
                        includeStatements = statementCoverageFeedback,
                        maxApproachReroutesPerGoal = maxApproachReroutesPerGoal,
                        crossingInputLimit = completedInputLimit,
                        nativeCrossingReplay = inputReplays.takeIf { completedInputLimit > 0 }?.let {
                            it::replayCrossedGoal
                        },
                    )
                } else {
                    null
                },
                completedInputLimit = completedInputLimit,
                onCompletedInput = inputReplays?.let { it::captureForValidation },
            )
            if (symbolic == null) return result(PropertyCampaignStop.DEADLINE)

            val crossedGoalWork = symbolic.edgeGuidance?.replays.orEmpty().any { it.crossedBeforeCompletion }
            val hasNativeWork = symbolic.target != null || symbolic.completedInputs.isNotEmpty() || crossedGoalWork
            if (hasNativeWork) phase = PropertyCampaignPhase.CONFIRMATION

            if (online != null) {
                confirmation = online.confirmationFor(symbolic)
                if (online.timedOut && confirmation == null) {
                    phase = PropertyCampaignPhase.CONFIRMATION
                    return result(PropertyCampaignStop.DEADLINE, diagnostic = online.diagnostic)
                }
            } else if (symbolic.target != null) {
                confirmation = confirmCandidate(symbolic)
            }

            inputReplays?.collectCrossedGoals(symbolic.edgeGuidance, symbolic.completedInputs)
            inputReplays?.collect(symbolic.completedInputs, cachedOnly = online != null && confirmation != null)
            phaseDiagnostic = listOfNotNull(phaseDiagnostic, online?.diagnostic, inputReplays?.diagnostic)
                .joinToString(separator = "; ").takeIf(String::isNotEmpty)

            val expired = symbolic.status == UsvmPropertySearchStatus.TIMEOUT ||
                confirmation?.status == WitnessReplayStatus.TIMEOUT || inputReplays?.timedOut == true ||
                deadline.remainingMillis() <= 0
            val stop = if (expired) PropertyCampaignStop.DEADLINE else PropertyCampaignStop.COMPLETED
            return result(stop)
        } catch (error: PbtBackendException) {
            val stop = if (error.kind == BackendErrorKind.TIMEOUT) {
                PropertyCampaignStop.DEADLINE
            } else {
                PropertyCampaignStop.EXECUTION_FAILURE
            }
            return result(stop = stop, diagnostic = "${error.code}: ${error.message}")
        } catch (error: CancellationException) {
            throw error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: EtsIrGenerationTimeoutException) {
            return result(stop = PropertyCampaignStop.DEADLINE, diagnostic = error.message)
        } catch (error: IOException) {
            return result(stop = PropertyCampaignStop.EXECUTION_FAILURE, diagnostic = error.message)
        } catch (error: IllegalArgumentException) {
            return result(stop = PropertyCampaignStop.EXECUTION_FAILURE, diagnostic = error.message)
        } catch (error: IllegalStateException) {
            return result(
                stop = PropertyCampaignStop.EXECUTION_FAILURE,
                diagnostic = "${error.javaClass.simpleName}: ${error.message}",
            )
        }
    }

    fun run(
        property: PropertyDefinition,
        mode: PropertyCampaignMode,
        configuration: PropertyRunConfiguration = PropertyRunConfiguration(),
        validationReserveMillis: Long = DEFAULT_VALIDATION_RESERVE_MILLIS,
        pbtAllocationMillis: Long? = null,
        shrinkWitness: Boolean = true,
        completedInputLimit: Int = 0,
        maxCoveredPaths: Int = 0,
        preferCoverage: Boolean = false,
        confirmDuringSearch: Boolean = false,
    ): PropertyCampaignResult = runArtifact(
        property = property,
        mode = mode,
        configuration = configuration,
        validationReserveMillis = validationReserveMillis,
        pbtAllocationMillis = pbtAllocationMillis,
        shrinkWitness = shrinkWitness,
        completedInputLimit = completedInputLimit,
        maxCoveredPaths = maxCoveredPaths,
        preferCoverage = preferCoverage,
        confirmDuringSearch = confirmDuringSearch,
    ).result

    private fun campaignTimeoutMillis(
        configuration: PropertyRunConfiguration,
        externalDeadlineEpochMillis: Long?,
        publicationReserveMillis: Long,
    ): Long {
        if (externalDeadlineEpochMillis == null) return configuration.timeoutMillis

        val remaining = Duration.between(Instant.now(), Instant.ofEpochMilli(externalDeadlineEpochMillis))
            .minusMillis(publicationReserveMillis)
        if (remaining.isNegative || remaining.isZero) return 0

        return minOf(remaining, Duration.ofMillis(configuration.timeoutMillis)).toMillis()
    }

    private fun validateControls(
        mode: PropertyCampaignMode,
        configuration: PropertyRunConfiguration,
        validationReserveMillis: Long,
        pbtAllocationMillis: Long?,
    ) {
        require(validationReserveMillis > 0) { "Validation reserve must be positive" }
        val guided = mode == PropertyCampaignMode.COVERAGE_FEEDBACK
        require(!guided || pbtAllocationMillis != null) { "Coverage feedback requires an explicit PBT allocation" }
        require(pbtAllocationMillis == null || pbtAllocationMillis in 1 until configuration.timeoutMillis) {
            "PBT allocation must be positive and smaller than the total campaign timeout"
        }
        require(pbtAllocationMillis == null || mode == PropertyCampaignMode.SEQUENTIAL || guided) {
            "PBT allocation requires a two-phase campaign"
        }
    }

    private fun evidenceConfiguration(
        configuration: PropertyRunConfiguration,
        sources: List<PropertyObservationSource>,
        guided: Boolean,
        captureNative: Boolean,
        preferCoverage: Boolean,
    ): PropertyRunConfiguration {
        if (!guided && !captureNative) return configuration

        val request = configuration.coverageRequest ?: PropertyCoverageRequest()
        return configuration.copy(
            coverageRequest = request.copy(admittedOnly = true),
            observationRequest = if (guided) {
                val observation = configuration.observationRequest
                when {
                    observation != null -> observation.copy(preferCoverage = preferCoverage)
                    preferCoverage -> PropertyObservationRequest(
                        points = emptyList(),
                        sources = sources,
                        maxArrayElements = FastCheckBackend.MAX_OBSERVED_ARRAY_ELEMENTS,
                        preferCoverage = true,
                    )
                    else -> PropertyObservationRequest(points = emptyList(), sources = sources)
                }
            } else {
                configuration.observationRequest
            },
        )
    }

    private fun generate(
        property: PropertyDefinition,
        backend: FastCheckBackend,
        configuration: PropertyRunConfiguration,
        deadline: WitnessReplayDeadline,
        pbtAllocationMillis: Long?,
    ): Result<PropertyRunResult> {
        val allocation = pbtAllocationMillis?.coerceAtMost(deadline.remainingMillis())
        val generationDeadline = allocation?.takeIf { it > 0 }
            ?.let { WitnessReplayDeadline(timeoutMillis = it) } ?: deadline
        val generationConfiguration = configuration.copy(
            timeoutMillis = allocation?.coerceAtLeast(1) ?: configuration.timeoutMillis,
        )

        return try {
            Result.success(backend.run(property, generationConfiguration, generationDeadline))
        } catch (error: PbtBackendException) {
            val phaseExpired = allocation != null && error.kind == BackendErrorKind.TIMEOUT
            if (!phaseExpired) throw error

            Result.failure(error)
        }
    }

    private fun captureMetadata(property: PropertyDefinition, root: Path): PropertyCampaignMetadata {
        val explicitTsconfig = tsconfig?.toRealPath()
        val configuration = explicitTsconfig?.let { path ->
            PropertyCampaignTsconfig(path = path.toString(), sha256 = campaignSourceSha256(path))
        }

        return PropertyCampaignMetadata(
            sourceRoot = root.toString(),
            requestedNodeCommand = nodeExecutable,
            sources = captureSources(property = property, root = root),
            explicitConcreteTsconfig = configuration,
        )
    }

    private fun coverageCollectionTimedOut(result: PropertyRunResult): Boolean =
        result.coverage?.diagnostics?.any { diagnostic ->
            diagnostic.code == FastCheckDiagnosticCode.COVERAGE_COLLECTION_TIMEOUT
        } == true

    private fun loadScene(root: Path, timeoutMillis: Long): EtsScene {
        val directory = generateEtsIR(
            keepPartialOutputOnFailure = false,
            projectPath = root,
            isProject = true,
            loadEntrypoints = false,
            useArkAnalyzerTypeInference = 1,
            timeout = timeoutMillis.milliseconds,
            provider = EtsIrProvider.TS_FRONTEND,
        )

        try {
            return loadEtsProjectFromIR(projectFilesPath = directory, sdkFilesPath = null)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun search(
        property: PropertyDefinition,
        root: Path,
        deadline: WitnessReplayDeadline,
        validationReserveMillis: Long,
        feedback: UsvmCoverageFeedback?,
        completedInputLimit: Int,
        onCompletedInput: ((UsvmCompletedInput) -> Unit)?,
    ): UsvmPropertySearchResult? {
        if (deadline.remainingMillis() <= validationReserveMillis) return null

        val scene = loadScene(root, timeoutMillis = deadline.remainingMillis() - validationReserveMillis)
        if (deadline.remainingMillis() <= validationReserveMillis) return null

        val manifest = property.toManifest()
        val mapping = PropertyEtsMapper(scene = scene, sourceRoots = listOf(root)).map(manifest)
        val budgetMillis = deadline.remainingMillis() - validationReserveMillis
        if (budgetMillis <= 0) return null

        val searchTimeout = minOf(machineOptions.timeout, budgetMillis.milliseconds)
        return UsvmPropertySearcher(
            scene = scene,
            machineOptions = machineOptions.copy(timeout = searchTimeout, stopOnCoverage = 0),
        ).search(
            manifest = manifest,
            mapping = mapping,
            concreteCapability = ProjectionCapability(level = ProjectionLevel.EXACT),
            deadlineReached = { deadline.remainingMillis() <= validationReserveMillis },
            coverageFeedback = feedback,
            completedInputLimit = completedInputLimit,
            onCompletedInput = onCompletedInput,
        )
    }

    private fun confirm(
        backend: FastCheckBackend,
        property: PropertyDefinition,
        symbolic: UsvmPropertySearchResult,
        sources: List<PropertyObservationSource>,
        configuration: PropertyRunConfiguration,
        deadline: WitnessReplayDeadline,
        validationReserveMillis: Long,
        shrinkWitness: Boolean,
    ): WitnessEvidenceDelta {
        val candidate = symbolic.captureWitness(property = property, sources = sources)
        val replayConfiguration = WitnessReplayConfiguration(
            timeoutMillis = configuration.timeoutMillis,
            validationReserveMillis = validationReserveMillis,
            coverageRequest = configuration.coverageRequest,
            shrink = shrinkWitness,
        )
        return if (property.assertions.isEmpty()) {
            backend.confirmWitness(property, candidate, replayConfiguration, deadline)
        } else {
            backend.confirmOriginalWitness(property, candidate, replayConfiguration, deadline)
        }
    }

    private fun captureSources(property: PropertyDefinition, root: Path): List<PropertyObservationSource> {
        val modules = listOfNotNull(property.predicate.module, property.precondition?.module).distinct()

        return modules.map { module ->
            val path = root.resolve(module).toRealPath()
            require(path.startsWith(root)) { "Property module escapes its source root: $module" }

            PropertyObservationSource(module = module, sha256 = campaignSourceSha256(path))
        }
    }

    companion object {
        const val DEFAULT_VALIDATION_RESERVE_MILLIS = 5_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

/** Share the campaign deadline with the original oracle before USVM retires its violation target. */
private class OnlineConfirmation(
    private val confirm: (UsvmPropertySearchResult) -> WitnessEvidenceDelta,
) {
    private data class Accepted(val target: UsvmPropertyViolationTarget, val evidence: WitnessEvidenceDelta)

    private var accepted: Accepted? = null
    var timedOut = false
        private set
    var diagnostic: String? = null
        private set

    fun verify(candidate: UsvmPropertySearchResult): Boolean {
        check(accepted == null)
        val evidence = confirm(candidate)
        val native = evidence.originalReplay

        val matched = native?.targetMatched == true && native.admission == WitnessAdmission.ADMITTED &&
            native.outcome == evidence.candidate.target.expectedOutcome && native.diagnostic == null
        val confirmed = evidence.status == WitnessReplayStatus.CONFIRMED_PROPERTY_VIOLATION &&
            evidence.candidate.inputs == candidate.inputs && evidence.diagnostic == null && matched

        if (confirmed) {
            val target = checkNotNull(candidate.target)
            accepted = Accepted(target = target, evidence = evidence)
            diagnostic = null
            return true
        }

        val issue = evidence.diagnostic ?: native?.diagnostic ?: evidence.status.name
        diagnostic = "Native confirmation rejected a symbolic candidate: $issue"
        val expired = evidence.status == WitnessReplayStatus.TIMEOUT ||
            issue == FastCheckDiagnosticCode.BACKEND_PROCESS_TIMEOUT
        if (expired) timedOut = true

        return false
    }

    fun confirmationFor(result: UsvmPropertySearchResult): WitnessEvidenceDelta? {
        val verified = accepted ?: return null

        // An incomplete earlier path can affect the overall verdict without changing this witness.
        check(result.target == verified.target && result.inputs == verified.evidence.candidate.inputs)
        return verified.evidence
    }
}

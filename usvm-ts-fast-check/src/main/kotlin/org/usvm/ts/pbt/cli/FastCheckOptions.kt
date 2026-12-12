package org.usvm.ts.pbt.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.path
import org.usvm.ts.pbt.FastCheckDiagnosticCode
import org.usvm.ts.pbt.backend.CoverageScope
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.campaign.PropertyCampaignMode
import org.usvm.ts.pbt.model.PropertyId
import java.nio.file.Path

internal sealed interface CliParseResult {
    data class Success(val options: CliOptions) : CliParseResult

    data class Help(val text: String) : CliParseResult
}

internal data class CliOptions(
    val sourceRoots: List<Path>,
    val registryIds: List<String>,
    val propertyId: PropertyId?,
    val seed: Int?,
    val replayPath: String?,
    val numRuns: Int,
    val timeoutMillis: Long,
    val examplesFile: Path?,
    val coverageRequest: PropertyCoverageRequest?,
    val mode: PropertyCampaignMode?,
    val artifactFile: Path?,
    val validationReserveMillis: Long?,
    val pbtAllocationMillis: Long? = null,
    val shrinkWitness: Boolean = true,
    val completedInputLimit: Int = 0,
    val prioritizeNativeReplay: Boolean = false,
    val maxDeferredNativeReplays: Int? = null,
    val skipKnownPbtInputs: Boolean = false,
)

internal class CliUsageException(
    val code: String,
    message: String,
    val path: String? = null,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

internal fun parseCliOptions(args: Array<String>): CliParseResult {
    val parser = FastCheckOptionsParser()

    return try {
        parser.parse(args)

        CliParseResult.Success(parser.options)
    } catch (help: PrintHelpMessage) {
        CliParseResult.Help(parser.getFormattedHelp(help).orEmpty())
    } catch (error: CliktError) {
        throw CliUsageException(
            code = FastCheckDiagnosticCode.CLI_ARGUMENT_INVALID,
            message = error.message ?: "Invalid command line arguments",
            cause = error,
        )
    }
}

private class FastCheckOptionsParser : CliktCommand(name = "usvm-ts-fast-check") {
    private val sourceRoots by option(
        "--source-root",
        help = "TypeScript source root; repeat for multiple roots",
    ).path().multiple()

    private val registryIds by option(
        "--registry",
        help = "Property registry ID; defaults to all registries",
    ).multiple()

    private val propertyIdText by option(
        "--property",
        help = "Property ID; defaults to every selected property",
    )

    private val seed by option(
        "--seed",
        help = "Signed fast-check seed",
    ).int()

    private val replayPath by option(
        "--path",
        help = "Replay path returned by an earlier failure",
    )

    private val numRuns by option(
        "--num-runs",
        help = "Number of successful runs",
    ).int().default(PropertyRunConfiguration.DEFAULT_NUM_RUNS)

    private val timeoutMillis by option(
        "--timeout-ms",
        help = "Property or total campaign timeout in milliseconds",
    ).long().default(PropertyRunConfiguration.DEFAULT_TIMEOUT_MILLIS)

    private val examplesFile by option(
        "--examples",
        help = "JSON file with positional tagged examples",
    ).path()

    private val mode by option(
        "--mode",
        help = "Run one original-property campaign with FastCheck/USVM",
    ).choice(PropertyCampaignMode.entries.associateBy { it.name })

    private val artifactFile by option(
        "--artifact",
        help = "Write the campaign artifact JSON; requires --mode and one property/source root",
    ).path()

    private val validationReserveMillis by option(
        "--validation-reserve-ms",
        help = "Reserve within the total campaign timeout for native confirmation and reduction; requires --mode",
    ).long()

    private val pbtAllocationMillis by option(
        "--pbt-allocation-ms",
        help = "PBT allocation within a two-phase campaign; required for COVERAGE_FEEDBACK",
    ).long()

    private val completedInputLimit by option(
        "--completed-input-limit",
        help = "Maximum completed symbolic inputs to verify natively; defaults to disabled",
    ).int().default(0)

    private val prioritizeNativeReplay by option(
        "--prioritize-native-replay",
        help = "Prioritize native confirmation and live goals in COVERAGE_FEEDBACK with a positive capture limit",
    ).flag()

    private val skipKnownPbtInputs by option(
        "--skip-known-pbt-inputs",
        help = "Skip deferred passing inputs already admitted by PBT. Requires --prioritize-native-replay",
    ).flag()

    private val maxDeferredNativeReplays by option(
        "--max-deferred-native-replays",
        help = "Limit new passing-input checks after search (zero allowed). Requires --prioritize-native-replay",
    ).int()

    private val noShrinking by option(
        "--no-shrinking",
        help = "Disable native candidate reduction; requires --mode",
    ).flag()

    private val coverageEnabled by option(
        "--coverage",
        help = "Collect source-mapped coverage for every property run",
    ).flag()

    private val coverageScopes by option(
        "--coverage-scope",
        help = "Coverage scope; repeat for multiple scopes",
    ).multiple()

    private val coverageIncludePatterns by option(
        "--coverage-include",
        help = "Include glob over remapped source paths; repeat for multiple patterns",
    ).multiple()

    private val coverageExcludePatterns by option(
        "--coverage-exclude",
        help = "Exclude glob over remapped source paths; repeat for multiple patterns",
    ).multiple()

    lateinit var options: CliOptions
        private set

    override fun run() {
        requireSourceRoots()
        requirePositiveRunControls()
        requireCoverageFlag()
        requireCampaignControls()

        options = CliOptions(
            sourceRoots = sourceRoots,
            registryIds = registryIds,
            propertyId = propertyIdText?.let(::parsePropertyId),
            seed = seed,
            replayPath = replayPath,
            numRuns = numRuns,
            timeoutMillis = timeoutMillis,
            examplesFile = examplesFile,
            coverageRequest = buildCoverageRequest(),
            mode = mode,
            artifactFile = artifactFile,
            validationReserveMillis = validationReserveMillis,
            pbtAllocationMillis = pbtAllocationMillis,
            shrinkWitness = !noShrinking,
            completedInputLimit = completedInputLimit,
            prioritizeNativeReplay = prioritizeNativeReplay,
            maxDeferredNativeReplays = maxDeferredNativeReplays,
            skipKnownPbtInputs = skipKnownPbtInputs,
        )
    }

    private fun requireSourceRoots() {
        if (sourceRoots.isEmpty()) {
            throw CliUsageException(
                code = FastCheckDiagnosticCode.CLI_SOURCE_ROOT_REQUIRED,
                message = "At least one --source-root is required",
                path = "sourceRoot",
            )
        }
    }

    private fun requirePositiveRunControls() {
        if (numRuns <= 0) {
            throw CliUsageException(
                code = FastCheckDiagnosticCode.CLI_NUM_RUNS_INVALID,
                message = "--num-runs must be positive",
                path = "numRuns",
            )
        }

        if (timeoutMillis !in 1..PropertyRunConfiguration.MAX_TIMEOUT_MILLIS) {
            throw CliUsageException(
                code = FastCheckDiagnosticCode.CLI_TIMEOUT_INVALID,
                message = "--timeout-ms must be in 1..${PropertyRunConfiguration.MAX_TIMEOUT_MILLIS}",
                path = "timeoutMillis",
            )
        }
    }

    private fun requireCampaignControls() {
        val hasCampaignDetails = artifactFile != null || validationReserveMillis != null ||
            pbtAllocationMillis != null || noShrinking || completedInputLimit != 0 ||
            prioritizeNativeReplay || maxDeferredNativeReplays != null || skipKnownPbtInputs
        val reserve = validationReserveMillis
        val allocation = pbtAllocationMillis
        val twoPhase = mode == PropertyCampaignMode.SEQUENTIAL || mode == PropertyCampaignMode.COVERAGE_FEEDBACK
        val invalidAllocation = allocation != null && (!twoPhase || allocation !in 1 until timeoutMillis)
        val missingAllocation = mode == PropertyCampaignMode.COVERAGE_FEEDBACK && allocation == null
        val invalidPriority = mode != PropertyCampaignMode.COVERAGE_FEEDBACK || completedInputLimit <= 0
        val maximum = maxDeferredNativeReplays
        val error = when {
            mode == null && hasCampaignDetails -> CliUsageException(
                code = FastCheckDiagnosticCode.CLI_CAMPAIGN_MODE_REQUIRED,
                message = "Campaign artifact and allocation controls require --mode",
                path = "mode",
            )
            mode != null && artifactFile == null -> CliUsageException(
                code = FastCheckDiagnosticCode.CLI_CAMPAIGN_ARTIFACT_REQUIRED,
                message = "--mode requires --artifact",
                path = "artifact",
            )
            mode != null && sourceRoots.size != 1 -> CliUsageException(
                code = FastCheckDiagnosticCode.CLI_CAMPAIGN_SOURCE_ROOT_INVALID,
                message = "A campaign requires exactly one --source-root",
                path = "sourceRoot",
            )
            completedInputLimit < 0 || (completedInputLimit > 0 && mode == PropertyCampaignMode.PBT_ONLY) ->
                CliUsageException(
                    code = FastCheckDiagnosticCode.CLI_ARGUMENT_INVALID,
                    message = "--completed-input-limit must be non-negative and requires a symbolic campaign mode",
                    path = "completedInputLimit",
                )
            prioritizeNativeReplay && invalidPriority -> CliUsageException(
                code = FastCheckDiagnosticCode.CLI_ARGUMENT_INVALID,
                message = "--prioritize-native-replay requires COVERAGE_FEEDBACK and positive --completed-input-limit",
                path = "prioritizeNativeReplay",
            )
            skipKnownPbtInputs && !prioritizeNativeReplay -> CliUsageException(
                code = FastCheckDiagnosticCode.CLI_ARGUMENT_INVALID,
                message = "--skip-known-pbt-inputs requires --prioritize-native-replay",
                path = "skipKnownPbtInputs",
            )
            maximum != null && (!prioritizeNativeReplay || maximum < 0) -> CliUsageException(
                code = FastCheckDiagnosticCode.CLI_ARGUMENT_INVALID,
                message = "--max-deferred-native-replays must be non-negative and requires --prioritize-native-replay",
                path = "maxDeferredNativeReplays",
            )
            invalidAllocation || missingAllocation -> CliUsageException(
                code = FastCheckDiagnosticCode.CLI_ARGUMENT_INVALID,
                message = "COVERAGE_FEEDBACK requires --pbt-allocation-ms between 1 and the total timeout; " +
                    "an explicit allocation is supported only by two-phase modes",
                path = "pbtAllocationMillis",
            )
            reserve != null && reserve <= 0 -> CliUsageException(
                code = FastCheckDiagnosticCode.CLI_CAMPAIGN_RESERVE_INVALID,
                message = "--validation-reserve-ms must be positive",
                path = "validationReserveMillis",
            )

            else -> null
        }

        if (error != null) throw error
    }

    private fun requireCoverageFlag() {
        val hasCoverageDetails = coverageScopes.isNotEmpty() ||
            coverageIncludePatterns.isNotEmpty() ||
            coverageExcludePatterns.isNotEmpty()
        if (!coverageEnabled && hasCoverageDetails) {
            throw CliUsageException(
                code = FastCheckDiagnosticCode.CLI_COVERAGE_REQUIRED,
                message = "Coverage scope and path rules require --coverage",
                path = "coverage",
            )
        }
    }

    private fun buildCoverageRequest(): PropertyCoverageRequest? {
        if (!coverageEnabled) return null

        val scopes = coverageScopes
            .mapTo(hashSetOf(), ::parseCoverageScope)
            .ifEmpty { setOf(CoverageScope.SOURCE_UNDER_TEST) }

        return PropertyCoverageRequest(
            scopes = scopes,
            includePatterns = coverageIncludePatterns,
            excludePatterns = coverageExcludePatterns,
        )
    }
}

private fun parseCoverageScope(value: String): CoverageScope = when (value) {
    "source-under-test" -> CoverageScope.SOURCE_UNDER_TEST
    "property-entry-points" -> CoverageScope.PROPERTY_ENTRY_POINTS
    "generated-backend-wrappers" -> CoverageScope.GENERATED_BACKEND_WRAPPERS
    "dependencies" -> CoverageScope.DEPENDENCIES
    else -> throw CliUsageException(
        code = FastCheckDiagnosticCode.CLI_COVERAGE_SCOPE_INVALID,
        message = "Unknown coverage scope $value",
        path = "coverageScope",
    )
}

private fun parsePropertyId(value: String): PropertyId = try {
    PropertyId(value)
} catch (error: IllegalArgumentException) {
    throw CliUsageException(
        code = FastCheckDiagnosticCode.CLI_PROPERTY_INVALID,
        message = error.message.orEmpty(),
        path = "property",
        cause = error,
    )
}

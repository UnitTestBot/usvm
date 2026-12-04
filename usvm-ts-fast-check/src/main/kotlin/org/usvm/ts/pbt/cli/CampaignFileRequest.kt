package org.usvm.ts.pbt.cli

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import org.usvm.SolverType
import org.usvm.UMachineOptions
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.campaign.PropertyCampaignMode
import org.usvm.ts.pbt.campaign.PropertyCampaignRunner
import org.usvm.ts.pbt.campaign.PropertyRelationGuidance
import org.usvm.ts.pbt.inference.ScalarObservationPair
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.encodeToUtf8SafeString
import org.usvm.ts.pbt.observation.ObservationPointKind
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** One frozen experiment cell using the public campaign, with no service-loaded registry. */
@Serializable
internal data class CampaignFileRequest(
    val sourceRoot: String,
    val property: PropertyDefinition,
    val mode: PropertyCampaignMode,
    val configuration: PropertyRunConfiguration,
    val pbtAllocationMillis: Long? = null,
    val validationReserveMillis: Long = PropertyCampaignRunner.DEFAULT_VALIDATION_RESERVE_MILLIS,
    val completedInputLimit: Int = 0,
    val shrinkWitness: Boolean = false,
    val nodeExecutable: String = "node",
    val entryRelationGuidance: EntryRelationGuidanceRequest? = null,
)

/** Selects adapter-captured original inputs. Compiler-owned locals require the typed campaign API. */
@Serializable
internal data class EntryRelationGuidanceRequest(
    val pairs: List<ScalarObservationPair>,
    val allowUnknownRelevance: Boolean = false,
    val maxCandidates: Int = 16,
    val maxRelationMillis: Long = 5_000,
    val originalReserveMillis: Long = 5_000,
) {
    fun toGuidance(request: CampaignFileRequest): PropertyRelationGuidance {
        val property = request.property
        val points = pairs.flatMap { listOf(it.left, it.right) }.distinct()
        val validEntryPoints = points.all { point ->
            point.kind == ObservationPointKind.ENTRY_ARGUMENT && point.compilerLocal == null &&
                point.inputIndex in property.inputs.indices && point.source.module == property.predicate.module &&
                point.callSite.module == property.predicate.module
        }
        require(validEntryPoints) { "Relation guidance accepts only original predicate entry arguments" }

        val validPairs = pairs.all { pair ->
            pair.left.inputIndex != pair.right.inputIndex && pair.left.assertionId == pair.right.assertionId &&
                pair.left.operandId != pair.right.operandId
        }
        require(validPairs) { "Each relation pair must select distinct inputs and operands of one assertion" }
        require(points.distinctBy { point -> point.id }.size == points.size) {
            "Entry relation observation IDs must be unique"
        }

        val declaredPoints = points.all { point ->
            val assertion = property.assertions.singleOrNull { it.id == point.assertionId }
            val operand = assertion?.operands?.singleOrNull { it.id == point.operandId }
            assertion?.testedCall == point.callSite && operand?.source == point.source
        }
        require(declaredPoints) { "Entry relation points must match declared assertion operands and call sites" }

        val configuredPoints = request.configuration.observationRequest?.points
        val matchesSelection = configuredPoints == null ||
            configuredPoints.size == points.size && configuredPoints.toSet() == points.toSet()
        require(matchesSelection) { "Observation request must capture the selected entry relation points" }

        return PropertyRelationGuidance(
            pairs = pairs,
            allowUnknownRelevance = allowUnknownRelevance,
            maxCandidates = maxCandidates,
            maxRelationMillis = maxRelationMillis,
            originalReserveMillis = originalReserveMillis,
        )
    }
}

internal fun runCampaignFile(
    args: Array<String>,
    output: Appendable = System.out,
    errors: Appendable = System.err,
): Int = try {
    require(args.size == 2) { "campaign-file requires a request JSON and an artifact destination" }
    val requestFile = Path.of(args[0]).toRealPath()
    val request = PropertyManifestJson.json.decodeFromString<CampaignFileRequest>(Files.readString(requestFile))
    val root = requestFile.parent.resolve(request.sourceRoot).normalize().toRealPath()
    val artifact = PropertyCampaignRunner(
        sourceRoot = root,
        nodeExecutable = request.nodeExecutable,
        machineOptions = UMachineOptions(
            solverType = SolverType.YICES,
            randomSeed = request.configuration.seed?.toLong() ?: 0,
        ),
    ).runArtifact(
        property = request.property,
        mode = request.mode,
        configuration = request.configuration,
        validationReserveMillis = request.validationReserveMillis,
        pbtAllocationMillis = request.pbtAllocationMillis,
        shrinkWitness = request.shrinkWitness,
        completedInputLimit = request.completedInputLimit,
        relationGuidance = request.entryRelationGuidance?.toGuidance(request),
    )

    val json = PropertyManifestJson.json.encodeToUtf8SafeString(artifact)
    output.appendLine(json)
    Files.writeString(Path.of(args[1]), json)

    campaignExitCode(artifact.result)
} catch (error: IllegalArgumentException) {
    errors.appendLine(error.message)
    2
} catch (error: IOException) {
    errors.appendLine(error.message)
    2
}

package org.usvm.ts.pbt.campaign

import org.usvm.ts.pbt.backend.PropertyCoverageIdentity
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunResult
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.backend.witnessManifestSha256
import org.usvm.ts.pbt.coverage.captureCoverageIdentity
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import org.usvm.ts.pbt.manifest.toManifest
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.encodeToUtf8SafeString
import org.usvm.ts.pbt.observation.ObservationAdmission
import org.usvm.ts.pbt.observation.ObservationOrigin
import org.usvm.ts.pbt.observation.ObservationOutcome
import org.usvm.ts.pbt.observation.ObservationPhase
import org.usvm.ts.pbt.observation.ObservationValueStatus
import org.usvm.ts.pbt.observation.PropertyInvocationObservation
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Path

/** Scheduling evidence only. A PBT observation cannot replace a repeatable native receipt. */
internal class KnownPbtInputs(
    val identity: PropertyCoverageIdentity,
    private val records: List<PropertyInvocationObservation>,
) {
    /** Retain only matching queue keys. A second, contradictory observation vetoes the skip. */
    fun matches(candidates: List<List<JsConcreteValue>>): Map<String, Int> {
        if (candidates.isEmpty()) return emptyMap()

        // Filter structurally before serializing. A wide capture can dwarf the symbolic queue.
        val values = candidates.toHashSet()
        val keys = candidates.mapTo(hashSetOf(), ::nativeInputKey)
        val matches = mutableMapOf<String, Int>()
        val ambiguous = mutableSetOf<String>()
        for ((index, record) in records.withIndex()) {
            val tuple = record.input.value as? JsConcreteValue.Array ?: continue
            if (tuple.elements !in values) continue

            val key = nativeInputKey(tuple.elements)
            if (key !in keys) continue

            val original = record.origin == ObservationOrigin.FAST_CHECK && record.parentInvocationId == null
            val generated = record.phase == ObservationPhase.GENERATION || record.phase == ObservationPhase.EXPLICIT
            val exact = record.input.status == ObservationValueStatus.CAPTURED && record.input.reason == null
            val passed = record.admission == ObservationAdmission.ADMITTED && record.outcome == ObservationOutcome.HOLDS
            if (original && generated && exact && passed) {
                matches.putIfAbsent(key, index)
            } else {
                ambiguous += key
            }
        }

        matches.keys.removeAll(ambiguous)
        return matches
    }

    /** Recheck after search and after any intervening Node work. Archive readers do not touch the filesystem. */
    fun isFresh(property: PropertyDefinition, root: Path): Boolean = try {
        captureCoverageIdentity(property.toManifest(), listOf(root)) == identity
    } catch (_: IOException) {
        false
    } catch (_: UncheckedIOException) {
        false
    }
}

internal fun PropertyRunResult.knownPbtInputs(
    property: PropertyDefinition,
    configuration: PropertyRunConfiguration,
    metadata: PropertyCampaignMetadata?,
): KnownPbtInputs? {
    if (propertyId != property.id || status != PropertyRunStatus.SUCCESS || metadata == null) return null

    val artifact = coverage ?: return null
    val identity = artifact.identity ?: return null
    val provenance = artifact.provenance
    val stale = artifact.diagnostics.any { it.code == "coverage.source.stale" }
    val exact = provenance.request.admittedOnly && provenance.request == configuration.coverageRequest &&
        provenance.sourceRoots == listOf(metadata.sourceRoot) &&
        identity.manifestSha256 == property.witnessManifestSha256()
    val counted = numRuns > 0 && artifact.admittedInvocations == numRuns
    if (stale || !exact || !counted) return null

    val observed = observations ?: return null
    val sources = observed.verifiedSources
    if (sources != configuration.observationRequest?.sources || !sources.containsAll(metadata.sources)) return null

    val selected = listOfNotNull(property.predicate.module, property.precondition?.module).toSet()
    val declared = metadata.sources.map { it.module }.toSet()
    if (declared != selected) return null

    val root = Path.of(metadata.sourceRoot)
    val pinned = sources.isNotEmpty() && sources.all { source ->
        val path = root.resolve(source.module).normalize()
        path.startsWith(root) && identity.sourceSha256[path.toString()] == source.sha256
    }
    if (!pinned) return null

    return KnownPbtInputs(identity, observed.invocations)
}

/** Use transport order and binary64 bits, including the sign of zero. Map equality ignores key order. */
internal fun nativeInputKey(inputs: List<JsConcreteValue>): String =
    PropertyManifestJson.json.encodeToUtf8SafeString(inputs)

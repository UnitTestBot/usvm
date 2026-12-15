package org.usvm.ts.calls

import kotlinx.serialization.decodeFromString
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsFileSignature
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.SolverType
import org.usvm.UMachineOptions
import org.usvm.api.TsParametersState
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.fastcheck.FastCheckBackend
import org.usvm.ts.pbt.fastcheck.FastCheckRuntime
import org.usvm.ts.pbt.model.BooleanDomain
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.util.TsTestResolver
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CallsConcreteHeapTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `concrete graph roundtrip preserves aliases cycles prototypes and own undefined`() {
        val fields = linkedMapOf<String, TsTestValue>()
        val receiver = TsTestValue.TsClass(name = "Object", properties = fields)
        val shared = TsTestValue.TsArray(listOf(TsTestValue.TsString("\uD800")))
        fields["self"] = receiver
        fields["items"] = shared
        fields["present"] = TsTestValue.TsUndefined
        fields["negativeZero"] = TsTestValue.TsNumber.TsDouble(-0.0)
        fields["nan"] = TsTestValue.TsNumber.TsDouble(Double.NaN)
        val signature = EtsClassSignature(
            name = "Object",
            file = EtsFileSignature(projectName = "fixture", fileName = "Target.ts"),
        )
        val prototypes = IdentityHashMap<TsTestValue.TsClass, CallsConcretePrototype>()
        prototypes[receiver] = CallsConcretePrototype(signature = signature, ordinaryObject = false)
        val state = TsParametersState(
            thisInstance = receiver,
            parameters = listOf(shared, receiver),
            globals = emptyMap(),
        )

        val encoded = encodeCallsArtifact(concreteCallsInputHeap(inputs = state, prototypes = prototypes))
        val restored = CallsExperimentJson.json.decodeFromString<CallsConcreteHeap>(encoded)
        Files.writeString(directory.resolve("environment.json"), encoded)

        assertEquals(2, restored.objects.size)
        assertEquals(restored.receiver, restored.arguments[1])
        assertEquals(signature.toString(), restored.objects.first().classSignature)
        replayGraph()
    }

    @Test
    fun `project class Object retains its source qualified prototype`() {
        val source = directory.resolve("Target.ts")
        Files.writeString(
            source,
            "export class Object { value: number = 0; } " +
                "export class Holder { read(value: Object): number { return value.value; } }",
        )
        val file = loadEtsFileAutoConvert(path = source, provider = EtsIrProvider.TS_FRONTEND)
        val scene = EtsScene(projectFiles = listOf(file))
        val owner = scene.projectClasses.single { it.name == "Object" }
        val method = scene.projectClasses.single { it.name == "Holder" }.methods.single { it.name == "read" }
        val state = TsMachine(
            scene = scene,
            options = UMachineOptions(solverType = SolverType.YICES),
            tsOptions = TsOptions(),
        ).use { machine -> machine.analyze(methods = listOf(method)).single() }
        val prototypes = IdentityHashMap<TsTestValue.TsClass, CallsConcretePrototype>()
        val resolver = TsTestResolver(onClassResolved = { value, clazz ->
            prototypes[value] = CallsConcretePrototype(signature = clazz.signature, ordinaryObject = false)
        })

        val inputs = resolver.resolveInputs(method = method, state = state)
        val input = assertIs<TsTestValue.TsClass>(inputs.parameters.single())
        val graph = concreteCallsInputHeap(inputs = inputs, prototypes = prototypes)

        assertEquals(owner.signature, prototypes[input]?.signature)
        assertEquals(owner.signature.toString(), graph.objects.single { it.className == "Object" }.classSignature)
    }

    @Test
    fun `native collections retain cyclic references distinct keys and insertion order`() {
        val entries = mutableListOf<Pair<TsTestValue, TsTestValue>>()
        val values = mutableListOf<TsTestValue>()
        val map = TsTestValue.TsMap(entries = entries)
        val set = TsTestValue.TsSet(values = values)
        val first = TsTestValue.TsArray<TsTestValue>(values = emptyList())
        val second = TsTestValue.TsArray<TsTestValue>(values = emptyList())
        entries += first to set
        entries += second to TsTestValue.TsUndefined
        entries += map to map
        values += second
        values += map
        values += set
        val state = TsParametersState(
            thisInstance = null,
            parameters = listOf(map, set, first, second, map),
            globals = emptyMap(),
        )

        val graph = concreteCallsInputHeap(inputs = state, prototypes = emptyMap())
        val encoded = encodeCallsArtifact(graph)
        val restored = CallsExperimentJson.json.decodeFromString<CallsConcreteHeap>(encoded)
        Files.writeString(directory.resolve("environment.json"), encoded)

        assertEquals(graph, restored)
        assertEquals(4, restored.objects.size)
        replayGraph(
            checks = """
                const [map, set, first, second, alias] = restored.arguments;
                const keys = Array.from(map.keys());
                const values = Array.from(set.values());
                return map instanceof Map && set instanceof Set && first !== second && map === alias &&
                    keys.length === 3 && keys[0] === first && keys[1] === second && keys[2] === map &&
                    map.get(map) === map && map.get(first) === set && map.has(second) &&
                    map.get(second) === undefined && values.length === 3 && values[0] === second &&
                    values[1] === map && values[2] === set;
            """.trimIndent(),
        )
    }

    @Test
    fun `native collection replay rejects missing references ambiguous shapes and duplicate keys`() {
        val graph = CallsConcreteHeap(
            receiver = null,
            arguments = emptyList(),
            objects = listOf(CallsConcreteHeapObject(id = 0, setValues = emptyList())),
        )
        Files.writeString(directory.resolve("environment.json"), encodeCallsArtifact(graph))

        replayGraph(
            checks = """
                const zero = { primitive: 0 };
                const negativeZero = { primitive: -0 };
                const nan = { primitive: NaN };
                const invalid = [
                  { id: 0, setValues: [{ objectId: 1 }] },
                  { id: 0, fields: {}, setValues: [] },
                  { id: 0, setValues: [nan, nan] },
                  { id: 0, mapEntries: [{key: zero, value: nan}, {key: negativeZero, value: nan}] }
                ];
                return restored.objects.get(0) instanceof Set && invalid.every(node => {
                  try {
                    restoreCallsConcreteHeap({objects: [node], arguments: []}, new Map(), x => x);
                    return false;
                  } catch (error) {
                    return error instanceof Error && /Duplicate|Missing|exactly one/.test(error.message);
                  }
                });
            """.trimIndent(),
        )
    }

    private fun replayGraph(checks: String = originalObjectChecks) {
        val decoder = FastCheckRuntime.protocolJsonModule().resolveSibling("js-value.js").toUri().toString()
        val source = """
            import { readFileSync } from 'node:fs';
            import { decodeJsValue } from '$decoder';
            class ObjectTarget {}
            ${callsConcreteHeapRestoreSource()}
            export function checkGraph(_sentinel: boolean): boolean {
              const graph = JSON.parse(readFileSync(new URL('./environment.json', import.meta.url), 'utf8'));
              const prototypes = new Map([[graph.objects[0].classSignature, ObjectTarget.prototype]]);
              const restored = restoreCallsConcreteHeap(graph, prototypes, decodeJsValue);
              $checks
            }
        """.trimIndent()
        Files.writeString(directory.resolve("replay.mts"), source)
        val property = PropertyDefinition(
            id = PropertyId("calls.concrete-heap-roundtrip"),
            inputs = listOf(PropertyInput(name = "sentinel", domain = BooleanDomain)),
            predicate = TypeScriptEntryPoint(module = "replay.mts", exportName = "checkGraph"),
        )

        val result = FastCheckBackend(sourceRoots = listOf(directory)).run(
            property = property,
            configuration = PropertyRunConfiguration(seed = 17, numRuns = 1, timeoutMillis = 20_000),
        )

        assertEquals(PropertyRunStatus.SUCCESS, result.status, result.toString())
    }

    private val originalObjectChecks = """
        const receiver = restored.receiver;
        return Object.getPrototypeOf(receiver) === ObjectTarget.prototype &&
               receiver.self === receiver && receiver.items === restored.arguments[0] &&
               receiver === restored.arguments[1] && Object.hasOwn(receiver, 'present') &&
               receiver.present === undefined && !Object.hasOwn(receiver, 'missing') &&
               receiver.items[0].charCodeAt(0) === 0xD800 &&
               Object.is(receiver.negativeZero, -0) && Number.isNaN(receiver.nan);
    """.trimIndent()
}

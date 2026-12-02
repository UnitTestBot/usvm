package org.usvm.ts.calls

import kotlinx.serialization.Serializable
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.usvm.api.TsParametersState
import org.usvm.api.TsTestValue
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.util.TsResolvedInputMethodCall
import java.util.IdentityHashMap

/** A primitive transport value or a reference into one concrete test's object table. */
@Serializable
internal data class CallsConcreteHeapValue(
    val primitive: JsConcreteValue? = null,
    val objectId: Int? = null,
) {
    init {
        require((primitive == null) != (objectId == null))
        require(primitive !is JsConcreteValue.Array && primitive !is JsConcreteValue.Object)
    }
}

@Serializable
internal data class CallsConcreteHeapObject(
    val id: Int,
    val classSignature: String? = null,
    val classSourceFile: String? = null,
    val className: String? = null,
    val fields: Map<String, CallsConcreteHeapValue>? = null,
    /** Null marks a hole, while an own undefined slot contains a tagged primitive. */
    val elements: List<CallsConcreteHeapValue?>? = null,
) {
    init {
        require((fields == null) != (elements == null))
    }
}

@Serializable
internal enum class CallsConcreteEnvironmentFieldKind { STATIC_FIELD, MODULE_BINDING }

@Serializable
internal data class CallsConcreteEnvironmentField(
    val kind: CallsConcreteEnvironmentFieldKind,
    val ownerSignature: String,
    val sourceFile: String,
    val ownerName: String,
    val name: String,
    val value: CallsConcreteHeapValue,
)

/** Initial reachable input heap only; static/module environment completeness is reported separately. */
@Serializable
internal data class CallsConcreteHeap(
    val receiver: CallsConcreteHeapValue?,
    val arguments: List<CallsConcreteHeapValue>,
    val objects: List<CallsConcreteHeapObject>,
    val environmentFields: List<CallsConcreteEnvironmentField> = emptyList(),
)

/** Value and object identities of a normally returned result, independent of the before-input heap. */
@Serializable
internal data class CallsConcreteReturnedValue(
    val value: CallsConcreteHeapValue,
    val objects: List<CallsConcreteHeapObject>,
)

@Serializable
internal data class CallsConcreteInputMethodCall(
    val receiverObjectId: Int,
    val methodName: String,
    val arguments: List<CallsConcreteHeapValue>,
    val returnedValue: CallsConcreteHeapValue,
)

internal data class CallsConcreteInputs(
    val heap: CallsConcreteHeap,
    val methodCalls: Result<List<CallsConcreteInputMethodCall>>?,
)

internal data class CallsConcretePrototype(val signature: EtsClassSignature, val ordinaryObject: Boolean)

internal fun concreteCallsReturnedValue(
    value: TsTestValue,
    prototypes: Map<TsTestValue.TsClass, CallsConcretePrototype>,
): CallsConcreteReturnedValue {
    val encoder = ConcreteHeapEncoder(prototypes = prototypes)
    val result = encoder.value(value)
    val objects = encoder.objects()
    val ordinaryPrototypes = objects.all { it.classSignature == null }
    require(ordinaryPrototypes) { "Returned values with non-ordinary prototypes do not have a replay value comparison" }
    return CallsConcreteReturnedValue(value = result, objects = objects)
}

internal fun concreteCallsInputHeap(
    inputs: TsParametersState,
    prototypes: Map<TsTestValue.TsClass, CallsConcretePrototype>,
): CallsConcreteHeap = concreteCallsInputs(inputs, prototypes).heap

internal fun concreteCallsInputs(
    inputs: TsParametersState,
    prototypes: Map<TsTestValue.TsClass, CallsConcretePrototype>,
    methodCalls: Result<List<TsResolvedInputMethodCall>>? = null,
): CallsConcreteInputs {
    val encoder = ConcreteHeapEncoder(prototypes = prototypes)
    val receiver = inputs.thisInstance?.let { encoder.value(it) }
    val arguments = inputs.parameters.map { encoder.value(it) }
    // A trace may refer to an existing input object, but may not introduce new object identities.
    val concreteMethods = methodCalls?.mapCatching { calls -> calls.map(encoder::inputMethodCall) }
    val fields = inputs.globals.flatMap { (owner, fields) ->
        fields.map { field ->
            CallsConcreteEnvironmentField(
                kind = if (owner.name == DEFAULT_ARK_CLASS_NAME) {
                    CallsConcreteEnvironmentFieldKind.MODULE_BINDING
                } else {
                    CallsConcreteEnvironmentFieldKind.STATIC_FIELD
                },
                ownerSignature = owner.signature.toString(),
                sourceFile = owner.signature.file.fileName,
                ownerName = owner.name,
                name = field.field.name,
                value = encoder.value(field.value),
            )
        }
    }
    val heap = CallsConcreteHeap(
        receiver = receiver,
        arguments = arguments,
        objects = encoder.objects(),
        environmentFields = fields,
    )
    return CallsConcreteInputs(heap = heap, methodCalls = concreteMethods)
}

private class ConcreteHeapEncoder(private val prototypes: Map<TsTestValue.TsClass, CallsConcretePrototype>) {
    private val identities = IdentityHashMap<TsTestValue, Int>()
    private val objects = mutableListOf<CallsConcreteHeapObject?>()

    fun objects(): List<CallsConcreteHeapObject> = objects.map { checkNotNull(it) }

    fun inputMethodCall(call: TsResolvedInputMethodCall): CallsConcreteInputMethodCall {
        val receiver = checkNotNull(identities[call.receiver]) {
            "An input method receiver is not reachable from the input arguments"
        }
        val node = checkNotNull(objects[receiver])
        val fields = checkNotNull(node.fields) { "An input method receiver is not a plain object" }
        val name = call.methodName
        check(node.classSignature == null && !fields.containsKey(name) && name !in inheritedObjectNames) {
            "Input method '$name' could replace an existing property or project prototype method"
        }

        return CallsConcreteInputMethodCall(
            receiverObjectId = receiver,
            methodName = name,
            arguments = call.arguments.map(::existingInputValue),
            returnedValue = existingInputValue(call.returnedValue),
        )
    }

    private fun existingInputValue(value: TsTestValue): CallsConcreteHeapValue {
        if (value !is TsTestValue.TsClass && value !is TsTestValue.TsArray<*>) return value(value)

        val id = checkNotNull(identities[value]) {
            "An input method call requires an object outside the original input heap"
        }
        return CallsConcreteHeapValue(objectId = id)
    }

    fun value(value: TsTestValue): CallsConcreteHeapValue {
        val primitive = when (value) {
            TsTestValue.TsNull -> JsConcreteValue.Null
            TsTestValue.TsUndefined -> JsConcreteValue.Undefined
            is TsTestValue.TsBoolean -> JsConcreteValue.Boolean(value.value)
            is TsTestValue.TsString -> JsConcreteValue.String(value.value)
            is TsTestValue.TsNumber -> JsConcreteValue.number(value.number)
            is TsTestValue.TsClass, is TsTestValue.TsArray<*> -> null
            else -> error("Unsupported concrete environment value: ${value::class.java.simpleName}")
        }
        if (primitive != null) return CallsConcreteHeapValue(primitive = primitive)

        val previous = identities[value]
        if (previous != null) return CallsConcreteHeapValue(objectId = previous)

        val id = objects.size
        identities[value] = id
        objects += null
        objects[id] = when (value) {
            is TsTestValue.TsArray<*> -> CallsConcreteHeapObject(
                id = id,
                elements = value.values.mapIndexed { index, element ->
                    if (index in value.holeIndices) null else value(element)
                },
            )
            is TsTestValue.TsClass -> objectRecord(id = id, value = value)
            else -> error("Expected an object environment value")
        }
        return CallsConcreteHeapValue(objectId = id)
    }

    private fun objectRecord(id: Int, value: TsTestValue.TsClass): CallsConcreteHeapObject {
        val fields = value.properties.mapValues { (_, field) -> value(field) }
        val prototype = checkNotNull(prototypes[value]) { "Concrete prototype identity is unavailable" }
        if (prototype.ordinaryObject) return CallsConcreteHeapObject(id = id, fields = fields)
        val signature = prototype.signature

        return CallsConcreteHeapObject(
            id = id,
            classSignature = signature.toString(),
            classSourceFile = signature.file.fileName,
            className = signature.name,
            fields = fields,
        )
    }
}

private val inheritedObjectNames = setOf(
    "constructor", "__proto__", "prototype", "hasOwnProperty", "isPrototypeOf", "propertyIsEnumerable", "toString",
    "toLocaleString", "valueOf", "__defineGetter__", "__defineSetter__", "__lookupGetter__", "__lookupSetter__",
)

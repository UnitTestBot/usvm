package org.usvm.api

import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsField
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsStmt

data class TsTest(
    val method: EtsMethod,
    val before: TsParametersState,
    val after: TsParametersState,
    val returnValue: TsTestValue,
    val trace: List<EtsStmt>? = null,
)

data class TsParametersState(
    val thisInstance: TsTestValue?,
    val parameters: List<TsTestValue>,
    val globals: Map<EtsClass, List<GlobalFieldValue>>,
)

data class GlobalFieldValue(val field: EtsField, val value: TsTestValue) // TODO is it right?????

open class TsMethodCoverage

object NoCoverage : TsMethodCoverage()

sealed interface TsTestValue {
    data object TsAny : TsTestValue
    data object TsUnknown : TsTestValue
    data object TsNull : TsTestValue
    data object TsUndefined : TsTestValue

    sealed interface TsException : TsTestValue {
        data object UnknownException : TsException
        data class StringException(val message: String) : TsException
        data class ObjectException(val value: TsTestValue) : TsException
    }

    data class TsBoolean(val value: Boolean) : TsTestValue

    data class TsString(val value: String) : TsTestValue {
        override fun toString(): String {
            return "${this::class.simpleName}(value=\"$value\")"
        }
    }

    data class TsBigInt(val value: String) : TsTestValue

    sealed interface TsNumber : TsTestValue {
        data class TsInteger(val value: Int) : TsNumber

        data class TsDouble(val value: Double) : TsNumber

        val number: Double
            get() = when (this) {
                is TsInteger -> value.toDouble()
                is TsDouble -> value
            }
    }

    data class TsClass(
        val name: String,
        val properties: Map<String, TsTestValue>,
    ) : TsTestValue

    data class TsArray<T : TsTestValue>(
        val values: List<T>,
    ) : TsTestValue

    /** References are shared by identity. A key or value may point back to the collection. */
    class TsMap(val entries: List<Pair<TsTestValue, TsTestValue>>) : TsTestValue

    class TsSet(val values: List<TsTestValue>) : TsTestValue
}

package org.usvm.machine.lifecycle

import org.jacodb.ets.model.BasicBlock
import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsBlockCfg
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassImpl
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsDefineDataPropertyStmt
import org.jacodb.ets.model.EtsEntity
import org.jacodb.ets.model.EtsFieldImpl
import org.jacodb.ets.model.EtsFieldSignature
import org.jacodb.ets.model.EtsIfStmt
import org.jacodb.ets.model.EtsInstanceCallExpr
import org.jacodb.ets.model.EtsLValue
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsMethodImpl
import org.jacodb.ets.model.EtsMethodParameter
import org.jacodb.ets.model.EtsMethodSignature
import org.jacodb.ets.model.EtsModifier
import org.jacodb.ets.model.EtsModifiers
import org.jacodb.ets.model.EtsNewExpr
import org.jacodb.ets.model.EtsParameterRef
import org.jacodb.ets.model.EtsReturnStmt
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.model.EtsStmtLocation
import org.jacodb.ets.model.EtsStringConstant
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUnknownType

internal class TsLifecycleMethodBuilder(
    val owner: EtsClassSignature,
    private val name: String,
) {
    private val parameters = mutableListOf<EtsMethodParameter>()
    private val locals = mutableListOf<EtsLocal>()
    private val statements = mutableListOf<(EtsStmtLocation) -> EtsStmt>()
    private val callbacks = mutableListOf<EtsMethodImpl>()
    private val objectClasses = mutableListOf<EtsClass>()
    private var callableGuard: Int? = null

    val structuralClasses: List<EtsClass>
        get() = objectClasses

    fun newLocal(type: EtsType): EtsLocal = EtsLocal(name = "%${locals.size}", type = type).also(locals::add)

    fun assign(target: EtsLValue, value: EtsEntity) {
        statements += { location -> EtsAssignStmt(location = location, lhv = target, rhv = value) }
    }

    fun argument(type: EtsType): EtsLocal {
        val index = parameters.size
        parameters += EtsMethodParameter(index = index, name = "arg$index", type = type)
        val local = newLocal(type)
        assign(target = local, value = EtsParameterRef(index = index, type = type))
        return local
    }

    fun structuralObject(fields: Map<String, EtsType>): EtsLocal {
        val signature = owner.copy(name = "${owner.name}.$name.object${objectClasses.size}")
        val declaration = EtsClassImpl(
            signature = signature,
            fields = fields.map { (name, type) ->
                EtsFieldImpl(signature = EtsFieldSignature(signature, name, type))
            },
            methods = emptyList(),
            category = EtsClassCategory.OBJECT,
        )
        objectClasses += declaration

        val type = EtsClassType(signature)
        val objectLocal = newLocal(type)
        assign(target = objectLocal, value = EtsNewExpr(type))

        for ((name, fieldType) in fields) {
            val value = argument(fieldType)
            val key = EtsStringConstant(name)
            statements += { location -> EtsDefineDataPropertyStmt(location, objectLocal, key, value) }
        }
        return objectLocal
    }

    fun construct(
        constructor: EtsMethod,
        arguments: List<EtsLocal>,
        type: EtsClassType = EtsClassType(constructor.signature.enclosingClass),
    ): EtsLocal {
        val receiver = newLocal(type)
        assign(target = receiver, value = EtsNewExpr(type))
        val call = EtsInstanceCallExpr(
            instance = receiver,
            callee = constructor.signature,
            args = arguments,
            type = type,
        )
        // Source lowering also consumes the constructor result: a constructor can replace the allocated object.
        assign(target = receiver, value = call)
        return receiver
    }

    fun ensureKnownCallable(pointer: EtsLocal) {
        check(callableGuard == null)
        val condition = newLocal(EtsBooleanType)
        assign(target = condition, value = TsLifecycleCallableCheck(pointer))
        statements += { location -> EtsIfStmt(location = location, condition = condition) }
        callableGuard = statements.size
    }

    fun registerCallback(method: EtsMethodImpl) {
        callbacks += method
    }

    fun callbackName(): String = "$name.callback${callbacks.size}"

    fun finish(value: EtsLocal): List<EtsMethod> {
        val signature = EtsMethodSignature(
            enclosingClass = owner,
            name = name,
            parameters = parameters.toList(),
            returnType = EtsUnknownType,
        )
        val method = EtsMethodImpl(
            signature = signature,
            modifiers = EtsModifiers.of(EtsModifier.STATIC),
            isStrictMode = true,
        )
        statements += { location -> EtsReturnStmt(location = location, returnValue = value) }
        val body = statements.mapIndexed { index, statement ->
            statement(EtsStmtLocation(method = method, index = index))
        }

        val guardedAt = callableGuard
        method.body.cfg = if (guardedAt == null) {
            EtsBlockCfg(listOf(BasicBlock(id = 0, statements = body)), successors = mapOf(0 to emptyList()))
        } else {
            val skip = EtsReturnStmt(location = EtsStmtLocation(method = method, index = body.size), returnValue = null)
            val prefix = BasicBlock(id = 0, statements = body.take(guardedAt))
            val continuation = BasicBlock(id = 1, statements = body.drop(guardedAt))
            val skippedCall = BasicBlock(id = 2, statements = listOf(skip))
            val blocks = listOf(prefix, continuation, skippedCall)
            EtsBlockCfg(blocks, successors = mapOf(0 to listOf(1, 2), 1 to emptyList(), 2 to emptyList()))
        }
        method.body.locals = locals.toList()
        return listOf(method) + callbacks
    }
}

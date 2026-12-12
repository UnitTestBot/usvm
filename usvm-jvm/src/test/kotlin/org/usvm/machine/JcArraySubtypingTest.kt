package org.usvm.machine

import org.jacodb.api.jvm.JcType
import org.jacodb.api.jvm.ext.findClass
import org.jacodb.api.jvm.ext.int
import org.jacodb.api.jvm.ext.long
import org.jacodb.api.jvm.ext.objectType
import org.jacodb.api.jvm.ext.toType
import org.junit.jupiter.api.Test
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.samples.casts.CastClass
import org.usvm.samples.casts.CastClassFirstSucc
import org.usvm.samples.casts.CastClassSecondSucc
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class JcArraySubtypingTest : JavaMethodTestRunner() {
    private val types = JcTypeSystem(cp, options.typeOperationsTimeout)

    @Test
    fun `three dimensional arrays are covariant in their reference components`() {
        fun cube(type: JcType) = cp.arrayTypeOf(cp.arrayTypeOf(cp.arrayTypeOf(type)))

        val parent = cube(cp.findClass(CastClass::class.java.name).toType())
        val first = cube(cp.findClass(CastClassFirstSucc::class.java.name).toType())
        val second = cube(cp.findClass(CastClassSecondSucc::class.java.name).toType())

        assertTrue(types.isSupertype(parent, second))
        assertFalse(types.isSupertype(first, second))
        assertFalse(types.isSupertype(second, parent))
    }

    @Test
    fun `primitive arrays are objects but their components cannot widen or box`() {
        val objects = cp.arrayTypeOf(cp.objectType)
        val ints = cp.arrayTypeOf(cp.int)
        val longs = cp.arrayTypeOf(cp.long)
        val matrix = cp.arrayTypeOf(ints)

        assertTrue(types.isSupertype(objects, matrix))
        assertFalse(types.isSupertype(objects, ints))
        assertFalse(types.isSupertype(longs, ints))
    }
}

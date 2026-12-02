package org.usvm.ts.calls

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CallsRequiredIrSourcesTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `check declared source emission for new and cached IR`() {
        val scope = Files.createDirectory(directory.resolve("source"))
        Files.writeString(scope.resolve("Parent.ts"), "export class Parent { result() { return 1; } }")
        val child = "import { Parent } from './Parent'; export class Child extends Parent {}"
        Files.writeString(scope.resolve("Child.ts"), child)
        val frozen = startupIrFiles(scope)
        val oneRoot = """{"files":["Child.ts"]}"""
        val base = CallsClassStartCase(
            classId = "child",
            identity = "fixture@Child",
            projectRevision = "a".repeat(n = 40),
            sourceRoot = scope.toString(),
            sourceFile = "Child.ts",
            className = "Child",
            inputSha256 = frozen,
            frontendConfig = oneRoot,
        )
        Files.writeString(scope.resolve("tsconfig.json"), oneRoot)
        val first = Files.createDirectory(directory.resolve("entry-only"))
        val everything = frozen.keys
        val required = base.copy(requiredIrSources = everything)

        val ir = preparedClassStartupIr(case = base, scope = scope, output = first)

        assertTrue(Files.isRegularFile(ir.resolve("Child.ts.json")))
        assertEquals(startupIrFingerprint(base), startupIrFingerprint(required))
        val cached = Files.createDirectory(directory.resolve("cached"))
        first.resolve("ir-cache").toFile().copyRecursively(cached.resolve("ir-cache").toFile())
        val failure = assertFailsWith<IllegalArgumentException> {
            preparedClassStartupIr(case = required, scope = scope, output = cached)
        }
        assertContains(failure.message.orEmpty(), "Parent.ts")
        assertTrue(Files.isRegularFile(cached.resolve("frontend-identity.json")))

        val bothRoots = """{"files":["Child.ts","Parent.ts"]}"""
        Files.writeString(scope.resolve("tsconfig.json"), bothRoots)
        val full = Files.createDirectory(directory.resolve("both"))
        val fullIr = preparedClassStartupIr(
            case = required.copy(frontendConfig = bothRoots),
            scope = scope,
            output = full,
        )
        assertTrue(Files.isRegularFile(fullIr.resolve("Parent.ts.json")))

        assertFailsWith<IllegalArgumentException> { base.copy(requiredIrSources = setOf("Unfrozen.ts")) }
    }
}

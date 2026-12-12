package org.usvm.machine.expr

import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsExportType
import org.jacodb.ets.model.EtsField
import org.jacodb.ets.model.EtsFile
import org.jacodb.ets.model.EtsStaticFieldRef
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.jacodb.ets.utils.DEFAULT_ARK_METHOD_NAME
import org.jacodb.ets.utils.callExpr
import org.usvm.UExpr
import org.usvm.machine.TsContext
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.interpreter.getGlobals
import org.usvm.machine.interpreter.isInitialized
import org.usvm.util.EtsHierarchy
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** The frontend can leave a default import as a local in the importing module's %dflt method. */
internal fun TsContext.readInitializerBinding(
    scope: TsStepScope,
    file: EtsFile,
    name: String,
    hierarchy: EtsHierarchy,
): UExpr<*>? {
    val binding = file.importInfos.singleOrNull { it.name == name }
    if (binding == null || !binding.isDefaultImport) return readGlobal(scope, file, name)

    val hasLocalStorage = file.getGlobals().any { it.name == name }
    if (hasLocalStorage) return readGlobal(scope, file, name)

    val field = defaultSnapshotField(file, binding.from)
    val owner = field?.declaringClass
    if (field != null && owner != null) {
        // A suspended call would consume the initializer return as its own result on re-entry.
        val canRead = scope.calcOnState { currentStatement.callExpr == null || isInitialized(owner) }
        if (canRead) return readStaticField(scope, field.signature, hierarchy)
    }

    // Reading the importing file as a fallback could run its active initializer a second time.
    scope.doWithState {
        terminateAsUnsupported(
            reason = "GLOBAL_BINDING_NOT_MODELED: Default import '$name' from '${binding.from}' in $file",
        )
    }
    return null
}

private fun TsContext.defaultSnapshotField(file: EtsFile, specifier: String): EtsField? {
    val path = directTypeScriptPath(file, specifier) ?: return null
    val source = scene.projectFiles.singleOrNull { it.projectName == file.projectName && it.name == path }
        ?: return null

    // Do not infer evaluation order through other modules or cycles.
    val hasDependencies = source.importInfos.isNotEmpty() || source.exportInfos.any { it.isReExport }
    if (source === file || hasDependencies) return null

    // Only 'export default <expr>' creates snapshot storage. 'export { x as default }' is a live binding.
    val export = source.exportInfos.singleOrNull { it.name == "default" || it.isDefault } ?: return null
    val isSnapshot = export.type == EtsExportType.LOCAL && export.isDefault && !export.isTypeOnly &&
        export.name == "default" && export.originalName == "default"
    if (!isSnapshot) return null

    val owner = source.classes.singleOrNull { it.name == DEFAULT_ARK_CLASS_NAME } ?: return null
    if (owner.signature.namespace != null || isSourceModelClass(owner.signature)) return null

    val field = owner.fields.singleOrNull { it.name == export.originalName } ?: return null
    if (!field.isStatic || !field.isConst) return null

    val initializer = owner.methods.singleOrNull { it.name == DEFAULT_ARK_METHOD_NAME } ?: return null
    val writesSnapshot = initializer.cfg.stmts.any { statement ->
        val target = (statement as? EtsAssignStmt)?.lhv as? EtsStaticFieldRef
        target?.field?.enclosingClass == owner.signature && target.field.name == field.name
    }
    return field.takeIf { writesSnapshot }
}

// Only direct project-relative .ts files. Package resolution and directory entry points need a loader.
private fun directTypeScriptPath(file: EtsFile, specifier: String): String? {
    val relative = specifier.startsWith("./") || specifier.startsWith("../")
    val basename = specifier.substringAfterLast('/')
    val directFile = basename.isNotEmpty() && ('.' !in basename || basename.endsWith(".ts"))
    if (!relative || !directFile || basename.endsWith(".d.ts")) return null

    val path = try {
        Path.of(file.name).resolveSibling(specifier).normalize()
    } catch (_: InvalidPathException) {
        return null
    }
    if (path.startsWith("..")) return null

    return path.toString().replace('\\', '/').removeSuffix(".ts") + ".ts"
}

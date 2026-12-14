package app.revanced.patcher.patch

import app.revanced.patcher.Fingerprint
import app.revanced.patcher.util.proxy.mutableTypes.MutableClassDef
import app.revanced.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.iface.ClassDef
import java.util.IdentityHashMap

data class PackageCompatibility(
    val name: String,
    val versions: Set<String> = emptySet(),
)

class PatchExecutionException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Execution context passed to [BytecodePatch] `execute { ... }` blocks, providing mutable
 * DEX class definitions and scoped [Fingerprint] match resolution.
 */
class BytecodePatchContext(
    initialClasses: Collection<ClassDef>,
) {
    val classes: MutableList<MutableClassDef> =
        initialClasses.mapTo(ArrayList(initialClasses.size)) { cls ->
            (cls as? MutableClassDef) ?: MutableClassDef(cls)
        }

    private val matchCache = IdentityHashMap<Fingerprint, Fingerprint.Match>()

    fun classBy(predicate: (ClassDef) -> Boolean): MutableClassDef? =
        classes.firstOrNull(predicate)

    fun mutableClassDefBy(classDef: ClassDef): MutableClassDef =
        (classDef as? MutableClassDef)
            ?: classes.firstOrNull { it.type == classDef.type }
            ?: MutableClassDef(classDef).also { classes.add(it) }

    fun Fingerprint.matchOrNull(): Fingerprint.Match? {
        matchCache[this]?.let { return it }
        for (cls in classes) {
            val matched = this.match(cls) { cls }
            if (matched != null) {
                matchCache[this] = matched
                return matched
            }
        }
        return null
    }

    fun Fingerprint.match(): Fingerprint.Match =
        matchOrNull() ?: throw PatchExecutionException(
            "Fingerprint failed to match any method across ${classes.size} classes",
        )

    val Fingerprint.result: Fingerprint.Match
        get() = match()

    val Fingerprint.method: MutableMethod
        get() = match().method

    val Fingerprint.classDef: MutableClassDef
        get() = match().classDef

    val Fingerprint.originalClassDef: ClassDef
        get() = match().originalClassDef

    val Fingerprint.patternMatch: Fingerprint.Match.PatternMatch
        get() = match().patternMatch
            ?: throw PatchExecutionException("Fingerprint did not record an opcode pattern match")

    val Fingerprint.stringMatches: List<Fingerprint.Match.StringMatch>
        get() = match().stringMatches
}

class BytecodePatchBuilder {
    private val compatiblePackages = LinkedHashSet<PackageCompatibility>()
    private val extensions = LinkedHashSet<String>()
    private val dependencies = LinkedHashSet<BytecodePatch>()
    private var executeBlock: (BytecodePatchContext.() -> Unit)? = null

    fun compatibleWith(vararg packages: PackageCompatibility) {
        compatiblePackages.addAll(packages)
    }

    fun compatibleWith(vararg packageNames: String) {
        for (pkg in packageNames) {
            compatiblePackages.add(PackageCompatibility(pkg))
        }
    }

    operator fun String.invoke(vararg versions: String): PackageCompatibility =
        PackageCompatibility(name = this, versions = versions.toSet())

    fun extendWith(extension: String) {
        extensions.add(extension)
    }

    fun dependsOn(vararg patches: BytecodePatch) {
        dependencies.addAll(patches)
    }

    fun execute(block: BytecodePatchContext.() -> Unit) {
        executeBlock = block
    }

    fun apply(block: BytecodePatchContext.() -> Unit) {
        executeBlock = block
    }

    internal fun build(
        name: String?,
        description: String?,
        use: Boolean,
    ): BytecodePatch = BytecodePatch(
        name = name,
        description = description,
        use = use,
        compatiblePackages = compatiblePackages.toSet(),
        extensions = extensions.toSet(),
        dependencies = dependencies.toSet(),
        executeBlock = executeBlock ?: {},
    )
}

class BytecodePatch internal constructor(
    val name: String?,
    val description: String?,
    val use: Boolean,
    val compatiblePackages: Set<PackageCompatibility>,
    val extensions: Set<String>,
    val dependencies: Set<BytecodePatch>,
    private val executeBlock: BytecodePatchContext.() -> Unit,
) {
    val extension: String?
        get() = extensions.firstOrNull()

    fun execute(context: BytecodePatchContext) {
        for (dependency in dependencies) {
            dependency.execute(context)
        }
        context.executeBlock()
    }

    fun execute(classes: Collection<ClassDef>): BytecodePatchContext =
        BytecodePatchContext(classes).also { execute(it) }
}

fun bytecodePatch(
    name: String? = null,
    description: String? = null,
    use: Boolean = true,
    block: BytecodePatchBuilder.() -> Unit,
): BytecodePatch = BytecodePatchBuilder().apply(block).build(name, description, use)

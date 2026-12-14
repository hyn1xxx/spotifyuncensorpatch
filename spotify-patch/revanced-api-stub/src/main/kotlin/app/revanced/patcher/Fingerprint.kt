package app.revanced.patcher

import app.revanced.patcher.util.proxy.mutableTypes.MutableClassDef
import app.revanced.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference

/**
 * ReVanced-compatible bytecode fingerprint matching methods by structural traits
 * (access flags, return type, parameter descriptors, opcode sequence, string constants,
 * and custom predicates) without hardcoding obfuscated names.
 */
class Fingerprint internal constructor(
    val accessFlags: Int?,
    val returnType: String?,
    val parameters: List<String>?,
    val opcodes: List<Opcode?>?,
    val strings: List<String>?,
    val custom: ((method: Method, classDef: ClassDef) -> Boolean)?,
) {
    /**
     * Result of matching a [Fingerprint] against a target [ClassDef].
     */
    class Match internal constructor(
        val originalClassDef: ClassDef,
        val classDef: MutableClassDef,
        val originalMethod: Method,
        val method: MutableMethod,
        val patternMatch: PatternMatch?,
        val stringMatches: List<StringMatch>,
    ) {
        data class PatternMatch(val startIndex: Int, val endIndex: Int)

        data class StringMatch(val index: Int, val value: String)
    }

    fun matchOrNull(classDef: ClassDef): Match? = match(classDef)

    fun matchOrNull(classes: Iterable<ClassDef>): Match? = match(classes)

    fun match(classes: Iterable<ClassDef>): Match? {
        for (classDef in classes) {
            val matched = match(classDef)
            if (matched != null) {
                return matched
            }
        }
        return null
    }

    fun match(classDef: ClassDef): Match? =
        match(classDef) { cls ->
            (cls as? MutableClassDef) ?: MutableClassDef(cls)
        }

    internal fun match(
        classDef: ClassDef,
        mutableClassProvider: (ClassDef) -> MutableClassDef,
    ): Match? {
        for (method in classDef.methods) {
            val matched = matchMethod(classDef, method, mutableClassProvider)
            if (matched != null) {
                return matched
            }
        }
        return null
    }

    private fun matchMethod(
        classDef: ClassDef,
        method: Method,
        mutableClassProvider: (ClassDef) -> MutableClassDef,
    ): Match? {
        if (accessFlags != null && (method.accessFlags and accessFlags) != accessFlags) {
            return null
        }

        if (returnType != null && !matchesTypeDescriptor(method.returnType, returnType)) {
            return null
        }

        if (parameters != null) {
            val actualParameters = method.parameterTypes.map { it.toString() }
            if (actualParameters.size != parameters.size) {
                return null
            }
            for (i in parameters.indices) {
                if (!matchesTypeDescriptor(actualParameters[i], parameters[i])) {
                    return null
                }
            }
        }

        val instructions = method.implementation?.instructions?.toList().orEmpty()

        val stringMatches = if (strings != null) {
            findStringMatches(instructions, strings) ?: return null
        } else {
            emptyList()
        }

        val patternMatch = if (opcodes != null) {
            findPatternMatch(instructions, opcodes) ?: return null
        } else {
            null
        }

        if (custom != null && !custom.invoke(method, classDef)) {
            return null
        }

        val mutableClass = mutableClassProvider(classDef)
        val mutableMethod = (method as? MutableMethod)
            ?: mutableClass.methods.firstOrNull { candidate ->
                candidate.name == method.name &&
                    candidate.returnType == method.returnType &&
                    candidate.parameterTypes.map { it.toString() } ==
                    method.parameterTypes.map { it.toString() }
            }
            ?: return null

        return Match(
            originalClassDef = classDef,
            classDef = mutableClass,
            originalMethod = method,
            method = mutableMethod,
            patternMatch = patternMatch,
            stringMatches = stringMatches,
        )
    }

    private fun findStringMatches(
        instructions: List<Instruction>,
        requiredStrings: List<String>,
    ): List<Match.StringMatch>? {
        val allStrings = ArrayList<Match.StringMatch>()
        for ((index, instruction) in instructions.withIndex()) {
            if (instruction is ReferenceInstruction) {
                val reference = instruction.reference
                if (reference is StringReference) {
                    allStrings.add(Match.StringMatch(index = index, value = reference.string))
                }
            }
        }

        val matched = ArrayList<Match.StringMatch>(requiredStrings.size)
        for (needle in requiredStrings) {
            val hit = allStrings.firstOrNull { it.value.contains(needle) } ?: return null
            matched.add(hit)
        }
        return matched
    }

    private fun findPatternMatch(
        instructions: List<Instruction>,
        pattern: List<Opcode?>,
    ): Match.PatternMatch? {
        if (pattern.isEmpty()) {
            return Match.PatternMatch(startIndex = 0, endIndex = -1)
        }
        if (instructions.size < pattern.size) {
            return null
        }

        val lastStart = instructions.size - pattern.size
        for (start in 0..lastStart) {
            var allMatched = true
            for (offset in pattern.indices) {
                val expectedOpcode = pattern[offset] ?: continue
                if (instructions[start + offset].opcode != expectedOpcode) {
                    allMatched = false
                    break
                }
            }
            if (allMatched) {
                return Match.PatternMatch(
                    startIndex = start,
                    endIndex = start + pattern.size - 1,
                )
            }
        }
        return null
    }

    private fun matchesTypeDescriptor(actual: String, expected: String): Boolean {
        if (actual == expected) return true
        if (expected == "L" && actual.startsWith("L")) return true
        if (!expected.endsWith(";") && (expected.startsWith("L") || expected.startsWith("["))) {
            return actual.startsWith(expected)
        }
        return false
    }
}

/**
 * DSL builder matching ReVanced Patcher v21 `fingerprint { ... }` syntax.
 */
class FingerprintBuilder {
    private var accessFlagsMask: Int? = null
    private var returnType: String? = null
    private var parameters: List<String>? = null
    private var opcodes: List<Opcode?>? = null
    private var strings: List<String>? = null
    private var custom: ((method: Method, classDef: ClassDef) -> Boolean)? = null

    fun accessFlags(vararg accessFlags: AccessFlags) {
        accessFlagsMask = accessFlags.fold(0) { acc, flag -> acc or flag.value }
    }

    fun returns(returnType: String) {
        this.returnType = returnType
    }

    fun parameters(vararg parameters: String) {
        this.parameters = parameters.toList()
    }

    fun opcodes(vararg opcodes: Opcode?) {
        this.opcodes = opcodes.toList()
    }

    fun strings(vararg strings: String) {
        this.strings = strings.toList()
    }

    fun custom(predicate: (method: Method, classDef: ClassDef) -> Boolean) {
        this.custom = predicate
    }

    internal fun build(): Fingerprint = Fingerprint(
        accessFlags = accessFlagsMask,
        returnType = returnType,
        parameters = parameters,
        opcodes = opcodes,
        strings = strings,
        custom = custom,
    )
}

fun fingerprint(block: FingerprintBuilder.() -> Unit): Fingerprint =
    FingerprintBuilder().apply(block).build()

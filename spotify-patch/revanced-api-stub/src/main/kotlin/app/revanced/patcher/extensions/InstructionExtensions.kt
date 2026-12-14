@file:JvmName("InstructionExtensionsKt")

package app.revanced.patcher.extensions

import app.revanced.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.builder.BuilderInstruction
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation

/**
 * ReVanced Patcher v21 instruction-manipulation extensions over `dexlib2` [MutableMethod].
 * Exposes both top-level extension functions in `app.revanced.patcher.extensions` and the
 * `InstructionExtensions` namespace object for idiomatic ReVanced imports.
 */
object InstructionExtensions {
    fun MutableMethod.getInstructions(): List<BuilderInstruction> =
        this.requireImplementation().instructions

    fun MutableMethod.getInstruction(index: Int): BuilderInstruction =
        this.requireImplementation().instructions[index]

    fun MutableMethod.addInstructions(index: Int, smaliInstructions: String) {
        val impl = this.requireImplementation()
        SmaliInstructionParser.insertSmaliBlock(this, impl, index, smaliInstructions)
    }

    fun MutableMethod.addInstructions(smaliInstructions: String) {
        val impl = this.requireImplementation()
        SmaliInstructionParser.insertSmaliBlock(this, impl, impl.instructions.size, smaliInstructions)
    }

    fun MutableMethod.addInstruction(index: Int, smaliInstruction: String) {
        addInstructions(index, smaliInstruction)
    }

    fun MutableMethod.addInstruction(smaliInstruction: String) {
        addInstructions(smaliInstruction)
    }

    fun MutableMethod.replaceInstruction(index: Int, smaliInstruction: String) {
        val impl = this.requireImplementation()
        val instruction = SmaliInstructionParser.parseSingleInstruction(this, impl, smaliInstruction)
        impl.replaceInstruction(index, instruction)
    }

    fun MutableMethod.removeInstruction(index: Int) {
        this.requireImplementation().removeInstruction(index)
    }

    fun MutableMethod.removeInstructions(index: Int, count: Int) {
        val impl = this.requireImplementation()
        repeat(count) {
            impl.removeInstruction(index)
        }
    }
}

fun MutableMethod.getInstructions(): List<BuilderInstruction> =
    with(InstructionExtensions) { this@getInstructions.getInstructions() }

fun MutableMethod.getInstruction(index: Int): BuilderInstruction =
    with(InstructionExtensions) { this@getInstruction.getInstruction(index) }

fun MutableMethod.addInstructions(index: Int, smaliInstructions: String) =
    with(InstructionExtensions) { this@addInstructions.addInstructions(index, smaliInstructions) }

fun MutableMethod.addInstructions(smaliInstructions: String) =
    with(InstructionExtensions) { this@addInstructions.addInstructions(smaliInstructions) }

fun MutableMethod.addInstruction(index: Int, smaliInstruction: String) =
    with(InstructionExtensions) { this@addInstruction.addInstruction(index, smaliInstruction) }

fun MutableMethod.addInstruction(smaliInstruction: String) =
    with(InstructionExtensions) { this@addInstruction.addInstruction(smaliInstruction) }

fun MutableMethod.replaceInstruction(index: Int, smaliInstruction: String) =
    with(InstructionExtensions) { this@replaceInstruction.replaceInstruction(index, smaliInstruction) }

fun MutableMethod.removeInstruction(index: Int) =
    with(InstructionExtensions) { this@removeInstruction.removeInstruction(index) }

fun MutableMethod.removeInstructions(index: Int, count: Int) =
    with(InstructionExtensions) { this@removeInstructions.removeInstructions(index, count) }

private fun MutableMethod.requireImplementation(): MutableMethodImplementation =
    implementation ?: throw IllegalStateException("Method ${definingClass}->$name has no implementation")

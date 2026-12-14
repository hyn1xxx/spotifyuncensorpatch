package app.revanced.patcher.extensions

import app.revanced.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Format
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.BuilderInstruction
import com.android.tools.smali.dexlib2.builder.Label
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction12x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21ih
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21s
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction31i
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.Reference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference

internal object SmaliInstructionParser {

    private val opcodesByName: Map<String, Opcode> =
        Opcode.entries.associateBy { it.name }

    private sealed interface ParsedStatement {
        data class Ready(val instruction: BuilderInstruction) : ParsedStatement
        data class Branch(
            val opcode: Opcode,
            val registers: List<Int>,
            val labelName: String,
        ) : ParsedStatement
    }

    fun insertSmaliBlock(
        method: MutableMethod,
        impl: MutableMethodImplementation,
        index: Int,
        smaliBlock: String,
    ) {
        val rawLines = smaliBlock.lines()
        val labelOffsets = HashMap<String, Int>()
        val statements = ArrayList<ParsedStatement>()

        for (rawLine in rawLines) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue
            if (line.startsWith(":")) {
                labelOffsets[line.substring(1).trim()] = statements.size
                continue
            }
            statements.add(parseStatement(method, impl, line))
        }

        if (statements.isEmpty()) return

        for ((offset, stmt) in statements.withIndex()) {
            val placeholder = when (stmt) {
                is ParsedStatement.Ready -> stmt.instruction
                is ParsedStatement.Branch -> BuilderInstruction10x(Opcode.NOP)
            }
            impl.addInstruction(index + offset, placeholder)
        }

        for ((offset, stmt) in statements.withIndex()) {
            if (stmt !is ParsedStatement.Branch) continue
            val relativeTarget = labelOffsets[stmt.labelName]
                ?: throw IllegalArgumentException("Unresolved smali label ':${stmt.labelName}' in block")
            val targetIndex = (index + relativeTarget).coerceAtMost(impl.instructions.size - 1)
            val label: Label = impl.newLabelForIndex(targetIndex)
            val branchInstruction = buildBranchInstruction(stmt.opcode, stmt.registers, label)
            impl.replaceInstruction(index + offset, branchInstruction)
        }
    }

    fun parseSingleInstruction(
        method: MutableMethod,
        impl: MutableMethodImplementation,
        smaliLine: String,
    ): BuilderInstruction {
        val cleaned = stripComment(smaliLine).trim()
        require(cleaned.isNotEmpty() && !cleaned.startsWith(":")) {
            "Expected a single smali instruction, got: '$smaliLine'"
        }
        return when (val stmt = parseStatement(method, impl, cleaned)) {
            is ParsedStatement.Ready -> stmt.instruction
            is ParsedStatement.Branch -> throw IllegalArgumentException(
                "Single instruction replacement cannot use unresolved branch label ':${stmt.labelName}'",
            )
        }
    }

    private fun parseStatement(
        method: MutableMethod,
        impl: MutableMethodImplementation,
        line: String,
    ): ParsedStatement {
        val firstSpace = line.indexOfFirst { it.isWhitespace() }
        val mnemonic = if (firstSpace < 0) line else line.substring(0, firstSpace)
        val operandText = if (firstSpace < 0) "" else line.substring(firstSpace + 1).trim()
        val opcode = opcodesByName[mnemonic]
            ?: throw IllegalArgumentException("Unsupported or unknown smali opcode: '$mnemonic' in '$line'")

        return when (opcode.format) {
            Format.Format10x -> ParsedStatement.Ready(BuilderInstruction10x(opcode))

            Format.Format11x -> {
                val regA = parseRegister(operandText, method, impl)
                ParsedStatement.Ready(BuilderInstruction11x(opcode, regA))
            }

            Format.Format11n -> {
                val (regPart, litPart) = splitTwoOperands(operandText, line)
                val regA = parseRegister(regPart, method, impl)
                val literal = parseIntLiteral(litPart)
                ParsedStatement.Ready(BuilderInstruction11n(opcode, regA, literal))
            }

            Format.Format12x -> {
                val (regAPart, regBPart) = splitTwoOperands(operandText, line)
                ParsedStatement.Ready(
                    BuilderInstruction12x(
                        opcode,
                        parseRegister(regAPart, method, impl),
                        parseRegister(regBPart, method, impl),
                    ),
                )
            }

            Format.Format22x -> {
                val (regAPart, regBPart) = splitTwoOperands(operandText, line)
                ParsedStatement.Ready(
                    BuilderInstruction22x(
                        opcode,
                        parseRegister(regAPart, method, impl),
                        parseRegister(regBPart, method, impl),
                    ),
                )
            }

            Format.Format21s -> {
                val (regPart, litPart) = splitTwoOperands(operandText, line)
                ParsedStatement.Ready(
                    BuilderInstruction21s(
                        opcode,
                        parseRegister(regPart, method, impl),
                        parseIntLiteral(litPart),
                    ),
                )
            }

            Format.Format21ih -> {
                val (regPart, litPart) = splitTwoOperands(operandText, line)
                ParsedStatement.Ready(
                    BuilderInstruction21ih(
                        opcode,
                        parseRegister(regPart, method, impl),
                        parseIntLiteral(litPart),
                    ),
                )
            }

            Format.Format31i -> {
                val (regPart, litPart) = splitTwoOperands(operandText, line)
                ParsedStatement.Ready(
                    BuilderInstruction31i(
                        opcode,
                        parseRegister(regPart, method, impl),
                        parseIntLiteral(litPart),
                    ),
                )
            }

            Format.Format21c -> {
                val (regPart, refPart) = splitTwoOperands(operandText, line)
                val regA = parseRegister(regPart, method, impl)
                val reference = parseReference(refPart, opcode)
                ParsedStatement.Ready(BuilderInstruction21c(opcode, regA, reference))
            }

            Format.Format22c -> {
                val parts = splitOperandsRespectingQuotes(operandText)
                require(parts.size == 3) { "Expected 3 operands for 22c '$line'" }
                val regA = parseRegister(parts[0], method, impl)
                val regB = parseRegister(parts[1], method, impl)
                val reference = parseReference(parts[2], opcode)
                ParsedStatement.Ready(BuilderInstruction22c(opcode, regA, regB, reference))
            }

            Format.Format35c -> {
                val (regsPart, refPart) = splitInvokeOperands(operandText, line)
                val regs = parseRegisterList(regsPart, method, impl)
                require(regs.size <= 5) { "Format35c supports at most 5 registers: '$line'" }
                val ref = parseMethodOrTypeReference(refPart)
                ParsedStatement.Ready(
                    BuilderInstruction35c(
                        opcode,
                        regs.size,
                        regs.getOrElse(0) { 0 },
                        regs.getOrElse(1) { 0 },
                        regs.getOrElse(2) { 0 },
                        regs.getOrElse(3) { 0 },
                        regs.getOrElse(4) { 0 },
                        ref,
                    ),
                )
            }

            Format.Format3rc -> {
                val (regsPart, refPart) = splitInvokeOperands(operandText, line)
                val (startReg, count) = parseRegisterRange(regsPart, method, impl)
                val ref = parseMethodOrTypeReference(refPart)
                ParsedStatement.Ready(BuilderInstruction3rc(opcode, startReg, count, ref))
            }

            Format.Format10t -> {
                val label = parseLabelName(operandText)
                ParsedStatement.Branch(opcode, emptyList(), label)
            }

            Format.Format21t -> {
                val (regPart, labelPart) = splitTwoOperands(operandText, line)
                ParsedStatement.Branch(
                    opcode = opcode,
                    registers = listOf(parseRegister(regPart, method, impl)),
                    labelName = parseLabelName(labelPart),
                )
            }

            Format.Format22t -> {
                val parts = splitOperandsRespectingQuotes(operandText)
                require(parts.size == 3) { "Expected 3 operands for 22t '$line'" }
                ParsedStatement.Branch(
                    opcode = opcode,
                    registers = listOf(
                        parseRegister(parts[0], method, impl),
                        parseRegister(parts[1], method, impl),
                    ),
                    labelName = parseLabelName(parts[2]),
                )
            }

            else -> throw IllegalArgumentException(
                "Unsupported smali format ${opcode.format} for opcode '$mnemonic'",
            )
        }
    }

    private fun buildBranchInstruction(
        opcode: Opcode,
        registers: List<Int>,
        label: Label,
    ): BuilderInstruction = when (opcode.format) {
        Format.Format10t -> BuilderInstruction10t(opcode, label)
        Format.Format21t -> BuilderInstruction21t(opcode, registers[0], label)
        Format.Format22t -> BuilderInstruction22t(opcode, registers[0], registers[1], label)
        else -> throw IllegalArgumentException("Not a branch format: ${opcode.format}")
    }

    private fun parseReference(raw: String, opcode: Opcode): Reference {
        val text = raw.trim()
        if (text.startsWith("\"") && text.endsWith("\"") && text.length >= 2) {
            return ImmutableStringReference(unescapeSmaliString(text.substring(1, text.length - 1)))
        }
        if (text.contains("->")) {
            return if (text.contains("(")) {
                parseMethodReference(text)
            } else {
                parseFieldReference(text)
            }
        }
        if (opcode == Opcode.CONST_CLASS || opcode == Opcode.CHECK_CAST || opcode == Opcode.NEW_INSTANCE) {
            return ImmutableTypeReference(text)
        }
        return ImmutableTypeReference(text)
    }

    private fun parseMethodOrTypeReference(raw: String): Reference {
        val text = raw.trim()
        return if (text.contains("->") && text.contains("(")) {
            parseMethodReference(text)
        } else {
            ImmutableTypeReference(text)
        }
    }

    internal fun parseMethodReference(descriptor: String): MethodReference {
        val arrowIdx = descriptor.indexOf("->")
        require(arrowIdx > 0) { "Invalid method descriptor: '$descriptor'" }
        val definingClass = descriptor.substring(0, arrowIdx).trim()
        val rest = descriptor.substring(arrowIdx + 2).trim()
        val openParen = rest.indexOf('(')
        val closeParen = rest.indexOf(')', startIndex = openParen + 1)
        require(openParen > 0 && closeParen > openParen) {
            "Invalid method signature: '$descriptor'"
        }
        val name = rest.substring(0, openParen)
        val paramsRaw = rest.substring(openParen + 1, closeParen)
        val returnType = rest.substring(closeParen + 1)
        val params = splitTypeDescriptors(paramsRaw)
        return ImmutableMethodReference(definingClass, name, params, returnType)
    }

    internal fun parseFieldReference(descriptor: String): FieldReference {
        val arrowIdx = descriptor.indexOf("->")
        require(arrowIdx > 0) { "Invalid field descriptor: '$descriptor'" }
        val definingClass = descriptor.substring(0, arrowIdx).trim()
        val rest = descriptor.substring(arrowIdx + 2).trim()
        val colonIdx = rest.indexOf(':')
        require(colonIdx > 0) { "Invalid field signature: '$descriptor'" }
        val name = rest.substring(0, colonIdx)
        val type = rest.substring(colonIdx + 1)
        return ImmutableFieldReference(definingClass, name, type)
    }

    internal fun splitTypeDescriptors(raw: String): List<String> {
        if (raw.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        var i = 0
        while (i < raw.length) {
            val start = i
            while (i < raw.length && raw[i] == '[') {
                i++
            }
            require(i < raw.length) { "Truncated array descriptor in '$raw'" }
            if (raw[i] == 'L') {
                val semi = raw.indexOf(';', startIndex = i)
                require(semi > i) { "Unterminated object descriptor in '$raw'" }
                i = semi + 1
            } else {
                i++
            }
            result.add(raw.substring(start, i))
        }
        return result
    }

    private fun parseRegister(
        token: String,
        method: MutableMethod,
        impl: MutableMethodImplementation,
    ): Int {
        val trimmed = token.trim()
        require(trimmed.length >= 2) { "Invalid register token: '$token'" }
        val prefix = trimmed[0]
        val number = trimmed.substring(1).toIntOrNull()
            ?: throw IllegalArgumentException("Invalid register number: '$token'")
        return when (prefix) {
            'v' -> number
            'p' -> {
                val paramRegisters = countParameterRegisters(method)
                val base = (impl.registerCount - paramRegisters).coerceAtLeast(0)
                base + number
            }
            else -> throw IllegalArgumentException("Register must start with v or p: '$token'")
        }
    }

    private fun countParameterRegisters(method: MutableMethod): Int {
        val isStatic = (method.accessFlags and AccessFlags.STATIC.value) != 0
        var count = if (isStatic) 0 else 1
        for (param in method.parameterTypes) {
            val type = param.toString()
            count += if (type == "J" || type == "D") 2 else 1
        }
        return count
    }

    private fun parseRegisterList(
        braced: String,
        method: MutableMethod,
        impl: MutableMethodImplementation,
    ): List<Int> {
        val inner = braced.trim().removePrefix("{").removeSuffix("}").trim()
        if (inner.isEmpty()) return emptyList()
        return inner.split(',').map { parseRegister(it, method, impl) }
    }

    private fun parseRegisterRange(
        braced: String,
        method: MutableMethod,
        impl: MutableMethodImplementation,
    ): Pair<Int, Int> {
        val inner = braced.trim().removePrefix("{").removeSuffix("}").trim()
        val parts = inner.split("..")
        require(parts.size == 2) { "Expected register range '{vA .. vB}', got '$braced'" }
        val start = parseRegister(parts[0], method, impl)
        val end = parseRegister(parts[1], method, impl)
        require(end >= start) { "Invalid register range end < start: '$braced'" }
        return start to (end - start + 1)
    }

    private fun parseIntLiteral(token: String): Int {
        val t = token.trim().lowercase()
        val negative = t.startsWith("-")
        val unsigned = if (negative) t.substring(1) else t
        val parsed = if (unsigned.startsWith("0x")) {
            java.lang.Long.parseLong(unsigned.substring(2), 16)
        } else {
            java.lang.Long.parseLong(unsigned, 10)
        }
        val signed = if (negative) -parsed else parsed
        return signed.toInt()
    }

    private fun parseLabelName(token: String): String {
        val trimmed = token.trim()
        require(trimmed.startsWith(":")) { "Expected label starting with ':', got '$token'" }
        return trimmed.substring(1).trim()
    }

    private fun splitTwoOperands(operandText: String, fullLine: String): Pair<String, String> {
        val parts = splitOperandsRespectingQuotes(operandText)
        require(parts.size == 2) { "Expected 2 operands in '$fullLine', got ${parts.size}" }
        return parts[0] to parts[1]
    }

    private fun splitInvokeOperands(operandText: String, fullLine: String): Pair<String, String> {
        val closeBrace = operandText.indexOf('}')
        require(closeBrace > 0) { "Expected '{...}, descriptor' in '$fullLine'" }
        val regsPart = operandText.substring(0, closeBrace + 1).trim()
        val commaIdx = operandText.indexOf(',', startIndex = closeBrace + 1)
        require(commaIdx > closeBrace) { "Expected comma after register list in '$fullLine'" }
        val refPart = operandText.substring(commaIdx + 1).trim()
        return regsPart to refPart
    }

    private fun splitOperandsRespectingQuotes(text: String): List<String> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        var escaped = false
        for (ch in text) {
            if (escaped) {
                current.append(ch)
                escaped = false
                continue
            }
            if (ch == '\\' && inQuotes) {
                current.append(ch)
                escaped = true
                continue
            }
            if (ch == '"') {
                inQuotes = !inQuotes
                current.append(ch)
                continue
            }
            if (ch == ',' && !inQuotes) {
                parts.add(current.toString().trim())
                current.setLength(0)
            } else {
                current.append(ch)
            }
        }
        if (current.isNotEmpty()) {
            parts.add(current.toString().trim())
        }
        return parts
    }

    private fun stripComment(line: String): String {
        var inQuotes = false
        var escaped = false
        for (i in line.indices) {
            val ch = line[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inQuotes) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inQuotes = !inQuotes
                continue
            }
            if (ch == '#' && !inQuotes) {
                return line.substring(0, i)
            }
        }
        return line
    }

    private fun unescapeSmaliString(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    else -> out.append(next)
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }
}

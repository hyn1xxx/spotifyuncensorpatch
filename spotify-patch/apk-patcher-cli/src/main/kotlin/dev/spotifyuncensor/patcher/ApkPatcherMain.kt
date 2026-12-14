package dev.spotifyuncensor.patcher

import app.revanced.patcher.patch.BytecodePatchContext
import app.revanced.patches.spotify.uncensor.uncensorSpotifyPatch
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.writer.io.FileDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.system.exitProcess

private val DEX_ENTRY_REGEX = Regex("^classes(\\d*)\\.dex$")
// Dalvik DEX instructions address up to 65,536 entries (0-based 16-bit indices 0..65535).
private const val MAX_DEX_SECTION_ENTRIES = 65_536
private const val HOOKS_CLASS_DESCRIPTOR = "Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;"

private val FORBIDDEN_UNSHADED_PREFIXES = listOf(
    "Landroidx/media3/",
    "Landroidx/core/",
    "Lcom/google/common/",
    "Lokhttp3/",
    "Lokio/",
    "Lkotlin/",
    "Lkotlinx/coroutines/",
    "L_COROUTINE/",
)

data class PatchConfig(
    val inputApk: File,
    val rveFile: File,
    val outputApk: File,
    val buildToolsDir: File,
    val keystoreFile: File,
)

data class DexStats(
    val entryName: String,
    val classCount: Int,
    val methodCount: Int,
    val modified: Boolean,
)

data class PatchSummary(
    val baseDexStats: List<DexStats>,
    val rveDexStats: List<DexStats>,
    val modifiedClassTypes: Set<String>,
    val expectedRveStartIndex: Int,
)

data class VerificationReport(
    val resourcesArscStored: Boolean,
    val dexMethodCounts: Map<String, Int>,
    val rveEntries: List<String>,
    val hookCounts: Map<String, Int>,
)

object ApkPatcher {

    fun parseArgs(args: Array<String>): PatchConfig {
        val values = LinkedHashMap<String, String>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            if (!arg.startsWith("--")) {
                throw IllegalArgumentException("Unexpected positional argument: $arg")
            }
            if (i + 1 >= args.size) {
                throw IllegalArgumentException("Missing value for flag: $arg")
            }
            values[arg] = args[i + 1]
            i += 2
        }

        val inputPath = values["--input"]
            ?: throw IllegalArgumentException("Missing required flag --input")
        val rvePath = values["--rve"]
            ?: throw IllegalArgumentException("Missing required flag --rve")
        val outputPath = values["--output"]
            ?: throw IllegalArgumentException("Missing required flag --output")

        val buildToolsDir = values["--build-tools"]?.let(::File) ?: resolveDefaultBuildToolsDir()
        val keystoreFile = values["--keystore"]?.let(::File) ?: File(".toolchain/debug.keystore")

        return PatchConfig(
            inputApk = File(inputPath),
            rveFile = File(rvePath),
            outputApk = File(outputPath),
            buildToolsDir = buildToolsDir,
            keystoreFile = keystoreFile,
        )
    }

    fun patchAndSign(config: PatchConfig): Pair<PatchSummary, VerificationReport> {
        require(config.inputApk.isFile) { "Input APK not found: ${config.inputApk.absolutePath}" }
        require(config.rveFile.isFile) { "RVE extension not found: ${config.rveFile.absolutePath}" }
        require(config.buildToolsDir.isDirectory) {
            "Android SDK build-tools directory not found: ${config.buildToolsDir.absolutePath}"
        }

        config.outputApk.parentFile?.mkdirs()
        val tempDir = Files.createTempDirectory("spotify_uncensor_patcher_").toFile()
        try {
            val unalignedApk = File(tempDir, "unaligned.apk")
            val alignedApk = File(tempDir, "aligned.apk")

            val summary = patchDexContainerAndPackage(
                inputApk = config.inputApk,
                rveFile = config.rveFile,
                unalignedOutputApk = unalignedApk,
            )

            ensureDebugKeystore(config.keystoreFile)
            runZipalign(config.buildToolsDir, unalignedApk, alignedApk)
            runApkSignerSign(config.buildToolsDir, config.keystoreFile, alignedApk, config.outputApk)
            runApkSignerVerify(config.buildToolsDir, config.outputApk)

            val report = verifyPatchedApk(
                apkFile = config.outputApk,
                expectedRveStartIndex = summary.expectedRveStartIndex,
            )
            return summary to report
        } finally {
            tempDir.deleteRecursively()
        }
    }

    fun patchDexContainerAndPackage(
        inputApk: File,
        rveFile: File,
        unalignedOutputApk: File,
    ): PatchSummary {
        val container = DexFileFactory.loadDexContainer(inputApk, Opcodes.getDefault())
        val inputDexNames = container.dexEntryNames
            .filter { DEX_ENTRY_REGEX.matches(it) }
            .sortedBy { dexIndex(it) }
        require(inputDexNames.isNotEmpty()) {
            "No classes*.dex entries found in ${inputApk.absolutePath}"
        }

        val dexByName = LinkedHashMap<String, DexBackedDexFile>(inputDexNames.size)
        val classToDex = HashMap<String, String>(131_072)
        val originalClassDescriptors = HashSet<String>(131_072)
        val allClasses = ArrayList<ClassDef>(131_072)

        for (dexName in inputDexNames) {
            val entry = container.getEntry(dexName)
                ?: error("Failed to open DEX entry $dexName in ${inputApk.absolutePath}")
            val dexFile = entry.dexFile as DexBackedDexFile
            dexByName[dexName] = dexFile
            for (cls in dexFile.classes) {
                classToDex[cls.type] = dexName
                originalClassDescriptors.add(cls.type)
                allClasses.add(cls)
            }
        }

        val patchContext = BytecodePatchContext(allClasses)
        uncensorSpotifyPatch.execute(patchContext)

        val modifiedClassTypes = findModifiedClassTypes(allClasses, patchContext.classes)
        require(modifiedClassTypes.isNotEmpty()) {
            "Patch execution produced zero modified classes"
        }
        val modifiedDexNames = modifiedClassTypes
            .mapNotNull { classToDex[it] }
            .toSet()
        val mutableByType = patchContext.classes
            .filter { it.type in modifiedClassTypes }
            .associateBy { it.type }

        val rewrittenDexBytes = LinkedHashMap<String, ByteArray>(modifiedDexNames.size)
        val baseDexStats = ArrayList<DexStats>(inputDexNames.size)
        val tempDexDir = Files.createTempDirectory("spotify_uncensor_dex_").toFile()
        try {
            for (dexName in inputDexNames) {
                val origDex = dexByName.getValue(dexName)
                if (dexName in modifiedDexNames) {
                    val pool = DexPool(origDex.opcodes)
                    for (origCls in origDex.classes) {
                        val targetCls = mutableByType[origCls.type] ?: origCls
                        pool.internClass(targetCls)
                    }
                    val outDexFile = File(tempDexDir, dexName)
                    pool.writeTo(FileDataStore(outDexFile))
                    val writtenBytes = outDexFile.readBytes()
                    val writtenDex = DexBackedDexFile(origDex.opcodes, writtenBytes)
                    val methodCount = writtenDex.methodSection.size
                    val fieldCount = writtenDex.fieldSection.size
                    val typeCount = writtenDex.typeSection.size
                    check(methodCount <= MAX_DEX_SECTION_ENTRIES) {
                        "$dexName exceeded 65535 method slots: $methodCount"
                    }
                    check(fieldCount <= MAX_DEX_SECTION_ENTRIES) {
                        "$dexName exceeded 65535 field slots: $fieldCount"
                    }
                    check(typeCount <= MAX_DEX_SECTION_ENTRIES) {
                        "$dexName exceeded 65535 type slots: $typeCount"
                    }
                    rewrittenDexBytes[dexName] = writtenBytes
                    baseDexStats.add(
                        DexStats(
                            entryName = dexName,
                            classCount = writtenDex.classes.size,
                            methodCount = methodCount,
                            modified = true,
                        ),
                    )
                } else {
                    baseDexStats.add(
                        DexStats(
                            entryName = dexName,
                            classCount = origDex.classes.size,
                            methodCount = origDex.methodSection.size,
                            modified = false,
                        ),
                    )
                }
            }
        } finally {
            tempDexDir.deleteRecursively()
        }

        val maxInputDexIndex = dexIndex(inputDexNames.last())
        val expectedRveStartIndex = maxInputDexIndex + 1

        val rveDexPayloads = LinkedHashMap<String, ByteArray>()
        val rveDexStats = ArrayList<DexStats>()
        val seenRveClasses = HashSet<String>()

        ZipFile(rveFile).use { rveZip ->
            val rveEntries = rveZip.entries().asSequence()
                .filter { !it.isDirectory && DEX_ENTRY_REGEX.matches(it.name) }
                .sortedBy { dexIndex(it.name) }
                .toList()
            require(rveEntries.isNotEmpty()) {
                "RVE archive ${rveFile.absolutePath} contains no classes*.dex entries"
            }

            for ((offset, rveEntry) in rveEntries.withIndex()) {
                val rveBytes = rveZip.getInputStream(rveEntry).use { it.readBytes() }
                val rveDex = DexBackedDexFile(Opcodes.getDefault(), rveBytes)
                val rveClasses = rveDex.classes.map { it.type }
                val baseCollisions = rveClasses.filter { it in originalClassDescriptors }
                check(baseCollisions.isEmpty()) {
                    "Class collision between RVE (${rveEntry.name}) and base APK DEXes: ${baseCollisions.take(15)}"
                }
                val interRveCollisions = rveClasses.filter { !seenRveClasses.add(it) }
                check(interRveCollisions.isEmpty()) {
                    "Duplicate class across RVE DEXes (${rveEntry.name}): ${interRveCollisions.take(15)}"
                }
                val unshaded = rveClasses.filter { desc ->
                    FORBIDDEN_UNSHADED_PREFIXES.any { prefix -> desc.startsWith(prefix) }
                }
                check(unshaded.isEmpty()) {
                    "Unshaded third-party classes in RVE (${rveEntry.name}): ${unshaded.take(15)}"
                }

                val methodCount = rveDex.methodSection.size
                check(methodCount <= MAX_DEX_SECTION_ENTRIES) {
                    "RVE ${rveEntry.name} exceeded 65535 method slots: $methodCount"
                }

                val targetDexName = "classes${expectedRveStartIndex + offset}.dex"
                rveDexPayloads[targetDexName] = rveBytes
                rveDexStats.add(
                    DexStats(
                        entryName = targetDexName,
                        classCount = rveClasses.size,
                        methodCount = methodCount,
                        modified = true,
                    ),
                )
            }
        }

        unalignedOutputApk.parentFile?.mkdirs()
        ZipFile(inputApk).use { inputZip ->
            ZipOutputStream(BufferedOutputStream(FileOutputStream(unalignedOutputApk))).use { zos ->
                val rawDexMethodByName = HashMap<String, Int>()
                val enumEntries = inputZip.entries()
                while (enumEntries.hasMoreElements()) {
                    val entry = enumEntries.nextElement()
                    val name = entry.name
                    if (isSignatureMetadata(name)) {
                        continue
                    }
                    if (!entry.isDirectory && DEX_ENTRY_REGEX.matches(name)) {
                        rawDexMethodByName[name] = entry.method
                        continue
                    }
                    if (entry.isDirectory) {
                        val dirEntry = ZipEntry(name)
                        zos.putNextEntry(dirEntry)
                        zos.closeEntry()
                        continue
                    }
                    val bytes = inputZip.getInputStream(entry).use { it.readBytes() }
                    writeZipEntryPreservingCompression(zos, name, bytes, entry.method)
                }

                for (dexName in inputDexNames) {
                    val origEntry = inputZip.getEntry(dexName)
                    val dexMethod = rawDexMethodByName[dexName] ?: ZipEntry.DEFLATED
                    val bytes = rewrittenDexBytes[dexName]
                        ?: inputZip.getInputStream(origEntry).use { it.readBytes() }
                    writeZipEntryPreservingCompression(zos, dexName, bytes, dexMethod)
                }

                for ((targetDexName, rveBytes) in rveDexPayloads) {
                    writeZipEntryPreservingCompression(zos, targetDexName, rveBytes, ZipEntry.DEFLATED)
                }
            }
        }

        return PatchSummary(
            baseDexStats = baseDexStats,
            rveDexStats = rveDexStats,
            modifiedClassTypes = modifiedClassTypes,
            expectedRveStartIndex = expectedRveStartIndex,
        )
    }

    fun verifyPatchedApk(
        apkFile: File,
        expectedRveStartIndex: Int,
    ): VerificationReport {
        val resourcesArscStored = ZipFile(apkFile).use { zf ->
            val arsc = zf.getEntry("resources.arsc")
                ?: error("Missing resources.arsc in ${apkFile.absolutePath}")
            arsc.method == ZipEntry.STORED
        }
        check(resourcesArscStored) {
            "resources.arsc is not STORED in ${apkFile.absolutePath}"
        }

        val container = DexFileFactory.loadDexContainer(apkFile, Opcodes.getDefault())
        val dexEntries = container.dexEntryNames
            .filter { DEX_ENTRY_REGEX.matches(it) }
            .sortedBy { dexIndex(it) }

        val dexMethodCounts = LinkedHashMap<String, Int>(dexEntries.size)
        val baseClasses = HashSet<String>(131_072)
        val rveEntries = ArrayList<String>()
        val rveClasses = HashSet<String>()
        val hookCounts = LinkedHashMap<String, Int>()

        for (dexName in dexEntries) {
            val dex = container.getEntry(dexName)!!.dexFile as DexBackedDexFile
            val methodCount = dex.methodSection.size
            check(methodCount <= MAX_DEX_SECTION_ENTRIES) {
                "DEX $dexName exceeds 65535 methods: $methodCount"
            }
            dexMethodCounts[dexName] = methodCount

            val index = dexIndex(dexName)
            if (index < expectedRveStartIndex) {
                for (cls in dex.classes) {
                    baseClasses.add(cls.type)
                    for (method in cls.methods) {
                        val insns = method.implementation?.instructions ?: continue
                        for (insn in insns) {
                            val mr = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
                            if (mr.definingClass == HOOKS_CLASS_DESCRIPTOR) {
                                val sig = "${mr.name}(${mr.parameterTypes.joinToString("")})${mr.returnType}"
                                hookCounts[sig] = (hookCounts[sig] ?: 0) + 1
                                if (mr.name == "startWrappedRxStream" || mr.name == "startWrappedCoroutineStream") {
                                    check(insn is FiveRegisterInstruction && insn.registerCount == 5) {
                                        "Hook ${mr.name} in ${cls.type}->${method.name} must be 5-register invoke-static"
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                rveEntries.add(dexName)
                for (cls in dex.classes) {
                    check(cls.type !in baseClasses) {
                        "Collision in output APK: ${cls.type} appears in both base DEX and $dexName"
                    }
                    check(rveClasses.add(cls.type)) {
                        "Duplicate class $cls.type across RVE DEXes"
                    }
                    check(FORBIDDEN_UNSHADED_PREFIXES.none { cls.type.startsWith(it) }) {
                        "Unshaded class found in $dexName: ${cls.type}"
                    }
                }
            }
        }

        check(rveEntries.isNotEmpty()) {
            "No appended RVE DEX entries found at classes$expectedRveStartIndex.dex+"
        }

        val expectedHooks = mapOf(
            "onApplicationCreate(Landroid/content/Context;)V" to 1,
            "onEsperantoCallSingle(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)[B" to 5,
            "startWrappedRxStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)V" to 1,
            "startWrappedCoroutineStream(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/Object;)V" to 1,
            "onCosmosResponse(Ljava/lang/Object;Ljava/lang/Object;)V" to 1,
            "startWrappedCosmosCoroutineStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" to 1,
        )
        for ((sig, expectedMin) in expectedHooks) {
            val actual = hookCounts[sig] ?: 0
            check(actual >= expectedMin) {
                "Missing expected hook call $sig (expected >= $expectedMin, found $actual)"
            }
        }

        return VerificationReport(
            resourcesArscStored = resourcesArscStored,
            dexMethodCounts = dexMethodCounts,
            rveEntries = rveEntries,
            hookCounts = hookCounts,
        )
    }

    private fun findModifiedClassTypes(
        originals: List<ClassDef>,
        mutables: List<ClassDef>,
    ): Set<String> {
        val originalByType = originals.associateBy { it.type }
        val modified = LinkedHashSet<String>()
        for (mut in mutables) {
            val orig = originalByType[mut.type]
            if (orig == null || hasClassChanged(orig, mut)) {
                modified.add(mut.type)
            }
        }
        return modified
    }

    private fun hasClassChanged(orig: ClassDef, mut: ClassDef): Boolean {
        if (orig.accessFlags != mut.accessFlags ||
            orig.superclass != mut.superclass ||
            orig.interfaces.toList() != mut.interfaces.toList()
        ) {
            return true
        }
        val origMethods = orig.methods.toList()
        val mutMethods = mut.methods.toList()
        if (origMethods.size != mutMethods.size) return true

        for (i in origMethods.indices) {
            val om = origMethods[i]
            val mm = mutMethods[i]
            if (om.name != mm.name ||
                om.returnType != mm.returnType ||
                om.accessFlags != mm.accessFlags ||
                om.parameterTypes.map { it.toString() } != mm.parameterTypes.map { it.toString() }
            ) {
                return true
            }
            val oi = om.implementation
            val mi = if (mm is app.revanced.patcher.util.proxy.mutableTypes.MutableMethod && !mm.hasAccessedImplementation()) {
                continue
            } else {
                mm.implementation
            }
            if ((oi == null) != (mi == null)) return true
            if (oi != null && mi != null) {
                if (oi.registerCount != mi.registerCount) return true
                val oInsns = oi.instructions.toList()
                val mInsns = mi.instructions.toList()
                if (oInsns.size != mInsns.size) return true
                for (k in oInsns.indices) {
                    val a = oInsns[k]
                    val b = mInsns[k]
                    if (a.opcode != b.opcode || a.codeUnits != b.codeUnits) return true
                    val refA = (a as? ReferenceInstruction)?.reference?.toString()
                    val refB = (b as? ReferenceInstruction)?.reference?.toString()
                    if (refA != refB) return true
                    if (a is OneRegisterInstruction && b is OneRegisterInstruction && a.registerA != b.registerA) return true
                    if (a is TwoRegisterInstruction && b is TwoRegisterInstruction && a.registerB != b.registerB) return true
                    if (a is FiveRegisterInstruction && b is FiveRegisterInstruction) {
                        if (a.registerCount != b.registerCount ||
                            a.registerC != b.registerC ||
                            a.registerD != b.registerD ||
                            a.registerE != b.registerE ||
                            a.registerF != b.registerF ||
                            a.registerG != b.registerG
                        ) {
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    private fun writeZipEntryPreservingCompression(
        zos: ZipOutputStream,
        name: String,
        bytes: ByteArray,
        method: Int,
    ) {
        val entry = ZipEntry(name)
        if (method == ZipEntry.STORED) {
            entry.method = ZipEntry.STORED
            entry.size = bytes.size.toLong()
            entry.compressedSize = bytes.size.toLong()
            val crc = CRC32().apply { update(bytes) }.value
            entry.crc = crc
        } else {
            entry.method = ZipEntry.DEFLATED
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun isSignatureMetadata(name: String): Boolean {
        if (!name.startsWith("META-INF/", ignoreCase = true)) return false
        val upper = name.uppercase()
        return upper == "META-INF/MANIFEST.MF" ||
            upper.endsWith(".SF") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".EC") ||
            upper.startsWith("META-INF/SIG-")
    }

    private fun dexIndex(entryName: String): Int {
        val match = DEX_ENTRY_REGEX.matchEntire(entryName)
            ?: throw IllegalArgumentException("Invalid DEX entry name: $entryName")
        val num = match.groupValues[1]
        return if (num.isEmpty()) 1 else num.toInt()
    }

    private fun ensureDebugKeystore(keystore: File) {
        if (keystore.isFile) return
        keystore.parentFile?.mkdirs()
        val keytool = resolveKeytoolExecutable()
        val cmd = listOf(
            keytool,
            "-genkeypair",
            "-v",
            "-keystore",
            keystore.absolutePath,
            "-storepass",
            "android",
            "-alias",
            "androiddebugkey",
            "-keypass",
            "android",
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-validity",
            "10000",
            "-dname",
            "CN=Android Debug,O=Android,C=US",
        )
        runCommand(cmd, "keytool")
    }

    private fun runZipalign(buildToolsDir: File, unaligned: File, aligned: File) {
        val isWindows = isWindowsHost()
        val zipalign = File(buildToolsDir, if (isWindows) "zipalign.exe" else "zipalign")
        require(zipalign.isFile) { "Missing zipalign at ${zipalign.absolutePath}" }
        runCommand(
            listOf(zipalign.absolutePath, "-p", "-f", "4", unaligned.absolutePath, aligned.absolutePath),
            "zipalign",
        )
    }

    private fun runApkSignerSign(
        buildToolsDir: File,
        keystore: File,
        aligned: File,
        output: File,
    ) {
        val apksigner = resolveApkSignerCommand(buildToolsDir)
        runCommand(
            apksigner + listOf(
                "sign",
                "--ks",
                keystore.absolutePath,
                "--ks-pass",
                "pass:android",
                "--key-pass",
                "pass:android",
                "--ks-key-alias",
                "androiddebugkey",
                "--out",
                output.absolutePath,
                aligned.absolutePath,
            ),
            "apksigner sign",
        )
    }

    private fun runApkSignerVerify(buildToolsDir: File, apk: File) {
        val apksigner = resolveApkSignerCommand(buildToolsDir)
        runCommand(
            apksigner + listOf("verify", "--verbose", "--print-certs", apk.absolutePath),
            "apksigner verify",
        )
    }

    private fun resolveApkSignerCommand(buildToolsDir: File): List<String> {
        val isWindows = isWindowsHost()
        val bin = File(buildToolsDir, if (isWindows) "apksigner.bat" else "apksigner")
        require(bin.isFile) { "Missing apksigner at ${bin.absolutePath}" }
        return if (isWindows) listOf("cmd", "/c", bin.absolutePath) else listOf(bin.absolutePath)
    }

    private fun resolveKeytoolExecutable(): String {
        val ext = if (isWindowsHost()) "keytool.exe" else "keytool"
        val candidates = listOfNotNull(
            System.getenv("JAVA_HOME")?.takeIf { it.isNotBlank() }?.let { File(it, "bin/$ext") },
            System.getProperty("java.home")?.takeIf { it.isNotBlank() }?.let { File(it, "bin/$ext") },
            File(".toolchain/jdk-17/bin/$ext"),
        )
        return candidates.firstOrNull { it.isFile }?.absolutePath ?: ext
    }

    private fun resolveDefaultBuildToolsDir(): File {
        val sdkCandidates = buildList {
            add(File(".toolchain/android-sdk"))
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            readLocalPropertiesSdkDir()?.let { add(it) }
        }
        for (sdkDir in sdkCandidates) {
            if (!sdkDir.isDirectory) continue
            val preferred = File(sdkDir, "build-tools/35.0.0")
            if (hasRequiredBuildTools(preferred)) return preferred
            val discovered = File(sdkDir, "build-tools").listFiles()
                ?.filter { it.isDirectory && hasRequiredBuildTools(it) }
                ?.sortedWith(::compareBuildToolsDesc)
                ?.firstOrNull()
            if (discovered != null) return discovered
        }
        return File(".toolchain/android-sdk/build-tools/35.0.0")
    }

    private fun hasRequiredBuildTools(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val isWindows = isWindowsHost()
        val zipalign = File(dir, if (isWindows) "zipalign.exe" else "zipalign")
        val apksigner = File(dir, if (isWindows) "apksigner.bat" else "apksigner")
        return zipalign.isFile && apksigner.isFile
    }

    private fun readLocalPropertiesSdkDir(): File? {
        val localProps = File("local.properties")
        if (!localProps.isFile) return null
        val props = java.util.Properties()
        localProps.inputStream().use { props.load(it) }
        return props.getProperty("sdk.dir")?.takeIf { it.isNotBlank() }?.let(::File)
    }

    private fun compareBuildToolsDesc(a: File, b: File): Int {
        val pa = Regex("\\d+").findAll(a.name).map { it.value.toIntOrNull() ?: 0 }.toList()
        val pb = Regex("\\d+").findAll(b.name).map { it.value.toIntOrNull() ?: 0 }.toList()
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return vb.compareTo(va)
        }
        return b.name.compareTo(a.name)
    }

    private fun isWindowsHost(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    private fun runCommand(command: List<String>, label: String) {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()
        if (output.isNotBlank()) {
            println("[$label] $output".trimEnd())
        }
        check(exit == 0) { "$label failed with exit code $exit" }
    }
}

fun main(args: Array<String>) {
    try {
        val config = ApkPatcher.parseArgs(args)
        println("Patching ${config.inputApk.absolutePath} with ${config.rveFile.absolutePath}...")
        val (summary, report) = ApkPatcher.patchAndSign(config)

        println("Modified classes (${summary.modifiedClassTypes.size}): ${summary.modifiedClassTypes.joinToString()}")
        for (stat in summary.baseDexStats) {
            println("  Base ${stat.entryName}: classes=${stat.classCount}, methods=${stat.methodCount}/$MAX_DEX_SECTION_ENTRIES, modified=${stat.modified}")
        }
        for (stat in summary.rveDexStats) {
            println("  RVE  ${stat.entryName}: classes=${stat.classCount}, methods=${stat.methodCount}/$MAX_DEX_SECTION_ENTRIES")
        }
        println("Verified resources.arsc STORED=${report.resourcesArscStored}")
        println("Verified RVE DEX entries=${report.rveEntries}")
        for ((sig, count) in report.hookCounts) {
            println("Verified Hook [$count]: $sig")
        }
        println("Signed output APK ready: ${config.outputApk.absolutePath} (${config.outputApk.length()} bytes)")
    } catch (t: Throwable) {
        System.err.println("ERROR: ${t.message}")
        t.printStackTrace(System.err)
        exitProcess(1)
    }
}

package dev.spotifyuncensor.patcher

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.HiddenApiRestriction
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.MethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import com.android.tools.smali.dexlib2.writer.io.FileDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ApkPatcherMainTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `parseArgs parses required and optional CLI flags and rejects missing flags`() {
        val cfg = ApkPatcher.parseArgs(
            arrayOf(
                "--input", "in.apk",
                "--rve", "ext.rve",
                "--output", "out.apk",
                "--build-tools", "bt",
                "--keystore", "debug.keystore",
            ),
        )
        assertEquals("in.apk", cfg.inputApk.path)
        assertEquals("ext.rve", cfg.rveFile.path)
        assertEquals("out.apk", cfg.outputApk.path)
        assertEquals("bt", cfg.buildToolsDir.path)
        assertEquals("debug.keystore", cfg.keystoreFile.path)

        assertThrows(IllegalArgumentException::class.java) {
            ApkPatcher.parseArgs(arrayOf("--input", "in.apk"))
        }
    }

    @Test
    fun `patchDexContainerAndPackage rewrites only modified DEXes preserves STORED arsc and appends RVE cleanly`() {
        val dex1Bytes = buildDexBytes(
            listOf(
                buildRxCallSingleClass(),
                buildCoroutineCallSingleClass(),
                buildRxStreamClass(),
                buildCoroutineStreamClass(),
                buildCosmosTransportClass(),
                buildCosmosMapFuncClass(),
                buildCosmosCoroutineTransportClass(),
                buildCosmosCoroutineStreamResolveClass(),
            ),
        )
        val dex2Bytes = buildDexBytes(
            listOf(
                simpleClass("Lp/UnmodifiedDex2;", "Ljava/lang/Object;", emptyList()),
            ),
        )
        val dex8Bytes = buildDexBytes(
            listOf(
                buildAppInitClass(),
            ),
        )

        val inputApk = File(tempDir, "input.apk")
        val arscBytes = "ARSC_DUMMY_BYTES_0123456789".toByteArray(StandardCharsets.UTF_8)
        writeZip(inputApk) { zos ->
            putStored(zos, "resources.arsc", arscBytes)
            putDeflated(zos, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".toByteArray())
            putDeflated(zos, "META-INF/CERT.SF", "Signature-Version: 1.0\n".toByteArray())
            putDeflated(zos, "META-INF/CERT.RSA", byteArrayOf(1, 2, 3))
            putDeflated(zos, "classes.dex", dex1Bytes)
            putDeflated(zos, "classes2.dex", dex2Bytes)
            putDeflated(zos, "classes8.dex", dex8Bytes)
        }

        val rveDexBytes = buildDexBytes(
            listOf(
                simpleClass("Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;", "Ljava/lang/Object;", emptyList()),
                simpleClass("Ldev/spotifyuncensor/shaded/okhttp3/OkHttpClient;", "Ljava/lang/Object;", emptyList()),
            ),
        )
        val rveFile = File(tempDir, "spotify-uncensor.rve")
        writeZip(rveFile) { zos ->
            putDeflated(zos, "classes.dex", rveDexBytes)
        }

        val outApk = File(tempDir, "patched.apk")
        val summary = ApkPatcher.patchDexContainerAndPackage(inputApk, rveFile, outApk)
        assertEquals(9, summary.expectedRveStartIndex)
        assertTrue(summary.baseDexStats.first { it.entryName == "classes.dex" }.modified)
        assertTrue(!summary.baseDexStats.first { it.entryName == "classes2.dex" }.modified)
        assertTrue(summary.baseDexStats.first { it.entryName == "classes8.dex" }.modified)
        assertEquals(listOf("classes9.dex"), summary.rveDexStats.map { it.entryName })

        val report = ApkPatcher.verifyPatchedApk(outApk, expectedRveStartIndex = 9)
        assertTrue(report.resourcesArscStored)
        assertEquals(listOf("classes9.dex"), report.rveEntries)
        assertEquals(1, report.hookCounts["onApplicationCreate(Landroid/content/Context;)V"])
        assertEquals(5, report.hookCounts["onEsperantoCallSingle(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)[B"])
        assertEquals(1, report.hookCounts["startWrappedRxStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)V"])
        assertEquals(1, report.hookCounts["startWrappedCoroutineStream(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/Object;)V"])
        assertEquals(1, report.hookCounts["onCosmosResponse(Ljava/lang/Object;Ljava/lang/Object;)V"])
        assertEquals(1, report.hookCounts["startWrappedCosmosCoroutineStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"])

        ZipFile(outApk).use { zf ->
            assertEquals(ZipEntry.STORED, zf.getEntry("resources.arsc").method)
            assertNull(zf.getEntry("META-INF/MANIFEST.MF"))
            assertNull(zf.getEntry("META-INF/CERT.SF"))
            assertNull(zf.getEntry("META-INF/CERT.RSA"))
            // Unmodified classes2.dex is copied verbatim byte-for-byte
            assertArrayEquals(dex2Bytes, zf.getInputStream(zf.getEntry("classes2.dex")).use { it.readBytes() })
        }
    }

    @Test
    fun `patchDexContainerAndPackage fails on RVE class collision or unshaded third-party package`() {
        val dex1Bytes = buildDexBytes(
            listOf(
                buildAppInitClass(),
                buildRxCallSingleClass(),
                buildCoroutineCallSingleClass(),
                buildRxStreamClass(),
                buildCoroutineStreamClass(),
                buildCosmosTransportClass(),
                buildCosmosMapFuncClass(),
                buildCosmosCoroutineTransportClass(),
                buildCosmosCoroutineStreamResolveClass(),
            ),
        )
        val inputApk = File(tempDir, "base.apk")
        writeZip(inputApk) { zos ->
            putStored(zos, "resources.arsc", byteArrayOf(1, 2, 3, 4))
            putDeflated(zos, "classes.dex", dex1Bytes)
        }

        // Case 1: Collision with base APK class
        val collidingRve = File(tempDir, "colliding.rve")
        writeZip(collidingRve) { zos ->
            putDeflated(zos, "classes.dex", buildDexBytes(listOf(buildAppInitClass())))
        }
        val err1 = assertThrows(IllegalStateException::class.java) {
            ApkPatcher.patchDexContainerAndPackage(inputApk, collidingRve, File(tempDir, "out1.apk"))
        }
        assertTrue(err1.message!!.contains("collision", ignoreCase = true))

        // Case 2: Unshaded androidx.media3 in RVE
        val unshadedRve = File(tempDir, "unshaded.rve")
        writeZip(unshadedRve) { zos ->
            putDeflated(
                zos,
                "classes.dex",
                buildDexBytes(listOf(simpleClass("Landroidx/media3/exoplayer/ExoPlayer;", "Ljava/lang/Object;", emptyList()))),
            )
        }
        val err2 = assertThrows(IllegalStateException::class.java) {
            ApkPatcher.patchDexContainerAndPackage(inputApk, unshadedRve, File(tempDir, "out2.apk"))
        }
        assertTrue(err2.message!!.contains("Unshaded", ignoreCase = true))
    }

    private fun buildDexBytes(classes: List<ClassDef>): ByteArray {
        val pool = DexPool(Opcodes.getDefault())
        classes.forEach { pool.internClass(it) }
        val tmp = File.createTempFile("test_dex_", ".dex", tempDir)
        pool.writeTo(FileDataStore(tmp))
        return tmp.readBytes().also { tmp.delete() }
    }

    private fun writeZip(target: File, block: (ZipOutputStream) -> Unit) {
        ZipOutputStream(FileOutputStream(target)).use(block)
    }

    private fun putStored(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            crc = CRC32().apply { update(bytes) }.value
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun putDeflated(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        zos.putNextEntry(ZipEntry(name).apply { method = ZipEntry.DEFLATED })
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun buildAppInitClass(): ClassDef {
        val impl = MutableMethodImplementation(13).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("content_providers_on_create")))
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("application_on_create")))
            addInstruction(BuilderInstruction35c(Opcode.INVOKE_SUPER, 1, 12, 0, 0, 0, 0, dummyMethodRef("Lp/arq;", "onCreate", "V")))
            addInstruction(BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, dummyMethodRef("Landroid/os/StrictMode;", "setThreadPolicy", "V", listOf("Landroid/os/StrictMode\$ThreadPolicy;"))))
            addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        }
        return simpleClass(
            "Lp/uqg1;",
            "Lp/arq;",
            listOf(simpleMethod("Lp/uqg1;", "onCreate", emptyList(), "V", AccessFlags.PUBLIC.value or AccessFlags.FINAL.value, impl)),
        )
    }

    private fun buildRxCallSingleClass(): ClassDef {
        val impl = MutableMethodImplementation(5).apply {
            addInstruction(BuilderInstruction21c(Opcode.NEW_INSTANCE, 0, ImmutableTypeReference("Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callSingle\$1;")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_DIRECT,
                    5,
                    0,
                    1,
                    2,
                    3,
                    4,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callSingle\$1;",
                        "<init>",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeTransport;", "Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeTransport;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeTransport;",
                    "callSingle",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    "Lio/reactivex/rxjava3/core/Single;",
                    AccessFlags.PUBLIC.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCoroutineCallSingleClass(): ClassDef {
        val impl = MutableMethodImplementation(10).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("call scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    5,
                    6,
                    7,
                    8,
                    3,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;",
                        "access\$startNativeSingle",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;", "Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lcom/spotify/esperanto/esperantoimpl/SingleCallback;"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 5))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;",
                    "callSingle",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lp/g5o;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildRxStreamClass(): ClassDef {
        val impl = MutableMethodImplementation(6).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 2, ImmutableStringReference("callStream() subscription scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    0,
                    5,
                    1,
                    2,
                    4,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeTransport;",
                        "access\$handleStreamSubscription",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeTransport;", "Lio/reactivex/rxjava3/core/ObservableEmitter;", "Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callStream\$1;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeTransport\$callStream\$1;",
                    "subscribe",
                    listOf("Lio/reactivex/rxjava3/core/ObservableEmitter;"),
                    "V",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCoroutineStreamClass(): ClassDef {
        val impl = MutableMethodImplementation(12).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("call scheduled after invalidation: ")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_STATIC,
                    5,
                    2,
                    5,
                    6,
                    7,
                    11,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;",
                        "access\$startNativeStream",
                        "V",
                        listOf("Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;", "Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lcom/spotify/esperanto/esperantoimpl/StreamCallback;"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 10))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport\$callStream\$1;",
            "Lp/y3j1;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport\$callStream\$1;",
                    "invokeSuspend",
                    listOf("Ljava/lang/Object;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCosmosTransportClass(): ClassDef {
        val impl = MutableMethodImplementation(7).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("sp://esperanto/")))
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("/")))
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport;",
                    "call",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Ljava/lang/String;"),
                    "Lio/reactivex/rxjava3/core/Observable;",
                    AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCosmosMapFuncClass(): ClassDef {
        val impl = MutableMethodImplementation(6).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("Response for [")))
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("] returned with status code ")))
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport\$call\$mapFunc\$1;",
            "Lp/m4e0;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosTransport\$call\$mapFunc\$1;",
                    "invoke",
                    listOf("Lcom/spotify/cosmos/cosmos/Response;"),
                    "[B",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun buildCosmosCoroutineTransportClass(): ClassDef {
        val singleImpl = MutableMethodImplementation(7).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("POST")))
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        val streamImpl = MutableMethodImplementation(10).apply {
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport;",
            "Ljava/lang/Object;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport;",
                    "callSingle",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B", "Lp/g5o;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value,
                    singleImpl,
                ),
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport;",
                    "callStream",
                    listOf("Ljava/lang/String;", "Ljava/lang/String;", "[B"),
                    "Lp/ee50;",
                    AccessFlags.PUBLIC.value,
                    streamImpl,
                ),
            ),
        )
    }

    private fun buildCosmosCoroutineStreamResolveClass(): ClassDef {
        val impl = MutableMethodImplementation(9).apply {
            addInstruction(BuilderInstruction21c(Opcode.CONST_STRING, 6, ImmutableStringReference("SUB")))
            addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_INTERFACE,
                    3,
                    4,
                    8,
                    1,
                    0,
                    0,
                    dummyMethodRef(
                        "Lcom/spotify/esperanto/esperantocosmos/EsperantoCallbackRouter;",
                        "resolve",
                        "Lcom/spotify/cosmos/cosmos/Lifetime;",
                        listOf("Lcom/spotify/cosmos/cosmos/Request;", "Lcom/spotify/cosmos/cosmos/ResolveCallback;"),
                    ),
                ),
            )
            addInstruction(BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 8))
            addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 8))
        }
        return simpleClass(
            "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport\$callStream\$1;",
            "Lp/y3j1;",
            listOf(
                simpleMethod(
                    "Lcom/spotify/esperanto/esperantocosmos/CosmosCoroutineTransport\$callStream\$1;",
                    "invokeSuspend",
                    listOf("Ljava/lang/Object;"),
                    "Ljava/lang/Object;",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    impl,
                ),
            ),
        )
    }

    private fun simpleMethod(
        definingClass: String,
        name: String,
        paramTypes: List<String>,
        returnType: String,
        accessFlags: Int,
        implementation: MethodImplementation?,
    ): ImmutableMethod {
        val params = paramTypes.map { ImmutableMethodParameter(it, emptySet<Annotation>(), null) }
        return ImmutableMethod(
            definingClass,
            name,
            params,
            returnType,
            accessFlags,
            emptySet<Annotation>(),
            emptySet<HiddenApiRestriction>(),
            implementation,
        )
    }

    private fun simpleClass(
        type: String,
        superclass: String,
        methods: List<ImmutableMethod>,
    ): ClassDef = ImmutableClassDef(
        type,
        AccessFlags.PUBLIC.value,
        superclass,
        emptyList(),
        null,
        emptyList(),
        emptyList(),
        methods,
    )

    private fun dummyMethodRef(
        definingClass: String,
        name: String,
        returnType: String,
        params: List<String> = emptyList(),
    ) = ImmutableMethodReference(definingClass, name, params, returnType)
}

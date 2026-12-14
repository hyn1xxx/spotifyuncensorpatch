package app.revanced.patcher.util.proxy.mutableTypes

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.HiddenApiRestriction
import com.android.tools.smali.dexlib2.base.reference.BaseMethodReference
import com.android.tools.smali.dexlib2.base.reference.BaseTypeReference
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Field
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.MethodParameter

/**
 * Mutable wrapper over a `dexlib2` [Method] backed by [MutableMethodImplementation].
 */
class MutableMethod(
    val original: Method,
) : BaseMethodReference(), Method {
    private var currentAccessFlags: Int = original.accessFlags
    private var implementationInitialized: Boolean = false
    private val mutableImplementation: MutableMethodImplementation? by lazy(LazyThreadSafetyMode.NONE) {
        implementationInitialized = true
        original.implementation?.let(::MutableMethodImplementation)
    }

    fun hasAccessedImplementation(): Boolean = implementationInitialized

    override fun getDefiningClass(): String = original.definingClass

    override fun getName(): String = original.name

    override fun getParameterTypes(): List<CharSequence> = original.parameterTypes

    override fun getParameters(): List<MethodParameter> = original.parameters

    override fun getReturnType(): String = original.returnType

    override fun getAnnotations(): Set<Annotation> = original.annotations

    override fun getAccessFlags(): Int = currentAccessFlags

    fun setAccessFlags(flags: Int) {
        currentAccessFlags = flags
    }

    override fun getHiddenApiRestrictions(): Set<HiddenApiRestriction> =
        original.hiddenApiRestrictions

    override fun getImplementation(): MutableMethodImplementation? = mutableImplementation
}

/**
 * Mutable wrapper over a `dexlib2` [ClassDef] exposing mutable method and field lists.
 */
class MutableClassDef(
    val original: ClassDef,
) : BaseTypeReference(), ClassDef {
    private var currentAccessFlags: Int = original.accessFlags
    private val mutableInterfaces: MutableList<String> = original.interfaces.toMutableList()
    private val mutableFields: MutableList<Field> = original.fields.toMutableList()
    private val mutableMethods: MutableList<MutableMethod> =
        original.methods.mapTo(ArrayList()) { MutableMethod(it) }

    override fun getType(): String = original.type

    override fun getAccessFlags(): Int = currentAccessFlags

    fun setAccessFlags(flags: Int) {
        currentAccessFlags = flags
    }

    override fun getSuperclass(): String? = original.superclass

    override fun getInterfaces(): MutableList<String> = mutableInterfaces

    override fun getSourceFile(): String? = original.sourceFile

    override fun getAnnotations(): Set<Annotation> = original.annotations

    override fun getFields(): MutableList<Field> = mutableFields

    override fun getStaticFields(): Iterable<Field> =
        mutableFields.filter { (it.accessFlags and AccessFlags.STATIC.value) != 0 }

    override fun getInstanceFields(): Iterable<Field> =
        mutableFields.filter { (it.accessFlags and AccessFlags.STATIC.value) == 0 }

    override fun getMethods(): MutableList<MutableMethod> = mutableMethods

    override fun getDirectMethods(): Iterable<MutableMethod> =
        mutableMethods.filter { it.isDirectMethod() }

    override fun getVirtualMethods(): Iterable<MutableMethod> =
        mutableMethods.filter { !it.isDirectMethod() }

    private fun Method.isDirectMethod(): Boolean {
        val directMask = AccessFlags.STATIC.value or
            AccessFlags.PRIVATE.value or
            AccessFlags.CONSTRUCTOR.value
        return (accessFlags and directMask) != 0
    }
}

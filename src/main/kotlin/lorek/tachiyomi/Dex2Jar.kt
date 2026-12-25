package lorek.tachiyomi

import com.googlecode.d2j.DexConstants
import com.googlecode.d2j.DexLabel
import com.googlecode.d2j.Method
import com.googlecode.d2j.dex.Dex2jar
import com.googlecode.d2j.reader.BaseDexFileReader
import com.googlecode.d2j.reader.DexFileReader
import com.googlecode.d2j.reader.MultiDexFileReader
import com.googlecode.d2j.reader.Op
import com.googlecode.d2j.visitors.DexClassVisitor
import com.googlecode.d2j.visitors.DexCodeVisitor
import com.googlecode.d2j.visitors.DexFileVisitor
import com.googlecode.d2j.visitors.DexMethodVisitor
import com.googlecode.dex2jar.tools.BaksmaliBaseDexExceptionHandler
import io.github.oshai.kotlinlogging.KotlinLogging
import suwayomi.tachidesk.manga.impl.util.BytecodeEditor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Dex2Jar converts the code of an APK to a jar, as Suwayomi's PackageTools
 * does, mending first what R8 writes and dex2jar gets wrong.
 *
 * R8 inlines trivial constructors: `new T(…)` becomes new-instance T and a
 * call of the constructor of an ancestor A, and a constructor of T may call
 * A's instead of its superclass's; T may keep no constructor at all. Dalvik
 * accepts both. dex2jar makes the first `new A(…)`, an object of the wrong
 * class, and the JVM refuses the second. The calls are pointed back at the
 * constructor of T, or of T's superclass, and the classes between it and A
 * that lack the constructor get one that only calls their superclass's.
 *
 * dex2jar also computes the stack map frames without knowing the classes
 * of the APK, so a value that is one of several of them becomes an Object.
 * The frames are computed again, with the classes of the APK known.
 *
 * And it calls the static methods of an interface, such as the $default ones
 * of Kotlin, as those of a class, which the JVM refuses.
 */
object Dex2Jar {
    private val logger = KotlinLogging.logger {}

    /** VERSION changes when the conversion does, so that older jars are made again. */
    const val VERSION = 5

    fun convert(
        apk: File,
        jar: File,
    ) {
        val reader = Mended(MultiDexFileReader.open(apk.readBytes()))
        if (reader.fixes > 0) logger.info { "${apk.name}: mended ${reader.fixes} inlined constructors" }
        val handler = BaksmaliBaseDexExceptionHandler()
        Dex2jar
            .from(reader)
            .withExceptionHandler(handler)
            .reUseReg(false)
            .topoLogicalSort()
            .skipDebug(true)
            .optimizeSynchronized(false)
            .printIR(false)
            .noCode(false)
            .skipExceptions(false)
            .dontSanitizeNames(true)
            .computeFrames(true)
            .to(jar.toPath())
        if (handler.hasException()) {
            val log = File(jar.path + ".error.txt")
            handler.dump(log.toPath(), emptyArray())
            error("dex2jar failed, see $log")
        }
        mendClasses(jar, reader)
        BytecodeEditor.fixAndroidClasses(jar.toPath())
    }

    /** mendClasses computes the stack map frames of the classes in jar again, and mends their calls of interfaces. */
    private fun mendClasses(
        jar: File,
        classes: Mended,
    ) {
        val tmp = File(jar.path + ".frames")
        try {
            ZipOutputStream(tmp.outputStream()).use { out ->
                ZipInputStream(jar.inputStream()).use { input ->
                    generateSequence { input.nextEntry }.forEach { e ->
                        out.putNextEntry(ZipEntry(e.name))
                        if (e.name.endsWith(".class")) {
                            val cr = ClassReader(input.readBytes())
                            val cw = FrameWriter(classes)
                            cr.accept(InterfaceCalls(cw, classes), ClassReader.SKIP_FRAMES)
                            out.write(cw.toByteArray())
                        } else {
                            input.copyTo(out)
                        }
                    }
                }
            }
            check(tmp.renameTo(jar)) { "cannot write $jar" }
        } finally {
            tmp.delete()
        }
    }

    /** InterfaceCalls marks the calls that are of an interface's own methods as such. */
    private class InterfaceCalls(
        next: ClassVisitor,
        private val classes: Mended,
    ) : ClassVisitor(Opcodes.ASM9, next) {
        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor =
            object : MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                override fun visitMethodInsn(
                    opcode: Int,
                    owner: String,
                    name: String,
                    descriptor: String,
                    isInterface: Boolean,
                ) {
                    val own = opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.INVOKESPECIAL
                    super.visitMethodInsn(opcode, owner, name, descriptor, isInterface || (own && classes.isInterface(owner)))
                }
            }
    }

    private class FrameWriter(
        private val classes: Mended,
    ) : ClassWriter(COMPUTE_FRAMES) {
        override fun getCommonSuperClass(
            type1: String,
            type2: String,
        ): String {
            if (type1 == type2) return type1
            if (classes.isInterface(type1) || classes.isInterface(type2)) return "java/lang/Object"
            val ancestors = generateSequence(type1) { classes.superOf(it) }.toSet()
            return generateSequence(type2) { classes.superOf(it) }.firstOrNull { it in ancestors } ?: "java/lang/Object"
        }
    }

    /** A call of init, a constructor of an ancestor, that should be of the constructor of type. */
    private data class Inlined(
        val type: String,
        val init: Method,
    )

    private class Mended(
        private val inner: BaseDexFileReader,
    ) : BaseDexFileReader by inner {
        private val supers = HashMap<String, String?>()
        private val interfaces = HashSet<String>()
        private val inits = HashMap<String, MutableSet<String>>() // class → descriptors of its constructors
        private val found = HashSet<Inlined>()

        // The constructors to add, by class: each calls the one given, of its superclass.
        private val missing = HashMap<String, MutableMap<String, Method>>()
        val fixes: Int

        init {
            inner.accept(
                object : DexFileVisitor() {
                    override fun visit(
                        access: Int,
                        className: String,
                        superClass: String?,
                        interfaceNames: Array<out String>?,
                    ): DexClassVisitor {
                        supers[className] = superClass
                        if (access and DexConstants.ACC_INTERFACE != 0) interfaces.add(className)
                        return object : DexClassVisitor() {
                            override fun visitMethod(
                                access: Int,
                                method: Method,
                            ): DexMethodVisitor {
                                if (method.name == "<init>") inits.getOrPut(className) { HashSet() }.add(method.desc)
                                return object : DexMethodVisitor() {
                                    override fun visitCode(): DexCodeVisitor = Tracker(null, className, access, method) { found.add(it) }
                                }
                            }
                        }
                    }
                },
                DexFileReader.SKIP_DEBUG,
            )
            found.retainAll { mendable(it) }
            fixes = found.size
            for (i in found) {
                // From type up to the class of init, each class needs the constructor.
                var k = i.type
                while (k != i.init.owner && inits[k]?.contains(i.init.desc) != true) {
                    val sup = supers.getValue(k)!!
                    missing.getOrPut(k) { HashMap() }[i.init.desc] = Method(sup, "<init>", i.init.parameterTypes, "V")
                    k = sup
                }
            }
        }

        /**
         * mendable: init is of an ancestor of type, all classes between are
         * of the APK, and it takes no wide values.
         */
        private fun mendable(i: Inlined): Boolean {
            if (i.init.parameterTypes.any { it == "J" || it == "D" }) return false
            var k: String? = i.type
            while (k != null && k != i.init.owner) {
                if (k !in supers) return false
                k = supers[k]
            }
            return k != null
        }

        /** superOf is the superclass of an internal name, of the APK or of the runtime; null for Object or one unknown. */
        fun superOf(name: String): String? {
            val desc = "L$name;"
            if (desc in supers) return supers[desc]?.removePrefix("L")?.removeSuffix(";")
            return runtimeClass(name)?.superclass?.name?.replace('.', '/')
        }

        fun isInterface(name: String): Boolean = "L$name;" in interfaces || runtimeClass(name)?.isInterface == true

        private fun runtimeClass(name: String): Class<*>? =
            runCatching { Class.forName(name.replace('/', '.'), false, Dex2Jar::class.java.classLoader) }.getOrNull()

        override fun accept(visitor: DexFileVisitor) = inner.accept(mend(visitor))

        override fun accept(
            visitor: DexFileVisitor,
            config: Int,
        ) = inner.accept(mend(visitor), config)

        override fun accept(
            visitor: DexFileVisitor,
            classIdx: Int,
            config: Int,
        ) = inner.accept(mend(visitor), classIdx, config)

        private fun mend(v: DexFileVisitor): DexFileVisitor =
            object : DexFileVisitor(v) {
                override fun visit(
                    access: Int,
                    className: String,
                    superClass: String?,
                    interfaceNames: Array<out String>?,
                ): DexClassVisitor? {
                    val cv = super.visit(access, className, superClass, interfaceNames) ?: return null
                    return object : DexClassVisitor(cv) {
                        override fun visitMethod(
                            access: Int,
                            method: Method,
                        ): DexMethodVisitor? {
                            val mv = super.visitMethod(access, method) ?: return null
                            return object : DexMethodVisitor(mv) {
                                override fun visitCode(): DexCodeVisitor? = super.visitCode()?.let { Tracker(it, className, access, method, null) }
                            }
                        }

                        override fun visitEnd() {
                            missing[className]?.values?.forEach { addInit(this, className, it) }
                            super.visitEnd()
                        }
                    }
                }
            }

        /** addInit adds to type a constructor that only calls init, the constructor of its superclass. */
        private fun addInit(
            cv: DexClassVisitor,
            type: String,
            init: Method,
        ) {
            val mv = cv.visitMethod(DexConstants.ACC_PUBLIC or DexConstants.ACC_CONSTRUCTOR or DexConstants.ACC_SYNTHETIC, Method(type, "<init>", init.parameterTypes, "V")) ?: return
            mv.visitCode()?.let { code ->
                val n = 1 + init.parameterTypes.size
                code.visitRegister(n)
                code.visitMethodStmt(Op.INVOKE_DIRECT, IntArray(n) { it }, init)
                code.visitStmt0R(Op.RETURN_VOID)
                code.visitEnd()
            }
            mv.visitEnd()
        }

        /**
         * Tracker follows the new objects of a method, and this in a
         * constructor, to report (scan) or mend (convert) the constructor
         * calls on them.
         */
        private inner class Tracker(
            next: DexCodeVisitor?,
            private val owner: String,
            access: Int,
            method: Method,
            private val report: ((Inlined) -> Unit)?,
        ) : DexCodeVisitor(next) {
            private val news = HashMap<Int, String>() // register → class of the new object in it
            private val isInit = method.name == "<init>" && access and DexConstants.ACC_STATIC == 0
            private val ins = 1 + method.parameterTypes.sumOf { if (it == "J" || it == "D") 2 else 1 }
            private var self = -1 // the register of this, until its constructor is called

            override fun visitRegister(total: Int) {
                if (isInit) self = total - ins
                super.visitRegister(total)
            }

            override fun visitTypeStmt(
                op: Op,
                a: Int,
                b: Int,
                type: String,
            ) {
                if (op == Op.NEW_INSTANCE) news[a] = type
                super.visitTypeStmt(op, a, b, type)
            }

            override fun visitLabel(label: DexLabel) {
                news.clear()
                super.visitLabel(label)
            }

            override fun visitMethodStmt(
                op: Op,
                args: IntArray,
                method: Method,
            ) {
                var m = method
                if ((op == Op.INVOKE_DIRECT || op == Op.INVOKE_DIRECT_RANGE) && method.name == "<init>" && args.isNotEmpty()) {
                    val type =
                        news.remove(args[0])
                            ?: if (args[0] == self) {
                                self = -1
                                if (method.owner == owner) null else supers[owner]
                            } else {
                                null
                            }
                    if (type != null && type != method.owner) {
                        val i = Inlined(type, method)
                        if (report != null) {
                            report(i)
                        } else if (i in found) {
                            m = Method(type, "<init>", method.parameterTypes, "V")
                        }
                    }
                }
                super.visitMethodStmt(op, args, m)
            }
        }
    }
}

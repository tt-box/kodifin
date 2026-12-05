package io.github.ttbox.kodifin.cast

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.zip.ZipFile

/** Paquet des stubs datatransport (noms internes JVM). */
internal const val DATATRANSPORT = "com/google/android/datatransport/"

/** Référence à un membre (méthode, constructeur ou champ) relevée dans le bytecode. */
internal data class MemberRef(
    val owner: String,
    val name: String,
    val desc: String,
    val isStatic: Boolean,
    val isField: Boolean,
    /** Drapeau « interface » de l'appel ; null pour un champ. */
    val ownerIsInterface: Boolean?,
)

/** Ce qu'une classe référence : supertypes, membres, types, invokedynamic. */
internal class ClassInfo(
    val name: String,
    val superName: String?,
    val interfaces: List<String>,
    val isAbstractOrInterface: Boolean,
    val refs: Set<MemberRef>,
    val types: Set<String>,
    val usesInvokeDynamic: Boolean,
)

/** Lecture de bytecode (ASM) pour les tests de garde des stubs datatransport. */
internal object Bytecode {
    private val marker = DATATRANSPORT.toByteArray()

    /** Emplacement (jar ou dossier) d'où [cls] a été chargée. */
    fun location(cls: Class<*>): File =
        File(requireNotNull(cls.protectionDomain?.codeSource?.location) { "emplacement inconnu : ${cls.name}" }.toURI())

    /** Classpath de test, complété par l'emplacement des classes d'ancrage. */
    fun classpathRoots(vararg anchors: Class<*>): Set<File> =
        (System.getProperty("java.class.path").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }.map(::File) +
            anchors.map(::location))
            .filter { it.exists() }
            .map { it.canonicalFile }
            .toSet()

    /** Parcourt les classes d'un jar ou d'un dossier : (nom interne, octets). */
    fun forEachClass(root: File, action: (String, ByteArray) -> Unit) {
        if (root.isDirectory) {
            root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") && it.name != "module-info.class" }.forEach {
                action(it.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class"), it.readBytes())
            }
        } else if (root.name.endsWith(".jar")) {
            ZipFile(root).use { zip ->
                zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".class") && !it.name.startsWith("META-INF/") && !it.name.endsWith("module-info.class") }
                    .forEach { entry -> action(entry.name.removeSuffix(".class"), zip.getInputStream(entry).use { it.readBytes() }) }
            }
        }
    }

    /** Vrai si le pool de constantes mentionne le paquet datatransport (pré-filtre rapide). */
    fun mentionsDatatransport(bytes: ByteArray): Boolean {
        outer@ for (i in 0..bytes.size - marker.size) {
            for (j in marker.indices) if (bytes[i + j] != marker[j]) continue@outer
            return true
        }
        return false
    }

    fun read(bytes: ByteArray): ClassInfo {
        val refs = mutableSetOf<MemberRef>()
        val types = mutableSetOf<String>()
        var indy = false
        var name = ""
        var superName: String? = null
        var interfaces = emptyList<String>()
        var abstractOrInterface = false

        fun addType(t: Type) {
            val base = if (t.sort == Type.ARRAY) t.elementType else t
            when (base.sort) {
                Type.OBJECT -> types += base.internalName
                Type.METHOD -> { base.argumentTypes.forEach(::addType); addType(base.returnType) }
                else -> Unit
            }
        }
        fun addInternal(internal: String) = addType(Type.getObjectType(internal))
        fun addDesc(desc: String) = addType(Type.getType(desc))
        fun addHandle(h: Handle) {
            addInternal(h.owner)
            addDesc(h.desc)
            val field = h.tag <= Opcodes.H_PUTSTATIC
            val static = h.tag == Opcodes.H_GETSTATIC || h.tag == Opcodes.H_PUTSTATIC || h.tag == Opcodes.H_INVOKESTATIC
            refs += MemberRef(h.owner, h.name, h.desc, static, field, if (field) null else h.isInterface)
        }
        fun addConstant(value: Any?) {
            when (value) {
                is Type -> addType(value)
                is Handle -> addHandle(value)
            }
        }

        val methodVisitor = object : MethodVisitor(Opcodes.ASM9) {
            override fun visitMethodInsn(opcode: Int, owner: String, name: String, desc: String, itf: Boolean) {
                addInternal(owner); addDesc(desc)
                refs += MemberRef(owner, name, desc, opcode == Opcodes.INVOKESTATIC, false, itf)
            }

            override fun visitFieldInsn(opcode: Int, owner: String, name: String, desc: String) {
                addInternal(owner); addDesc(desc)
                refs += MemberRef(owner, name, desc, opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC, true, null)
            }

            override fun visitTypeInsn(opcode: Int, type: String) = addInternal(type)
            override fun visitLdcInsn(value: Any?) = addConstant(value)
            override fun visitMultiANewArrayInsn(desc: String, numDimensions: Int) = addDesc(desc)
            override fun visitTryCatchBlock(start: org.objectweb.asm.Label?, end: org.objectweb.asm.Label?, handler: org.objectweb.asm.Label?, type: String?) {
                type?.let(::addInternal)
            }

            override fun visitInvokeDynamicInsn(name: String, desc: String, bsm: Handle, vararg args: Any?) {
                indy = true
                addDesc(desc); addHandle(bsm); args.forEach(::addConstant)
            }
        }

        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visit(version: Int, access: Int, n: String, signature: String?, s: String?, i: Array<out String>?) {
                    name = n
                    superName = s
                    interfaces = i?.toList().orEmpty()
                    abstractOrInterface = access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE) != 0
                    s?.let(::addInternal)
                    interfaces.forEach(::addInternal)
                }

                override fun visitField(access: Int, n: String, desc: String, signature: String?, value: Any?): FieldVisitor? {
                    addDesc(desc)
                    return null
                }

                override fun visitMethod(access: Int, n: String, desc: String, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                    addDesc(desc)
                    exceptions?.forEach(::addInternal)
                    return methodVisitor
                }
            },
            ClassReader.SKIP_FRAMES or ClassReader.SKIP_DEBUG,
        )
        return ClassInfo(name, superName, interfaces, abstractOrInterface, refs, types, indy)
    }
}

/** Résolution façon JVM (classe, superclasses, superinterfaces) via la réflexion. */
internal object Resolve {
    fun load(internalName: String, loader: ClassLoader): Class<*>? =
        runCatching { Class.forName(internalName.replace('/', '.'), false, loader) }.getOrNull()

    private fun hierarchy(cls: Class<*>): Sequence<Class<*>> = sequence {
        val seen = mutableSetOf<Class<*>>()
        val queue = ArrayDeque(listOf(cls))
        while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            if (!seen.add(c)) continue
            yield(c)
            c.superclass?.let(queue::add)
            queue.addAll(c.interfaces)
        }
    }

    fun method(cls: Class<*>, name: String, desc: String): Method? =
        hierarchy(cls).flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == name && Type.getMethodDescriptor(it) == desc }

    fun constructor(cls: Class<*>, desc: String): Constructor<*>? =
        cls.declaredConstructors.firstOrNull { Type.getConstructorDescriptor(it) == desc }

    fun field(cls: Class<*>, name: String, desc: String): Field? =
        hierarchy(cls).flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == name && Type.getDescriptor(it.type) == desc }

    /**
     * Problème éventuel pour une référence [ref] vers les stubs, comme la JVM le signalerait à
     * l'exécution (NoSuchMethodError, IncompatibleClassChangeError, IllegalAccessError…).
     */
    fun problem(ref: MemberRef, loader: ClassLoader): String? {
        val cls = load(ref.owner, loader) ?: return "classe absente : ${ref.owner}"
        val where = "${ref.owner}.${ref.name}${if (ref.isField) " : " else ""}${ref.desc}"
        if (ref.isField) {
            val f = field(cls, ref.name, ref.desc) ?: return "champ absent : $where"
            if (Modifier.isStatic(f.modifiers) != ref.isStatic) return "champ statique attendu = ${ref.isStatic} : $where"
            if (!Modifier.isPublic(f.modifiers)) return "champ non public : $where"
            return null
        }
        if (ref.ownerIsInterface != null && ref.ownerIsInterface != cls.isInterface) {
            return "genre incompatible (interface attendue = ${ref.ownerIsInterface}) : $where"
        }
        if (ref.name == "<init>") {
            val c = constructor(cls, ref.desc) ?: return "constructeur absent : $where"
            if (Modifier.isPrivate(c.modifiers)) return "constructeur privé : $where"
            return null
        }
        val m = method(cls, ref.name, ref.desc) ?: return "méthode absente : $where"
        if (Modifier.isStatic(m.modifiers) != ref.isStatic) return "méthode statique attendue = ${ref.isStatic} : $where"
        if (!Modifier.isPublic(m.modifiers)) return "méthode non publique : $where"
        return null
    }
}

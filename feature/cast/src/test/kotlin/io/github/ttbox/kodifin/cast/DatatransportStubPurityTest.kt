package io.github.ttbox.kodifin.cast

import com.google.android.datatransport.runtime.TransportRuntime
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Vérifie la promesse « rien n'est envoyé » : les stubs ne référencent que leur propre paquet,
 * quelques types de base Java et android.content.Context. Aucun réseau, fichier, thread,
 * réflexion, ni invokedynamic. Ajouter un type ici exige de justifier qu'il ne peut rien émettre.
 */
class DatatransportStubPurityTest {
    private val allowed = setOf(
        "android/content/Context",
        "java/lang/Class",
        "java/lang/CharSequence",
        "java/lang/Deprecated",
        "java/lang/Enum",
        "java/lang/Exception",
        "java/lang/Integer",
        "java/lang/NullPointerException",
        "java/lang/Object",
        "java/lang/String",
        "java/util/Arrays",
        "java/util/Collection",
        "java/util/Collections",
        "java/util/LinkedHashSet",
        "java/util/List",
        "java/util/Objects",
        "java/util/Set",
    )

    private val stubs: List<ClassInfo> by lazy {
        val found = mutableListOf<ClassInfo>()
        Bytecode.forEachClass(Bytecode.location(TransportRuntime::class.java)) { name, bytes ->
            if (name.startsWith(DATATRANSPORT)) found += Bytecode.read(bytes)
        }
        found
    }

    @Test
    fun `les stubs sont trouves`() {
        assertTrue("Stubs introuvables : ${stubs.map { it.name }}", stubs.size >= 14)
    }

    @Test
    fun `les stubs ne referencent que des types inoffensifs`() {
        val forbidden = stubs.flatMap { info ->
            info.types.filterNot { it.startsWith(DATATRANSPORT) || it in allowed }.map { "${info.name} -> $it" }
        }
        assertTrue("Types interdits dans les stubs datatransport :\n" + forbidden.joinToString("\n"), forbidden.isEmpty())
    }

    @Test
    fun `les stubs n'utilisent pas invokedynamic`() {
        // Lambdas et concaténations dynamiques masqueraient des appels : interdits ici.
        stubs.forEach { assertFalse("invokedynamic dans ${it.name}", it.usesInvokeDynamic) }
    }
}

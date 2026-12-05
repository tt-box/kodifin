package io.github.ttbox.kodifin.cast

import com.google.android.datatransport.runtime.TransportRuntime
import com.google.android.gms.cast.framework.CastContext
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Garde-fou des mises à jour (Dependabot fusionne automatiquement) : toute référence du
 * classpath vers datatransport — SDK Cast compris — doit exister dans les stubs avec la même
 * signature JVM. Sinon l'application planterait à l'exécution (NoSuchMethodError…), et seulement
 * sur les appareils où Google active l'analytics Cast : invisible sans ce test.
 */
class DatatransportSdkCompatibilityTest {
    private val loader = javaClass.classLoader!!

    /** Classes hors stubs qui mentionnent datatransport. */
    private val users: List<ClassInfo> by lazy {
        val found = mutableListOf<ClassInfo>()
        Bytecode.classpathRoots(CastContext::class.java, TransportRuntime::class.java).forEach { root ->
            Bytecode.forEachClass(root) { name, bytes ->
                if (!name.startsWith(DATATRANSPORT) && Bytecode.mentionsDatatransport(bytes)) found += Bytecode.read(bytes)
            }
        }
        found
    }

    private val refs: Map<MemberRef, List<String>> by lazy {
        users.flatMap { info -> info.refs.filter { it.owner.startsWith(DATATRANSPORT) }.map { it to info.name } }
            .groupBy({ it.first }, { it.second })
    }

    @Test
    fun `le SDK Cast est bien analyse`() {
        // Sans cela, un classpath mal lu ferait passer les autres tests sans rien vérifier.
        assertTrue(
            "Aucune référence à TransportRuntime.initialize trouvée : lecture du SDK Cast impossible",
            refs.keys.any { it.owner == DATATRANSPORT + "runtime/TransportRuntime" && it.name == "initialize" },
        )
    }

    @Test
    fun `chaque membre reference existe dans les stubs`() {
        val problems = refs.mapNotNull { (ref, from) ->
            Resolve.problem(ref, loader)?.let { "$it (depuis ${from.distinct().joinToString()})" }
        }
        assertTrue(report(problems), problems.isEmpty())
    }

    @Test
    fun `chaque type reference existe dans les stubs`() {
        val problems = users.flatMap { info -> info.types.filter { it.startsWith(DATATRANSPORT) }.map { it to info.name } }
            .filter { (type, _) -> Resolve.load(type, loader) == null }
            .map { (type, from) -> "classe absente : $type (depuis $from)" }
            .distinct()
        assertTrue(report(problems), problems.isEmpty())
    }

    @Test
    fun `les classes du SDK implementent toutes les methodes abstraites des stubs`() {
        // Ex. : le SDK Cast implémente Transformer ; une méthode abstraite ajoutée au stub sans
        // implémentation côté SDK donnerait AbstractMethodError.
        val problems = users.filter { !it.isAbstractOrInterface }.flatMap { info ->
            val supertypes = (listOfNotNull(info.superName) + info.interfaces).filter { it.startsWith(DATATRANSPORT) }
            if (supertypes.isEmpty()) return@flatMap emptyList()
            val impl = Resolve.load(info.name, loader) ?: return@flatMap listOf("classe du SDK non chargeable : ${info.name}")
            supertypes.flatMap { st ->
                val stub = Resolve.load(st, loader) ?: return@flatMap listOf("classe absente : $st (depuis ${info.name})")
                stub.methods.filter { Modifier.isAbstract(it.modifiers) }.mapNotNull { required ->
                    val desc = org.objectweb.asm.Type.getMethodDescriptor(required)
                    val m = Resolve.method(impl, required.name, desc)
                    if (m == null || Modifier.isAbstract(m.modifiers)) "${info.name} n'implémente pas $st.${required.name}$desc" else null
                }
            }
        }
        assertTrue(report(problems), problems.isEmpty())
    }

    private fun report(problems: List<String>) =
        "Le classpath (SDK Cast…) utilise une partie de datatransport absente ou incompatible dans les stubs " +
            "de feature/cast/src/main/java/com/google/android/datatransport. Compléter les stubs (no-op, " +
            "sans réseau) puis la référence datatransport-api-*.txt :\n" + problems.joinToString("\n")
}

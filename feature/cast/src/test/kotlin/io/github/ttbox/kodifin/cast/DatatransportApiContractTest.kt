package io.github.ttbox.kodifin.cast

import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Les stubs reproduisent toute l'API publique de datatransport 5.0.0 (référence générée par
 * javap) : une future version du SDK Cast qui s'en servirait trouve déjà chaque membre.
 */
class DatatransportApiContractTest {
    private val loader = javaClass.classLoader!!

    private val lines: List<List<String>> by lazy {
        val text = requireNotNull(loader.getResourceAsStream("datatransport-api-5.0.0.txt")) { "référence absente" }
            .bufferedReader().use { it.readText() }
        text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('|') }
    }

    @Test
    fun `la reference est lue`() {
        assertTrue(lines.count { it[0] == "member" } > 70)
    }

    @Test
    fun `chaque classe a le genre d'origine`() {
        val problems = lines.filter { it[0] == "type" }.mapNotNull { (_, owner, kind) ->
            val cls = Resolve.load(owner, loader) ?: return@mapNotNull "classe absente : $owner"
            val actual = when {
                cls.isInterface -> "interface"
                cls.isEnum -> "enum"
                Modifier.isAbstract(cls.modifiers) -> "abstract"
                Modifier.isFinal(cls.modifiers) -> "final"
                else -> "class"
            }
            if (actual != kind || !Modifier.isPublic(cls.modifiers)) "$owner : $actual au lieu de $kind (public)" else null
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `chaque membre public existe avec la meme signature`() {
        val problems = lines.filter { it[0] == "member" }.mapNotNull { (_, owner, name, desc, static) ->
            val ref = MemberRef(
                owner = owner,
                name = name,
                desc = desc,
                isStatic = static.toBoolean(),
                isField = !desc.startsWith("("),
                ownerIsInterface = null,
            )
            Resolve.problem(ref, loader)
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}

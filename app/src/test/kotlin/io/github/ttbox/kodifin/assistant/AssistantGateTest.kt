package io.github.ttbox.kodifin.assistant

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AssistantGateTest {

    @Test
    fun `suit le reglage, valeur initiale comprise, et survit aux echecs`() = runTest {
        val setting = MutableStateFlow(false)
        val applied = mutableListOf<Boolean>()
        var fail = true
        val job = AssistantGate.bind(setting, { ids, on ->
            assertEquals(AssistantGate.FUNCTION_IDS, ids)
            applied += on
            if (fail) {
                fail = false
                throw IllegalStateException("index pas prêt")
            }
        }, backgroundScope)
        runCurrent()
        setting.value = true
        runCurrent()
        setting.value = true
        runCurrent()
        setting.value = false
        runCurrent()
        assertEquals(listOf(false, true, false), applied)
        job.cancel()
    }

    @Test
    fun `identifiants alignes sur le schema genere`() {
        val path = assertNotNull(System.getProperty("kodifin.appFunctionSchema"), "propriété kodifin.appFunctionSchema absente (fixée par app/build.gradle.kts)")
        val schema = File(path)
        assertTrue(schema.isFile, "schéma KSP introuvable : $schema")
        val ids = Regex("<functionId>([^<]+)</functionId>").findAll(schema.readText()).map { it.groupValues[1] }.toSet()
        assertEquals(ids, AssistantGate.FUNCTION_IDS.toSet())
        // Désactivées par défaut dans le schéma.
        assertEquals(ids.size, Regex("<enabledByDefault>false</enabledByDefault>").findAll(schema.readText()).count())
    }
}

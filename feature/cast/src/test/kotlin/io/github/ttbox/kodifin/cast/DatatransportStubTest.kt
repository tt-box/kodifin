package io.github.ttbox.kodifin.cast

import com.google.android.datatransport.Encoding
import com.google.android.datatransport.Event
import com.google.android.datatransport.EventContext
import com.google.android.datatransport.Priority
import com.google.android.datatransport.ProductData
import com.google.android.datatransport.cct.CCTDestination
import com.google.android.datatransport.runtime.TransportRuntime
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DatatransportStubTest {

    @Test
    fun `le parcours du SDK Cast fonctionne sans rien encoder`() {
        TransportRuntime.initialize(null)
        val factory = TransportRuntime.getInstance().newFactory(CCTDestination.INSTANCE)
        // Un envoi réel passerait par l'encodeur : jamais appelé, aucune charge utile n'est produite.
        val encoded = AtomicInteger()
        val transport = factory.getTransport("CAST_SENDER_SDK", String::class.java, Encoding.of("proto")) {
            encoded.incrementAndGet()
            it.toByteArray()
        }
        transport.send(Event.ofData(1, "donnee"))
        transport.send(Event.ofTelemetry(2, "telemetrie"))
        assertEquals(0, encoded.get())
        assertSame(TransportRuntime.getInstance(), TransportRuntime.getInstance())
    }

    @Test
    fun `les surcharges depreciees renvoient aussi un transport inerte`() {
        @Suppress("DEPRECATION")
        val factory = TransportRuntime.getInstance().newFactory("cct")
        assertSame(TransportRuntime.getInstance().newFactory(CCTDestination.INSTANCE), factory)
        val encoded = AtomicInteger()
        @Suppress("DEPRECATION")
        val transport = factory.getTransport("x", String::class.java) {
            encoded.incrementAndGet()
            it.toByteArray()
        }
        transport.send(Event.ofUrgent("x"))
        val results = mutableListOf<Exception?>()
        transport.schedule(Event.ofUrgent("x")) { results += it }
        assertEquals(listOf<Exception?>(null), results)
        assertEquals(0, encoded.get())
    }

    @Test
    fun `schedule signale un succes sans rien planifier`() {
        val transport = TransportRuntime.getInstance().newFactory(CCTDestination.INSTANCE)
            .getTransport("x", String::class.java, Encoding.of("proto")) { it.toByteArray() }
        val results = mutableListOf<Exception?>()
        transport.schedule(Event.ofData("x")) { results += it }
        assertEquals(listOf<Exception?>(null), results)
        transport.schedule(Event.ofData("x"), null)
    }

    @Test
    fun `les fabriques d'evenements fixent priorite, code et contexte`() {
        val product = ProductData.withProductId(42)
        val context = EventContext.builder().setPseudonymousId("p").build()

        val data = Event.ofData(7, "a", product, context)
        assertEquals(7, data.code)
        assertEquals("a", data.payload)
        assertEquals(Priority.DEFAULT, data.priority)
        assertSame(product, data.productData)
        assertSame(context, data.eventContext)

        val telemetry = Event.ofTelemetry("b")
        assertNull(telemetry.code)
        assertNull(telemetry.productData)
        assertNull(telemetry.eventContext)
        assertEquals(Priority.VERY_LOW, telemetry.priority)

        assertEquals(Priority.HIGHEST, Event.ofUrgent(1, "c", context).priority)
        assertSame(product, Event.ofTelemetry("d", product).productData)
    }

    @Test
    fun `le contexte d'evenement conserve ses valeurs`() {
        val clear = byteArrayOf(1)
        val encrypted = byteArrayOf(2)
        val context = EventContext.builder()
            .setPseudonymousId("id")
            .setExperimentIdsClear(clear)
            .setExperimentIdsEncrypted(encrypted)
            .setExperimentIdsEncryptedList(listOf(encrypted))
            .setPseudonymousIdUpdateReceiverClassName("R")
            .build()
        assertEquals("id", context.pseudonymousId)
        assertArrayEquals(clear, context.experimentIdsClear)
        assertArrayEquals(encrypted, context.experimentIdsEncrypted)
        assertEquals(1, context.experimentIdsEncryptedList.size)
        assertEquals("R", context.pseudonymousIdUpdateReceiverClassName)
        assertEquals(42, ProductData.withProductId(42).productId)
    }

    @Test
    fun `un encodage est un simple nom`() {
        assertEquals(Encoding.of("proto"), Encoding.of("proto"))
        assertEquals(Encoding.of("proto").hashCode(), Encoding.of("proto").hashCode())
        assertNotEquals(Encoding.of("proto"), Encoding.of("json"))
        assertNotEquals(Encoding.of("proto"), "proto")
        assertEquals("proto", Encoding.of("proto").name)
        assertEquals("Encoding{name=\"proto\"}", Encoding.of("proto").toString())
        assertTrue(runCatching { Encoding.of(null) }.exceptionOrNull() is NullPointerException)
    }

    @Test
    fun `la destination CCT ne contient ni point d'acces ni cle`() {
        listOf(CCTDestination.INSTANCE, CCTDestination.LEGACY_INSTANCE).forEach {
            assertNull(it.endPoint)
            assertNull(it.apiKey)
            assertNull(it.extras)
            assertEquals("cct", it.name)
            assertEquals(0, it.asByteArray().size)
        }
        assertEquals(setOf(Encoding.of("proto"), Encoding.of("json")), CCTDestination.INSTANCE.supportedEncodings)
        assertSame(CCTDestination.INSTANCE, CCTDestination.fromByteArray(byteArrayOf(1, 2)))
        val custom = CCTDestination("e", "k")
        assertEquals("e", custom.endPoint)
        assertEquals("k", custom.apiKey)
    }
}

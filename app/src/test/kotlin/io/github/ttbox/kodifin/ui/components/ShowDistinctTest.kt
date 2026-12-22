package io.github.ttbox.kodifin.ui.components

import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShowDistinctTest {
    private val offline = UiText.Raw("Non connecté")
    private val sent = UiText.Raw("Envoyé")

    @Test
    fun `a message repeated while it is shown is not queued`() = runTest {
        val channel = Channel<UiText>(Channel.UNLIMITED)
        val shown = mutableListOf<Pair<Long, UiText>>()
        val job = launch {
            showDistinct(channel.receiveAsFlow()) {
                shown += testScheduler.currentTime to it
                delay(4_000)
            }
        }
        repeat(5) { channel.send(offline) }
        channel.send(sent)
        advanceTimeBy(9_000)
        assertEquals(listOf(0L to offline, 4_000L to sent), shown)
        // Le même message, une fois disparu, s'affiche de nouveau.
        channel.send(offline)
        advanceTimeBy(5_000)
        channel.send(offline)
        channel.close()
        advanceUntilIdle()
        assertEquals(listOf(offline, sent, offline, offline), shown.map { it.second })
        job.cancel()
    }
}

package io.github.ttbox.kodifin.firetv

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private class RecordingShell : AdbShell {
    val commands = mutableListOf<String>()
    override suspend fun shell(command: String): String {
        commands += command
        return ""
    }
}

class FireTvTest {
    private val device = Device("f", "Fire TV", DeviceKind.FIRE_TV, "10.0.0.12")

    @Test
    fun `keys become input keyevent commands`() = runTest {
        val shell = RecordingShell()
        val c = FireTvController(device, shell)
        c.send(RemoteKey.SELECT)
        c.send(RemoteKey.PLAY_PAUSE)
        assertEquals(listOf("input keyevent 23", "input keyevent 85"), shell.commands)
    }

    @Test
    fun `urls are shell quoted so they cannot inject commands`() = runTest {
        val shell = RecordingShell()
        FireTvController(device, shell).playUrl("http://x/a.mp4'; reboot; echo '")
        assertEquals(
            "am start -a android.intent.action.VIEW -d 'http://x/a.mp4'\\''; reboot; echo '\\''' -t 'video/*'",
            shell.commands.single(),
        )
    }

    @Test
    fun `text spaces are encoded for input text`() = runTest {
        val shell = RecordingShell()
        FireTvController(device, shell).sendText("le film")
        assertEquals("input text 'le%sfilm'", shell.commands.single())
    }

    @Test
    fun `launchApp rejects suspicious package names with a typed error and sends nothing`() = runTest {
        val shell = RecordingShell()
        try {
            FireTvController(device, shell).launchApp("com.app; reboot")
            fail("une erreur était attendue")
        } catch (e: RemoteException) {
            assertEquals(RemoteError.InvalidAddress("com.app; reboot"), e.reason)
        }
        assertTrue(shell.commands.isEmpty())
        FireTvController(device, shell).launchApp("com.example.app")
        assertEquals("monkey -p com.example.app -c android.intent.category.LAUNCHER 1", shell.commands.single())
    }
}

class FireTvCapabilityContractTest {
    @Test
    fun `every advertised capability and key is implemented`() = runTest {
        io.github.ttbox.kodifin.testing.assertHonorsCapabilities(
            FireTvController(Device("f", "Fire TV", DeviceKind.FIRE_TV, "10.0.0.12"), RecordingShell()),
        )
    }
}

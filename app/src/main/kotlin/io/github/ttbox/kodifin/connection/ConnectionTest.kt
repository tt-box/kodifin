package io.github.ttbox.kodifin.connection

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.DescribesServer
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.forDevice
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.text.toUiText
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import kotlin.coroutines.cancellation.CancellationException

sealed interface ConnectionTestResult {
    val message: UiText

    /** À comparer avec celle du serveur. */
    val certificateSha256: String?

    data class Success(override val message: UiText, override val certificateSha256: String? = null) : ConnectionTestResult

    data class Failure(
        override val message: UiText,
        val advice: UiText? = null,
        val problem: Problem = Problem.OTHER,
        override val certificateSha256: String? = null,
    ) : ConnectionTestResult
}

/** En mode non vérifié, l'empreinte enregistrée ([DeviceOptions.TLS_PIN]) est imposée à chaque connexion. */
fun OkHttpClient.forDevice(device: Device): OkHttpClient =
    forDevice(DeviceOptions.timeoutSeconds(device), DeviceOptions.insecureTls(device), DeviceOptions.tlsPin(device))

/** Plusieurs requêtes s'enchaînent (détection, authentification, session). */
fun testTimeoutMs(device: Device): Long = DeviceOptions.timeoutSeconds(device) * 2_000L

/**
 * Sans rien enregistrer ; le contrôleur est toujours libéré. L'empreinte lue par [fingerprint] est jointe
 * au succès en mode non vérifié (« Faire confiance à ce certificat ») et à l'échec dû au certificat.
 */
suspend fun testConnection(
    device: Device,
    timeoutMs: Long = testTimeoutMs(device),
    fingerprint: suspend (Device) -> String? = { null },
    create: suspend (Device) -> RemoteController,
): ConnectionTestResult {
    val controller = try {
        create(device)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return ConnectionTestResult.Failure(e.toUiText(UiText.Res(R.string.conn_test_invalid_config)))
    }
    try {
        val description = withTimeoutOrNull(timeoutMs) {
            controller.connect()
            // Une version illisible n'invalide pas une connexion réussie.
            Described((controller as? DescribesServer)?.let { describeSafely(it) })
        }
        return if (description != null) {
            val text = description.text
                ?.let { UiText.Res(R.string.conn_test_success_described, it) }
                ?: UiText.Res(R.string.conn_test_success, device.name, device.kind.label)
            val sha = if (DeviceOptions.insecureTls(device)) safeFingerprint(fingerprint, device) else null
            ConnectionTestResult.Success(text, sha)
        } else {
            val d = timeoutDiagnosis()
            val message = UiText.Res(R.string.conn_test_timeout, device.name, d.title, (timeoutMs / 1000).toInt())
            ConnectionTestResult.Failure(message, d.advice, d.problem)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val d = diagnose(e)
        val certificateProblem = d.problem == Problem.CERTIFICATE || d.problem == Problem.CERTIFICATE_CHANGED
        val sha = if (certificateProblem) safeFingerprint(fingerprint, device) else null
        return ConnectionTestResult.Failure(d.title, d.advice, d.problem, sha)
    } finally {
        withContext(NonCancellable) {
            withTimeoutOrNull(3_000) {
                try {
                    controller.disconnect()
                } catch (_: Exception) {
                    // La connexion d'essai est abandonnée de toute façon.
                }
            }
        }
    }
}

private class Described(val text: String?)

private suspend fun describeSafely(c: DescribesServer): String? = try {
    c.serverDescription()?.takeIf { it.isNotBlank() }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

private suspend fun safeFingerprint(fingerprint: suspend (Device) -> String?, device: Device): String? = try {
    fingerprint(device)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

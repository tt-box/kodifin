package io.github.ttbox.kodifin.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import io.github.ttbox.kodifin.KodifinApp
import io.github.ttbox.kodifin.R
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Serveur lié à l'IPv4 du réseau local, service au premier plan tant qu'un fichier est partagé
 * (sinon Android coupe le serveur en arrière-plan).
 */
class AndroidLocalShare(context: Context) : LocalShare by SharedFiles(AndroidShareBackend(context))

internal class AndroidShareBackend(private val context: Context) : ShareBackend {
    private val resolver get() = context.contentResolver

    override fun takePermission(uri: String): Boolean =
        runCatching { resolver.takePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess

    override fun releasePermission(uri: String) {
        resolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    override fun describe(uri: String): DocumentInfo {
        val doc = Uri.parse(uri)
        var name: String? = null
        var size: Long? = null
        resolver.query(doc, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { name = c.getString(it) }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
            }
        }
        return DocumentInfo(name, size, resolver.getType(doc), doc.lastPathSegment)
    }

    override fun openAt(uri: String, offset: Long): InputStream? {
        val afd = resolver.openAssetFileDescriptor(Uri.parse(uri), "r") ?: return null
        if (afd.startOffset != 0L) {
            afd.close()
            return null
        }
        val stream = afd.createInputStream()
        if (stream is FileInputStream && runCatching { stream.channel.position(offset) }.isSuccess) return stream
        stream.close()
        return null
    }

    override fun openStream(uri: String): InputStream? = resolver.openInputStream(Uri.parse(uri))

    override fun networks(): List<LanCandidate> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val active = cm.activeNetwork
        // Seule liste synchrone de tous les réseaux : avec un VPN, le réseau actif est le tunnel.
        @Suppress("DEPRECATION")
        val all = cm.allNetworks.toList()
        return (listOfNotNull(active) + all.filter { it != active }).mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            LanCandidate(
                local = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                addresses = cm.getLinkProperties(network)?.linkAddresses?.map { it.address }.orEmpty(),
            )
        }
    }

    override fun startService(name: String) = LocalShareService.start(context, name)

    override fun stopService() = LocalShareService.stop(context)
}

/** Garde le serveur en vie en arrière-plan et propose « Arrêter le partage » dans sa notification. */
class LocalShareService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val share = (application as? KodifinApp)?.container?.localShare
        if (intent?.action == ACTION_STOP) {
            share?.stop()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.sys_share_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, LocalShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val name = intent?.getStringExtra(EXTRA_NAME)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(getString(R.string.sys_share_notification_title))
            .setContentText(name?.let { getString(R.string.sys_share_notification_text_named, it) } ?: getString(R.string.sys_share_notification_text))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.sys_share_stop_action), stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        pendingStarts.decrementAndGet()
        // Partage déjà terminé (lecteur qui a refusé aussitôt) : voir stop().
        if (share?.sharing?.value != true) stopSelf(startId)
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "partage"
        private const val NOTIFICATION_ID = 41
        private const val ACTION_STOP = "io.github.ttbox.kodifin.STOP_SHARE"
        private const val EXTRA_NAME = "name"

        /** Démarrages demandés dont startForeground n'a pas encore été appelé. */
        private val pendingStarts = AtomicInteger()

        fun start(context: Context, name: String) {
            val intent = Intent().setComponent(ComponentName(context, LocalShareService::class.java)).putExtra(EXTRA_NAME, name)
            pendingStarts.incrementAndGet()
            runCatching { context.startForegroundService(intent) }.onFailure { pendingStarts.decrementAndGet() }
        }

        /**
         * Android tue l'application si le service est arrêté avant son startForeground : un démarrage
         * en attente s'arrête de lui-même dans [onStartCommand].
         */
        fun stop(context: Context) {
            if (pendingStarts.get() == 0) context.stopService(Intent(context, LocalShareService::class.java))
        }
    }
}

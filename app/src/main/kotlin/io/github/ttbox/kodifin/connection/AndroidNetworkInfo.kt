package io.github.ttbox.kodifin.connection

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/** SSID visible seulement avec ACCESS_FINE_LOCATION accordée et la localisation activée ; sinon `null`. */
class AndroidNetworkInfo(context: Context) : NetworkInfo {
    private val context = context.applicationContext
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private val location = context.getSystemService(LocationManager::class.java)

    private fun wifiCapabilities(): NetworkCapabilities? {
        val caps = connectivity?.getNetworkCapabilities(connectivity.activeNetwork) ?: return null
        return caps.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
    }

    override fun isWifiConnected(): Boolean = wifiCapabilities() != null

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(): Boolean = location != null && LocationManagerCompat.isLocationEnabled(location)

    override fun canReadSsid(): Boolean = hasLocationPermission() && isLocationEnabled()

    override fun currentSsid(): String? {
        val caps = wifiCapabilities() ?: return null
        if (!hasLocationPermission()) return null
        // Android 12+ : WifiInfo porté par les capacités du réseau (SSID présent seulement si
        // l'application a la localisation) ; à défaut, API WifiManager dépréciée.
        val fromCaps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (caps.transportInfo as? WifiInfo)?.ssid
        } else {
            null
        }
        return NetworkGuard.normalizeSsid(fromCaps) ?: legacySsid()
    }

    override fun link(): NetworkLink? {
        val manager = connectivity ?: return null
        // Seule liste synchrone de tous les réseaux : avec un VPN, le réseau actif est le tunnel.
        @Suppress("DEPRECATION")
        val networks = listOfNotNull(manager.activeNetwork) + manager.allNetworks
        val local = networks.firstOrNull { network ->
            val caps = manager.getNetworkCapabilities(network)
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        } ?: return null
        val link = manager.getLinkProperties(local) ?: return null
        return NetworkLink(
            gateways = link.routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway }.filterNot { it.isAnyLocalAddress },
            addresses = link.linkAddresses.map { it.address to it.prefixLength },
            dnsServers = link.dnsServers,
            domains = link.domains,
        )
    }

    @Suppress("DEPRECATION")
    private fun legacySsid(): String? = NetworkGuard.normalizeSsid(wifi?.connectionInfo?.ssid)
}

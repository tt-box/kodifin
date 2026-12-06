package io.github.ttbox.kodifin.kodi

import io.github.ttbox.kodifin.model.UdpDatagram
import io.github.ttbox.kodifin.model.UdpDestination
import io.github.ttbox.kodifin.model.UdpOptions
import io.github.ttbox.kodifin.model.UdpSocket
import io.github.ttbox.kodifin.model.UdpSocketFactory
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * L'hôte est résolu une fois ([preferIpv4]) et le socket connecté : il remonte les erreurs ICMP, un port fermé
 * donne [java.net.PortUnreachableException] au lieu de touches perdues en silence.
 */
internal class ConnectedUdpSocketFactory(
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
) : UdpSocketFactory {
    override fun open(options: UdpOptions): UdpSocket = ConnectedUdpSocket(resolve)
}

/** Kodi n'écoute souvent qu'en IPv4 sur ce port, alors qu'un nom peut aussi résoudre en IPv6. */
internal fun preferIpv4(addresses: List<InetAddress>): InetAddress? =
    addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()

/** Les envois suivants vont directement à la première destination. */
private class ConnectedUdpSocket(private val resolve: (String) -> List<InetAddress>) : UdpSocket {
    private val socket = DatagramSocket()
    private val buffer = ByteArray(MAX_DATAGRAM)

    @Volatile private var target: UdpDestination? = null

    @Synchronized
    private fun connectTo(destination: UdpDestination) {
        if (target == destination) return
        val address = try {
            preferIpv4(resolve(destination.host))
        } catch (e: SecurityException) {
            throw IOException("Résolution refusée", e)
        } ?: throw UnknownHostException(destination.host)
        socket.connect(InetSocketAddress(address, destination.port))
        target = destination
    }

    override fun send(data: ByteArray, destination: UdpDestination) {
        connectTo(destination)
        socket.send(DatagramPacket(data, data.size))
    }

    override fun receive(timeoutMs: Int): UdpDatagram? {
        socket.soTimeout = timeoutMs.coerceAtLeast(1)
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            socket.receive(packet)
        } catch (_: SocketTimeoutException) {
            return null
        }
        return UdpDatagram(packet.data.copyOfRange(packet.offset, packet.offset + packet.length), packet.address?.hostAddress)
    }

    override fun close() = socket.close()

    companion object {
        const val MAX_DATAGRAM = 2048
    }
}

package com.qiaoyujoe.vpnhelper

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.io.Closeable
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

class UnderlyingNetworkMonitor(
    context: Context,
    private val onChange: (Profile?) -> Unit
) : Closeable {

    data class Profile(
        val network: Network,
        val dns: List<InetAddress>,
        val mtu: Int,
        val ipv6: Boolean,
        val metered: Boolean
    )

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    @Volatile private var closed = false
    @Volatile private var currentProfile: Profile? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = refresh()
        override fun onLost(network: Network) = refresh()
    }

    init {
        refresh()
        try {
            cm.registerDefaultNetworkCallback(callback)
        } catch (_: Exception) {
        }
    }

    fun current(): Profile? = currentProfile

    fun currentNetwork(): Network? = currentProfile?.network

    @Synchronized
    fun refresh() {
        if (closed) return
        val active = cm.activeNetwork
        if (active == null) {
            if (currentProfile != null) {
                currentProfile = null
                onChange(null)
            }
            return
        }
        val caps = cm.getNetworkCapabilities(active)
        val lp = cm.getLinkProperties(active)
        if (caps == null || lp == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            if (currentProfile != null) {
                currentProfile = null
                onChange(null)
            }
            return
        }
        val dns = lp.dnsServers.filter { it is Inet4Address || it is Inet6Address }.ifEmpty {
            listOf(InetAddress.getByName("223.5.5.5"), InetAddress.getByName("8.8.8.8"))
        }
        val ipv6 = lp.linkAddresses.any { it.address is Inet6Address && !it.address.isLinkLocalAddress }
        val mtu = lp.mtu.takeIf { it in 1280..1500 } ?: 1500
        val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val next = Profile(active, dns, mtu, ipv6, metered)
        if (next != currentProfile) {
            currentProfile = next
            onChange(next)
        }
    }

    override fun close() {
        closed = true
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
    }
}

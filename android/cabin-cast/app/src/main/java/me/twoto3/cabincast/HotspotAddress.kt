package me.twoto3.cabincast

import java.net.Inet4Address
import java.net.NetworkInterface

object HotspotAddress {
    fun findIpv4(): String? {
        val ranked = mutableListOf<Pair<Int, String>>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (nif in interfaces) {
            if (!nif.isUp || nif.isLoopback) continue
            val name = nif.name.lowercase()
            for (addr in nif.inetAddresses) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                val ip = addr.hostAddress ?: continue
                val score = score(name, ip)
                if (score > 0) ranked += score to ip
            }
        }
        return ranked.maxByOrNull { it.first }?.second
    }

    private fun score(name: String, ip: String): Int {
        var score = 0
        if (name.contains("ap") || name.contains("swlan") || name.contains("softap")) score += 50
        if (ip.startsWith("192.168.43.")) score += 40
        if (ip.startsWith("192.168.137.")) score += 35
        if (ip.startsWith("192.168.")) score += 10
        if (ip.startsWith("10.")) score += 5
        return score
    }
}

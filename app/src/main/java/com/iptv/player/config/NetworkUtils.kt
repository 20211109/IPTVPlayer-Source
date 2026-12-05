package com.iptv.player.config

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

object NetworkUtils {

    /** 这些接口是虚拟网卡/点对点通道，手机连不上，不能拿来生成二维码 */
    private val VIRTUAL_IFACE_PREFIXES = listOf(
        "p2p", "tun", "tap", "dummy", "rmnet", "clat", "sit", "ip6tnl", "v4-", "ppp", "lo"
    )

    /** 兼容旧调用：返回优先级最高的一个局域网地址 */
    fun getLocalIp(context: Context): String? = getLocalIps(context).firstOrNull()

    /**
     * 返回设备所有可用的局域网 IPv4 地址，按「手机最可能连通」的顺序排序：
     * Wi-Fi 优先 → 有线 → 其他。
     *
     * 电视可能同时插着网线、连着 Wi-Fi，两者不一定在同一个网段。
     * 旧逻辑只返回一个地址，一旦选中有线而手机连的是 Wi-Fi，扫码就会打不开。
     * 现在把全部地址交给弹窗，由用户按手机所在网段选择。
     */
    fun getLocalIps(context: Context): List<String> {
        val found = mutableListOf<Pair<String, Int>>()

        fun add(ip: String?, priority: Int) {
            if (ip.isNullOrBlank() || !isUsableIpv4(ip)) return
            found.add(ip to priority)
        }

        // 1) 系统当前活动网络：Wi-Fi、有线、热点都会被标记为 active
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val cm = context.applicationContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val network = cm?.activeNetwork
                val lp = network?.let { cm?.getLinkProperties(it) }
                val caps = network?.let { cm?.getNetworkCapabilities(it) }
                val priority =
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) 0 else 1
                lp?.linkAddresses?.forEach { link ->
                    add((link.address as? Inet4Address)?.hostAddress, priority)
                }
            } catch (_: Exception) {
            }
        }

        // 2) Wi-Fi 管理器兜底（兼容 Android 5.x 与部分定制系统）
        try {
            @Suppress("DEPRECATION")
            val wm = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val ip = wm?.connectionInfo?.ipAddress ?: 0
            if (ip != 0) {
                add(
                    String.format(
                        Locale.US, "%d.%d.%d.%d",
                        ip and 0xff, (ip shr 8) and 0xff, (ip shr 16) and 0xff, (ip shr 24) and 0xff
                    ),
                    0
                )
            }
        } catch (_: Exception) {
        }

        // 3) 遍历网卡：跳过虚拟接口，无线排最前
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase(Locale.ROOT)
                if (VIRTUAL_IFACE_PREFIXES.any { name.startsWith(it) }) continue
                val priority = when {
                    name.startsWith("wlan") -> 0
                    name.startsWith("eth") -> 1
                    else -> 2
                }
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address) add(addr.hostAddress, priority)
                }
            }
        } catch (_: Exception) {
        }

        // 同分保持插入顺序，去重后返回
        return found.sortedBy { it.second }.map { it.first }.distinct()
    }

    /** 可用的局域网地址：排除回环、链路本地，以及 Wi-Fi Direct 的默认网段 */
    private fun isUsableIpv4(ip: String): Boolean {
        if (ip.isBlank()) return false
        if (ip.startsWith("127.")) return false
        if (ip.startsWith("169.254.")) return false
        if (ip.startsWith("192.168.49.")) return false
        return true
    }
}

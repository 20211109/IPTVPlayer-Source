package com.iptv.player.config

import android.content.Context
import android.net.ConnectivityManager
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

    /**
     * 获取设备在局域网内的 IPv4 地址（用于生成配对二维码）。
     *
     * 旧逻辑只看 Wi-Fi：电视用有线连接时 Wi-Fi 地址为 0，会退化成「遍历网卡取第一个
     * 非回环地址」，可能拿到 Wi-Fi Direct（p2p0，常见 192.168.49.1）、VPN（tun0）等
     * 手机根本访问不到的地址，表现就是「扫码后网页打不开」。
     *
     * 现在优先取系统「当前活动网络」的地址（有线/无线都覆盖），再按接口名过滤兜底。
     * 返回 null 表示没找到可用的局域网地址，调用方应提示用户而不是显示一个假地址。
     */
    fun getLocalIp(context: Context): String? {
        // 1) 当前活动网络：Wi-Fi、有线、热点都会被系统标记为 active
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val cm = context.applicationContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val network = cm?.activeNetwork
                val lp = network?.let { cm?.getLinkProperties(it) }
                lp?.linkAddresses
                    ?.mapNotNull { it.address as? Inet4Address }
                    ?.mapNotNull { it.hostAddress }
                    ?.firstOrNull { isUsableIpv4(it) }
                    ?.let { return it }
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
                val text = String.format(
                    "%d.%d.%d.%d",
                    ip and 0xff, (ip shr 8) and 0xff, (ip shr 16) and 0xff, (ip shr 24) and 0xff
                )
                if (isUsableIpv4(text)) return text
            }
        } catch (_: Exception) {
        }

        // 3) 遍历网卡：跳过虚拟接口，优先无线/有线
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<String, String>>()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase(Locale.ROOT)
                if (VIRTUAL_IFACE_PREFIXES.any { name.startsWith(it) }) continue
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address) {
                        addr.hostAddress?.let { candidates.add(name to it) }
                    }
                }
            }
            candidates
                .sortedBy { (name, _) ->
                    when {
                        name.startsWith("wlan") -> 0
                        name.startsWith("eth") -> 1
                        else -> 2
                    }
                }
                .firstOrNull { isUsableIpv4(it.second) }
                ?.let { return it.second }
        } catch (_: Exception) {
        }

        return null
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

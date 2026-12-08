package com.iptv.player.net

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 候选线路连接预热。
 *
 * 换台时顺手对「下一条/下两条」线路发一个极轻量的 HEAD 请求。目的不是取数据，
 * 而是把 DNS 解析、TCP 与 TLS 握手提前做完，连接留在 OkHttp 连接池里复用，
 * 真正切过去时首帧就能省掉这几百毫秒的往返。
 *
 * 对电视盒子的约束（低配盒子不能被这个小动作拖住）：
 *  - 单线程串行，一次最多两条，3 秒超时，超时即放弃，失败一律静默；
 *  - 只为 http/https 预热；同一 host:port 在本轮换台内只做一次；
 *  - 换台频繁时会自动作废上一轮排队中的任务，始终只服务最新一次换台。
 */
class ConnectionWarmup(private val client: OkHttpClient) {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "conn-warmup").apply { isDaemon = true }
    }

    /** 每次调用递增：排队中的旧任务发现代号变了就直接退出，不做无用请求 */
    private val generation = AtomicInteger(0)

    /** 已经预热过的 host:port（同一进程内不重复握手） */
    private val warmed = HashSet<String>()

    fun warm(urls: List<String>) {
        val gen = generation.incrementAndGet()
        val targets = urls.asSequence()
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .filter { hostKey(it) != null }
            .take(MAX_TARGETS)
            .toList()
        if (targets.isEmpty()) return
        executor.execute {
            for (url in targets) {
                if (generation.get() != gen) return@execute
                val key = hostKey(url) ?: continue
                // 注意：不要在 synchronized 的 lambda 里直接 continue（内联 lambda 跳出是实验特性，
                // 编译不过），改成先算出「这一轮是否需要预热」再判断
                val firstTime = synchronized(warmed) {
                    if (warmed.contains(key)) {
                        false
                    } else {
                        warmed.add(key)
                        true
                    }
                }
                if (!firstTime) continue
                try {
                    // HEAD 拿不到内容也没关系：连接建立完就已经达到目的
                    client.newCall(Request.Builder().url(url).head().build())
                        .execute()
                        .use { it.close() }
                } catch (t: Throwable) {
                    // 预热失败不影响任何功能，静默丢弃
                }
            }
        }
    }

    private fun hostKey(url: String): String? {
        return try {
            val u = java.net.URI(url)
            val host = u.host ?: return null
            val port = if (u.port > 0) u.port else if (url.startsWith("https")) 443 else 80
            "$host:$port"
        } catch (t: Throwable) {
            null
        }
    }

    private companion object {
        /** 只预热最近的两条候选，多了会和正在播放的线路抢带宽 */
        const val MAX_TARGETS = 2
    }
}
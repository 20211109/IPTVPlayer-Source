package com.iptv.player.config

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** 根据订阅地址下载播放列表文本；若输入本身是文本内容则原样返回 */
object PlaylistLoader {
    /** 上次构建客户端时的证书策略快照：策略变了必须重建，否则设置页改了「忽略证书校验」不生效 */
    @Volatile
    private var insecureSnapshot: Boolean? = null

    @Volatile
    private var cachedClient: OkHttpClient? = null

    /**
     * 复用同一个客户端（v1.231）。
     *
     * 原先是 `private val client get() = HttpCompat.clientBuilder()...build()`，
     * 每次 load() 都新建一个 OkHttpClient：连接池、Dispatcher 线程池、路由数据库
     * 各建一套，旧的要等 GC 才回收。定时刷新多份订阅源时这个开销会被放大，
     * 表现为刷新期间多出一批闲置线程。现在只建一次，证书策略变化时才重建。
     */
    private val client: OkHttpClient
        get() {
            val insecure = HttpCompat.allowInsecureTls
            cachedClient?.let { if (insecureSnapshot == insecure) return it }
            synchronized(this) {
                val existing = cachedClient
                if (existing != null && insecureSnapshot == insecure) return existing
                val built = HttpCompat.clientBuilder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .build()
                insecureSnapshot = insecure
                cachedClient = built
                return built
            }
        }

    suspend fun load(input: String, isUrl: Boolean): Result<String> = withContext(Dispatchers.IO) {
        if (!isUrl) {
            return@withContext if (input.contains("#EXTM3U", ignoreCase = true) ||
                input.contains("#EXTINF", ignoreCase = true)) {
                Result.success(input)
            } else {
                Result.failure(IllegalArgumentException("文本中未找到 M3U 标记"))
            }
        }
        try {
            val req = Request.Builder()
                .url(input)
                .header("User-Agent", "VLC/3.0.18 LibVLC/3.0.18")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Result.failure(IllegalStateException("HTTP ${resp.code}"))
                } else {
                    val text = resp.body?.string().orEmpty()
                    if (text.isBlank()) Result.failure(IllegalStateException("内容为空"))
                    else Result.success(text)
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

package com.iptv.player.player

import android.os.Handler
import android.os.Looper
import com.iptv.player.config.HttpCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 判断一个直播地址该按 HLS 还是普通渐进式流交给 Media3（P2-7）。
 *
 * 为什么需要它：`DefaultMediaSourceFactory` 靠 `Util.inferContentTypeForUriAndMimeType`
 * 猜类型，只认 `.m3u8` 后缀。聚合源里大量存在 `/live/index?type=1`、`/hls/8/ch001`
 * 这类**没有扩展名**的 HLS 地址，会被当成渐进式流去下载解析，表现为
 * 「线路明明能播、播放器却报解析错误」。
 *
 * 判定顺序（从便宜到贵）：
 *  1. 地址里带 `.m3u8` → 直接 HLS，不发任何请求；
 *  2. `/rtp/`、rtsp/udp/rtmp 协议、已知非 HLS 后缀（mp4/flv/ts…）→ 渐进式；
 *  3. 其余无扩展名地址 → 起播前做一次轻量探测（HEAD，必要时 Range GET 1KB），
 *     看 `Content-Type: application/vnd.apple.mpegurl` 或首部 `#EXTM3U`；
 *  4. 探测结论按 URL 缓存，重连/换源不再重复请求；
 *  5. 探测失败（超时、5xx、非 HTTP 200）不写永久缓存，按 HLS 兜底播放，
 *     并在 [FALLBACK_TTL_MS] 后允许重新探测 —— 不把未知源直接判死。
 *
 * 线程约束：[resolve] 可在任意线程调用且绝不阻塞（只查内存）；
 * [probeAsync] 的回调固定在主线程。
 */
object SourceKindResolver {

    enum class Kind {
        /** 按 HLS 解析：显式设置 APPLICATION_M3U8 */
        HLS,

        /** 按渐进式流解析：不设 mimeType，交给 Media3 默认推断 */
        PROGRESSIVE,

        /** 后缀看不出、也还没探测过：调用方应先探测再起播 */
        UNKNOWN
    }

    /** 探测失败后的兜底有效期：这段时间内直接按 HLS 播，不再重复发探测请求 */
    private const val FALLBACK_TTL_MS = 5 * 60 * 1000L

    /** 探测请求的 UA：很多源只放行常见播放器 */
    private const val UA = "VLC/3.0.18 LibVLC/3.0.18"

    /** 明确不是 HLS 的后缀。注意 .mpd 是 DASH，同样不该按 HLS 处理 */
    private val NON_HLS_EXTS = setOf(
        "mp4", "m4v", "flv", "ts", "mkv", "avi", "mov", "wmv", "webm",
        "mp3", "m4a", "aac", "wav", "ogg", "flac", "mpd",
        "jpg", "jpeg", "png", "gif"
    )

    /** 探测成功的结论：url -> 是否 HLS。确认过的结论不会过期（同一地址类型稳定） */
    private val confirmed = ConcurrentHashMap<String, Boolean>()

    /** 探测失败的时间戳：只用于「短时间内不重复探测」，不做永久结论 */
    private val fallbackAt = ConcurrentHashMap<String, Long>()

    /** 正在探测中的地址，避免同一地址被并发探测多次 */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    private val mainHandler = Handler(Looper.getMainLooper())

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "url-kind-probe").apply { isDaemon = true }
    }

    @Volatile
    private var insecureSnapshot: Boolean? = null

    @Volatile
    private var cachedClient: OkHttpClient? = null

    /** 探测专用客户端：超时压得很短，失败就快速兜底，绝不拖慢起播 */
    private fun client(): OkHttpClient {
        val insecure = HttpCompat.allowInsecureTls
        cachedClient?.let { if (insecureSnapshot == insecure) return it }
        synchronized(this) {
            val existing = cachedClient
            if (existing != null && insecureSnapshot == insecure) return existing
            val built = HttpCompat.clientBuilder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .callTimeout(4, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
            insecureSnapshot = insecure
            cachedClient = built
            return built
        }
    }

    /** 只查内存，不阻塞。返回 UNKNOWN 表示「需要先探测」 */
    fun resolve(url: String): Kind {
        classifyByUrl(url)?.let { return it }
        confirmed[url]?.let { return if (it) Kind.HLS else Kind.PROGRESSIVE }
        val failedAt = fallbackAt[url]
        if (failedAt != null && System.currentTimeMillis() - failedAt < FALLBACK_TTL_MS) {
            // 探测失败过的地址：按 HLS 兜底，别让用户卡在「探测中」
            return Kind.HLS
        }
        return Kind.UNKNOWN
    }

    /**
     * 异步探测。回调一定会在主线程被调用一次（成功、失败、线程池拒绝都算），
     * 参数是「是否按 HLS 处理」，失败时给 true（兜底按 HLS）。
     */
    fun probeAsync(url: String, onResult: (Boolean) -> Unit) {
        confirmed[url]?.let { cached ->
            mainHandler.post { onResult(cached) }
            return
        }
        if (!inFlight.add(url)) {
            // 同一地址已有探测在跑：不复用别人的回调（归属会乱），直接按兜底走
            mainHandler.post { onResult(true) }
            return
        }
        try {
            executor.execute {
                val result = try {
                    probeBlocking(url)
                } catch (t: Throwable) {
                    null
                }
                inFlight.remove(url)
                if (result != null) {
                    confirmed[url] = result
                } else {
                    fallbackAt[url] = System.currentTimeMillis()
                }
                val answer = result ?: true
                mainHandler.post { onResult(answer) }
            }
        } catch (t: Throwable) {
            // 线程池已关闭之类：不能把画面卡死，按兜底继续
            inFlight.remove(url)
            mainHandler.post { onResult(true) }
        }
    }

    // ---------------- 内部实现 ----------------

    /** 纯后缀/协议判定；返回 null 表示「从 URL 看不出来，需要探测」 */
    private fun classifyByUrl(url: String): Kind? {
        val u = url.trim().lowercase()
        if (u.isEmpty()) return null
        if (u.contains(".m3u8")) return Kind.HLS
        if (u.contains("/rtp/")) return Kind.PROGRESSIVE
        if (u.startsWith("rtsp://") || u.startsWith("udp://") || u.startsWith("rtmp://")) {
            return Kind.PROGRESSIVE
        }
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            // 本地文件路径等：不可能是 HLS 清单
            return Kind.PROGRESSIVE
        }
        // 只看最后一段路径的文件名，避免把主机里的点（1.2.3.4）当成扩展名分隔符
        val path = u.substringBefore('?').substringBefore('#')
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return null
        val ext = name.substring(dot + 1)
        return if (ext in NON_HLS_EXTS) Kind.PROGRESSIVE else null
    }

    /** 先 HEAD，拿不到结论再 Range GET 抓首部 */
    private fun probeBlocking(url: String): Boolean? {
        tryHead(url)?.let { return it }
        return tryRange(url)
    }

    private fun tryHead(url: String): Boolean? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .head()
            .build()
        return try {
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // 405/501 = 服务器不支持 HEAD；403/404 也可能是对 HEAD 的歧视性拒绝
                    // 这些情况都不能当成「不是 HLS」，改用 Range GET 再确认一次
                    null
                } else {
                    val ct = resp.header("Content-Type").orEmpty().lowercase()
                    when {
                        ct.contains("mpegurl") -> true
                        ct.contains("video/") || ct.contains("audio/") -> false
                        ct.contains("octet-stream") -> false
                        else -> null
                    }
                }
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun tryRange(url: String): Boolean? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            // 只要前 1KB：HLS 清单的 #EXTM3U 一定在最前面，不必把整个文件拉下来
            .header("Range", "bytes=0-1023")
            .build()
        return try {
            client().newCall(req).execute().use { resp ->
                // 非 2xx 一律算「探测不出结论」：不能因为一次 5xx 就把地址永久记成非 HLS
                if (!resp.isSuccessful) return null
                // peekBody 不会消费原始流，且最多读 1KB，不会因为服务器忽略 Range 而拉整部影片
                val head = resp.peekBody(1024L).string()
                // 有的清单前面带 BOM 或空行，所以只要求「前 1KB 内出现 #EXTM3U」
                head.contains("#EXTM3U")
            }
        } catch (t: Throwable) {
            null
        }
    }
}

package com.iptv.player.player

import com.iptv.player.config.HttpCompat
import com.iptv.player.data.Source
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 播放质量回传：把每次「起播尝试」的结果 POST 回订阅服务端，供控制台统计线路质量。
 *
 * 只对订阅列表生效——需要 M3U 里的 `stream-id` 与列表地址里的 `/sub/{token}/`，
 * 用户手工粘贴的普通 M3U 没有这两个信息，直接跳过。
 *
 * 取舍：
 *  - 全部走后台单线程 + 短超时，失败了就丢掉：上报是附加能力，绝不允许影响播放；
 *  - 本地再做一次限频（服务端每分钟 60 次），避免弱网/反复重连时把请求堆成风暴；
 *  - 同一会话只报一次由调用方保证（session 字段供服务端去重）。
 */
object QualityReporter {

    private const val REPORT_PATH = "/api/v1/playback/report"

    /** 每分钟最多发这么多条，比服务端的 60 次留足余量 */
    private const val MAX_PER_MINUTE = 20
    private const val RATE_WINDOW_MS = 60_000L

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * 是否允许上报。由播放器初始化时注入「设置里那个开关」的读取逻辑，
     * 关掉后连请求都不发（不是发出去再被服务端忽略）。
     */
    @Volatile
    var enabledProvider: () -> Boolean = { true }

    /**
     * 服务端回执里带 `refresh` 时回调：说明本地订阅里的线路 id 已经对不上了
     * （服务端已剔除该线路/删源/换号），需要立刻重新下载订阅列表。
     * 回调在后台线程触发，调用方自己切主线程。
     */
    @Volatile
    var onStaleSubscription: (() -> Unit)? = null

    /** 订阅过期提示的最小间隔：同一时刻连续失败只刷新一次，20 秒足够避免请求风暴 */
    private const val STALE_NOTIFY_GAP_MS = 20_000L

    /** 10 分钟内自动刷新上限：防止极端情况下反复失败把服务端和网络打满 */
    private const val STALE_NOTIFY_WINDOW_MS = 10 * 60_000L
    private const val STALE_NOTIFY_LIMIT = 6

    @Volatile
    private var lastStaleNotifyAt = 0L

    /** 最近 10 分钟内的自动刷新时刻，用于整体限频 */
    private val staleNotifyAt = mutableListOf<Long>()

    /** 单线程队列：保证上报顺序、不占用主线程，也不会并发打满连接 */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "quality-report").apply { isDaemon = true }
    }

    private val client by lazy {
        HttpCompat.clientBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    /** 最近一分钟内的发送时刻，用于本地限频 */
    private val sentAt = mutableListOf<Long>()

    /**
     * 上报一次播放结果。
     *
     * @param ok 成功 = 出过画面且观看时长达到门槛；失败 = 本次尝试一直没出画面
     * @param ffMs 首帧耗时（毫秒），-1 表示没出过画面
     * @param stalls 本次尝试里的重连（卡顿）次数
     * @param watchS 观看时长（秒）
     * @param session 本次起播会话标识，服务端按「会话 + 线路」去重
     * @param caps 设备/线路解码能力标记：hevc / h264 / unknown
     * @param reason 失败/卡顿原因码：timeout / http_403 / segment_missing / decode / stall 等
     */
    fun report(
        source: Source,
        ok: Boolean,
        ffMs: Long,
        stalls: Int,
        watchS: Long,
        session: String,
        caps: String,
        reason: String = ""
    ) {
        val streamId = source.streamId.toIntOrNull() ?: return
        val base = source.reportBase.trimEnd('/')
        val token = source.reportToken
        if (base.isBlank() || token.isBlank()) return
        if (!enabledProvider()) return
        if (!allowSend(System.currentTimeMillis())) return

        val body = try {
            JSONObject().apply {
                // 令牌只发哈希：服务端按 token_hash 反查订阅，库里和日志里都不会出现明文令牌
                put("token", sha256Hex(token))
                put("stream_id", streamId)
                put("ok", ok)
                // 没出画面时首帧耗时无意义，显式给 null，别让服务端把 -1 当数据统计
                put("ff_ms", if (ffMs >= 0) ffMs else JSONObject.NULL)
                put("stalls", stalls)
                put("watch_s", watchS)
                put("caps", caps)
                put("session", session)
                // 原因码：老服务端不认识这个字段会忽略，不影响原有统计
                if (reason.isNotBlank()) put("reason", reason)
            }.toString()
        } catch (t: Throwable) {
            return
        }

        val url = base + REPORT_PATH
        executor.execute { post(url, body) }
    }

    private fun post(url: String, body: String) {
        try {
            val request = Request.Builder()
                .url(url)
                .post(body.toRequestBody(jsonType))
                .build()
            client.newCall(request).execute().use { response ->
                // 服务端可能回 {"ok":true,"refresh":true} 表示这份订阅已经过期
                val text = try {
                    response.body?.string().orEmpty()
                } catch (t: Throwable) {
                    ""
                }
                if (text.contains("\"refresh\"")) {
                    val stale = try {
                        JSONObject(text).optBoolean("refresh", false)
                    } catch (t: Throwable) {
                        false
                    }
                    if (stale) notifyStaleSubscription()
                }
            }
        } catch (t: Throwable) {
            // 网络不可用、地址不通都属于正常情况，静默忽略
        }
    }

    /** 订阅已过期：通知调用方重新下载列表（20 秒内最多一次，10 分钟内最多 6 次） */
    private fun notifyStaleSubscription() {
        val now = System.currentTimeMillis()
        synchronized(sentAt) {
            if (now - lastStaleNotifyAt < STALE_NOTIFY_GAP_MS) return
            staleNotifyAt.removeAll { now - it > STALE_NOTIFY_WINDOW_MS }
            if (staleNotifyAt.size >= STALE_NOTIFY_LIMIT) return
            lastStaleNotifyAt = now
            staleNotifyAt.add(now)
        }
        onStaleSubscription?.invoke()
    }

    /** 本地限频：一分钟内超过上限就放弃这次上报 */
    private fun allowSend(now: Long): Boolean {
        synchronized(sentAt) {
            sentAt.removeAll { now - it > RATE_WINDOW_MS }
            if (sentAt.size >= MAX_PER_MINUTE) return false
            sentAt.add(now)
        }
        return true
    }

    /** 令牌哈希：64 位小写十六进制。服务端据此反查订阅，库里不落明文令牌 */
    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) hex.append("%02x".format(b))
        return hex.toString()
    }
}
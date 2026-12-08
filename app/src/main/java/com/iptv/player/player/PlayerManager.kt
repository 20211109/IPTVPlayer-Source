package com.iptv.player.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.iptv.player.config.HttpCompat
import com.iptv.player.config.HlsPlaylistCleanInterceptor
import com.iptv.player.data.Channel
import com.iptv.player.data.Source
import com.iptv.player.net.ConnectionWarmup
import okhttp3.OkHttpClient
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import java.util.concurrent.TimeUnit

/** 当前选中轨道的静态信息，供播放页信息层展示 */
data class PlaybackTrackInfo(
    val width: Int,
    val height: Int,
    val videoMime: String?,
    val audioMime: String?,
    val bitrate: Long
) {
    /** 信息层单行文案，例如「1920×1080 · H.264 · AAC · 4200 Kbps」 */
    fun summary(): String {
        val parts = mutableListOf<String>()
        if (width > 0 && height > 0) parts.add("${width}×${height}")
        codecShortName(videoMime)?.let { parts.add(it) }
        codecShortName(audioMime)?.let { parts.add(it) }
        if (bitrate > 0) parts.add("${bitrate / 1000} Kbps")
        return parts.joinToString(" · ")
    }
}

/** 把 mime 转成用户能看懂的编码短名；未知编码回退成 mime 的后半段 */
internal fun codecShortName(mime: String?): String? {
    if (mime.isNullOrBlank()) return null
    return when {
        mime.contains("avc", true) || mime.contains("h264", true) -> "H.264"
        mime.contains("hevc", true) || mime.contains("h265", true) -> "H.265"
        mime.contains("av01", true) -> "AV1"
        mime.contains("vp9", true) -> "VP9"
        mime.contains("vp8", true) -> "VP8"
        mime.contains("mpeg2", true) -> "MPEG-2"
        mime.contains("eac3", true) || mime.contains("e-ac-3", true) -> "E-AC-3"
        mime.contains("ac-3", true) || mime.contains("ac3", true) -> "AC-3"
        mime.contains("mp4a", true) || mime.contains("aac", true) -> "AAC"
        mime.contains("mpeg-l2", true) || mime.contains("mp2", true) -> "MP2"
        mime.contains("opus", true) -> "Opus"
        mime.contains("flac", true) -> "FLAC"
        mime.contains("webvtt", true) -> "WebVTT"
        mime.contains("subrip", true) || mime.contains("srt", true) -> "SRT"
        else -> mime.substringAfterLast('/').uppercase(java.util.Locale.ROOT)
    }
}

/** 可选的音轨 / 字幕轨（播放页轨道选择弹窗的列表项） */
data class TrackChoice(
    val label: String,
    val language: String?,
    val groupIndex: Int,
    val trackIndex: Int,
    val selected: Boolean
)

/**
 * 播放管理器（v1.9 起采用「锁台优先」策略）：
 *
 * - 起播阶段（当前线路从未成功出过画面）连不上，才按顺序切到下一条线路。
 * - 一旦某条线路成功播放过，就锁定这条线路：偶发错误、抖动只在【原线路】重连，
 *   绝不因为一个分片失败就把画面切走。
 * - 但「锁台」不等于永远不换：持续缓冲（硬卡死）或短时间内反复卡顿，
 *   说明这条线路已经撑不住直播了，此时走 [switchToNextSourceOnStall] 换线，
 *   并带冷却与「所有线路都试过」的熔断，避免两条线路来回跳。
 * - 自动切源的冷却判断必须显式处理「从未切换过」的初始状态，否则第一次错误
 *   会绕过冷却立刻切源。
 */
class PlayerManager(
    context: Context,
    private val bufferMinMs: Int = 5000,
    private val bufferMaxMs: Int = 15000,
    private val bufferForPlaybackMs: Int = 1000,
    private val bufferForPlaybackAfterRebufferMs: Int = 2000,
    /**
     * 直播延迟（毫秒）：播放点落后直播边缘多远。
     *
     * 这是「进度条缓冲追不上、看着看着卡一下」最直接的旋钮。贴边播放时手里只有
     * 一两秒库存，分片下载慢一档就立刻断粮；往后站十几秒，等于常备两三个分片，
     * 靠库存把抖动顶过去。0 = 交给播放器自动（Media3 默认约 3 个分片）。
     */
    private val liveDelayMs: Int = 0,
    private val switchCooldownMs: Long = 8000L,
    /** 解码器优先策略：auto 自动 / hardware 硬解优先 / software 软解优先 */
    private val decoderPriority: String = "auto"
) {

    companion object {
        /**
         * FFmpeg 视频软解降载参数（对应 AVCodecContext 的 skip_frame / skip_loop_filter / lowres）。
         *
         * 小米盒子4 是 Amlogic S905L（4×Cortex-A53 @1.5GHz），纯软解 1080p H.265 跑不动。
         * 这三个参数是「能解」和「能流畅播」之间的差别：
         *  - skipFrame：只丢弃非参考帧（不参与后续预测的 B 帧），画质损失最小；
         *  - skipLoopFilter：跳过环路滤波，省 10~20% 解码时间，边缘细节略糊；
         *  - lowres：半分辨率解码（宽高各减半），负载降到约 1/4，只给「用户主动选软解」档用。
         */
        private const val FFMPEG_SKIP_FRAME_NONREF = 8
        private const val FFMPEG_SKIP_LOOP_FILTER_ALL = 48
        private const val FFMPEG_LOWRES_HALF = 1
        /** 与 media3 DefaultRenderersFactory 的默认值保持一致 */
        private const val MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY = 10

        /**
         * 起播阶段给每条线路的最短起播窗口下限。
         *
         * 实际窗口取 `max(该值, 设置里的「切源冷却」)`。此前这里写死 4 秒，
         * 而一条新线路从建连、拉清单、攒首帧通常要 5~10 秒：源 2 还没出画就被
         * 一次可恢复错误切走，于是「自动换源永远播不了、手动切过去却能播」。
         */
        private const val MIN_STARTUP_GRACE_MS = 8_000L
        /** 距上次重连超过该时长，视为新一轮观看，重置重连次数 */
        private const val RECONNECT_RESET_WINDOW_MS = 60_000L
        /** 分片 404 的计数窗口：窗口内连续出现才逐级升级恢复方式 */
        private const val SILENT404_WINDOW_MS = 30_000L
        /** 同一次 404 会被重复回调多次，短间隔内只恢复一次，避免恢复风暴 */
        private const val SILENT404_MIN_INTERVAL_MS = 700L
        /**
         * 卡死判定：进度静止超过该时长才视为卡死。
         * 直播正常播放时进度一定在走，所以这是唯一可靠的判据；
         * 15 秒是为了吸收弱源「一个分片要拉十几秒」的正常抖动，避免误判后反复恢复。
         */
        private const val FREEZE_TIMEOUT_MS = 15_000L
        /** 卡死巡检间隔 */
        private const val FREEZE_CHECK_INTERVAL_MS = 3_000L
        /** 播放点离直播边缘小于该值就算「贴边」，再往前就没有分片可播了 */
        private const val EDGE_MIN_OFFSET_MS = 3_000L
        /** 贴边时退回到离边缘多远：8 秒约等于一个半 6 秒分片 */
        private const val EDGE_TARGET_OFFSET_MS = 8_000L
        /** 两次贴边退避的最小间隔，避免在边缘反复 seek */
        private const val EDGE_NUDGE_COOLDOWN_MS = 12_000L
        /**
         * 起播看门狗：每次切换线路后这么久还没出画面，就判定这条线路无响应，自动换下一条。
         * 首轮 12 秒快速换线，所有线路试过一轮后的重试轮放宽到 20 秒，给弱源留余量。
         */
        private const val START_TIMEOUT_FIRST_MS = 12_000L
        private const val START_TIMEOUT_RETRY_MS = 20_000L
        /** 所有线路都试过仍失败时，最多重新尝试几轮：既不轻易放弃，也不会死循环 */
        private const val MAX_STARTUP_ROUNDS = 2
        /**
         * 音频巡检延迟：出画后等这么久再检查音频轨。
         * Media3 遇到设备没有解码器的音频编码（AC-3/E-AC-3/MP2 等）时，会把该音轨标记为
         * 不支持并静默跳过——既不报错也不出声，只靠 onPlayerError 永远等不到，必须主动巡检。
         * 取 1.2 秒：既给 HLS 首段留出解析音轨的时间，又不会让用户听太久无声画面。
         */
        private const val AUDIO_CHECK_DELAY_MS = 1_200L

        /**
         * 无扩展名地址的探测超时。
         *
         * 探测请求本身有 4 秒 callTimeout，这里再留 2 秒余量：万一探测线程异常、
         * 回调丢了，也不能让画面一直停在上一台。超时后按 HLS 兜底继续起播。
         */
        private const val PROBE_TIMEOUT_MS = 6_000L
    }

    val player: ExoPlayer
    private lateinit var bandwidthMeter: DefaultBandwidthMeter
    /** 轨道选择器：手动选音轨/字幕时需要改写选择覆盖 */
    private lateinit var trackSelector: DefaultTrackSelector
    private var currentChannel: Channel? = null
    private var currentSourceIndex = -1
    /** 线路健康度：按历史起播成功/失败排序候选线路，坏线路自动靠后 */
    private val health = SourceHealthStore(context)
    /** 频道级记忆：上次真正播成功的是哪条线路（按 URL 摘要记，重排/删源都不受影响） */
    private val sourceMemory = SourceMemoryStore(context)
    private val triedIndices = mutableSetOf<Int>()

    /** 当前线路是否已经成功出过画面。true = 锁台，禁止一切自动换线路 */
    private var hasEverPlayed = false

    /** 当前线路的重连次数与上次重连时间 */
    private var reconnectAttempts = 0
    private var lastReconnectMs = 0L

    /** 当前 MediaItem，原线路重连时复用 */
    private var currentMediaItem: MediaItem? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val reconnectRunnable = Runnable { performReconnect() }

    // ---------------- 卡死看门狗 ----------------
    /** 上一次巡检时的播放进度与时间：进度长时间不变就是卡死 */
    private var lastProgressPositionMs = 0L
    private var lastProgressAtMs = 0L

    /** 上一次「贴边退避」的时间：直播走到边缘时往回挪几秒，需要冷却避免反复 seek */
    private var lastEdgeNudgeMs = 0L

    /**
     * 自动换源策略：换线额度、卡顿 / 卡死熔断、冷却与稳定归还都在这里维护，
     * 本类只负责「什么时候调用、切换后做什么」，不再自己保存这些计数。
     */
    private val switchPolicy = SourceSwitchPolicy(switchCooldownMs)
    /**
     * 软解（兜底内核）阶段已经试过的线路。
     *
     * 必须与 [triedIndices] 分开记：Exo 能播不代表 VLC 也能播，反之亦然。
     * 只有这个集合里的线路全部试过，才允许降级成「无声播放」。
     */
    private val fallbackTriedIndices = mutableSetOf<Int>()
    /** 当前频道是否已经因音频编码不支持（如 MP2）而回退为无声播放 */
    private var audioCompatApplied = false
    /** 当前线路是否已经因 HEVC（H.265）视频解码不支持而交给 VLC 兜底 */
    private var videoFallbackApplied = false
    /** 当前线路是否已因 MPEG-2 视频轨（盒子无硬解、只会黑屏）被跳过 */
    private var mpeg2SkipApplied = false
    /** 起播阶段用的缓冲门槛：比用户设定更短，出画后立即恢复（见 [applyStartBuffer]） */
    private val fastStartBufferMs: Int = minOf(bufferForPlaybackMs, 1000)
    /** 当前 LoadControl 是否正处在「起播短缓冲」状态 */
    private var fastBufferApplied = false
    /** 候选线路连接预热：与播放器共用同一个 OkHttp 客户端，连接池才能真正复用 */
    private val connectionWarmup: ConnectionWarmup by lazy { ConnectionWarmup(okHttp) }
    /** 用户在设置里强制「仅视频、关闭音频」 */
    private var videoOnlyRequested = false
    /** 当前线路对象：音频兼容回退时界面需要 URL 去启动兜底内核 */
    private var currentSource: Source? = null
    /** 兜底内核对 Exo 的挂起标记：挂起期间暂停巡检、重连与错误处理 */
    private var suspended = false
    /** 无声检测是否已排期：同一条线路只排一次，避免反复出缓冲时不断推迟 */
    private var audioCheckScheduled = false
    /** 当前线路是否已完成无声检测：只查一次，避免播放中途因瞬时轨道变化误切内核 */
    private var audioChecked = false
    /** 音轨还没解析出来时的补查次数（部分 HLS 首段才带音轨信息） */
    private var audioCheckRetries = 0
    /** 上一次识别到的音频编码，用于发现「换码率后音轨变成 AC-3/MP2」的情况 */
    private var lastAudioMime: String? = null
    /**
     * 音频兼容：识别到 AC-3/E-AC-3/MP2/DTS 时自动交给软解内核。
     * 默认开启——iptv-finder 抓到的源里这类音轨很常见，不开就是「有画面没声音」。
     */
    private var audioCompatOn = true

    /** 所有线路都卡住、自动换线已暂停时回调 */
    var onAllSourcesStuck: (() -> Unit)? = null

    /** 软解内核失败后自动换线的回调（参数：新线路序号、线路总数） */
    var onFallbackSwitched: ((Int, Int) -> Unit)? = null

    /** 起播超时自动换到下一线路后回调（界面用它提示用户） */
    var onStartTimeoutSwitched: (() -> Unit)? = null

    /**
     * 音频编码不适合硬解（AC-3 / E-AC-3 / MP2 / DTS 等）而需要外部内核兜底时回调。
     * 参数：当前线路 / 音频编码名称（AC-3、MP2…，用于状态提示）。
     * 界面据此启动 VLC 内核（视频硬解 + 音频 FFmpeg 软解）。
     * 若界面没有接管（未注册回调），playerManager 会自动退化为无声播放。
     */
    var onAudioFallback: ((Source, String) -> Unit)? = null

    /**
     * HEVC（H.265）视频轨解码不支持时回调，界面据此把当前线路交给 VLC 内核。
     * VLC 自带 FFmpeg 可解 HEVC，硬解不可用时自动退回软解；音频保持正常。
     * 参数：当前线路 / 视频编码名（H.265）。
     */
    var onVideoFallback: ((Source, String) -> Unit)? = null

    /** 网络恢复监听：WiFi 断开重连、切网后立刻接上直播，不用等看门狗超时 */
    private var connectivityManager: android.net.ConnectivityManager? = null
    private lateinit var networkCallback: android.net.ConnectivityManager.NetworkCallback

    /** 卡死且恢复无效、自动换线路时回调：(新线路序号, 线路总数) */
    var onFreezeSwitched: ((Int, Int) -> Unit)? = null

    /** 持续卡顿导致自动换线路时回调：(新线路序号, 线路总数) */
    var onStallSwitched: ((Int, Int) -> Unit)? = null

    private val freezeCheckRunnable = object : Runnable {
        override fun run() {
            try {
                checkFreeze()
            } catch (e: Exception) {
                // 巡检本身绝不能影响播放
            }
            mainHandler.postDelayed(this, FREEZE_CHECK_INTERVAL_MS)
        }
    }

    /** 起播看门狗：由 switchTo 每次重新布防，只负责「这条新线路一直不出画面」的场景 */
    private val startWatchdogRunnable = Runnable { checkStartTimeout() }

    /** 无声检测：出画后检查音频轨是否真的可用（MP2 等编码可能被静默跳过） */
    private val audioCheckRunnable = Runnable { checkAudioAvailability() }

    // 切换冷却：切换后 switchCooldownMs 内不再响应卡顿切换
    var lastSwitchTimeMs = 0L
        private set

    // 错误节流：source error 会连续触发，冷却期内只上报一次，避免 toast 疯狂闪烁
    private var lastErrorReportMs = 0L
    private var lastErrorSwitchMs = 0L
    /** 当前线路开始起播的时刻：用来判断它是否已经拿到足够的起播窗口 */
    private var sourceStartAtMs = 0L

    // ---------------- 播放质量回传 ----------------
    /** 本次起播尝试对应的线路；null 表示当前没有进行中的尝试 */
    private var attemptSource: Source? = null
    /** 本次尝试的开始时刻（切源那一刻） */
    private var attemptStartedAtMs = 0L
    /** 首帧耗时（毫秒）；-1 表示这次尝试还没出过画面 */
    private var attemptFfMs = -1L
    /** 本次尝试是否遇到过真实故障：只在「始终没出画面」时用于判定失败 */
    private var attemptFailed = false
    /** 本次尝试内的重连次数，作为卡顿数上报 */
    private var attemptStalls = 0
    /** 本次尝试的会话标识：服务端按「会话 + 线路」去重，同一次起播只记一条 */
    private var attemptSession = ""
    /** 本次尝试的失败原因码（timeout / http_403 / segment_missing / decode 等），空表示未失败 */
    private var attemptFailReason = ""
    /** 播放中的偶发分片 404：先静默回直播点恢复，连续多次则强制刷新播放列表 */
    private var silent404Count = 0
    private var lastSilent404Ms = 0L
    private var lastSilent404RecoverMs = 0L
    private var consecutiveFailures = 0
    /**
     * 已经计入本次失败连击的线路下标。
     *
     * 关键：同一条线路在起播阶段会连续抛多次错（HLS 清单重试、分片 2004/404 都会
     * 各自回调一次 onPlayerError）。旧代码每回调一次就 consecutiveFailures++，
     * 默认上限 6 次时，第一条线路就能把额度耗尽并直接判「所有线路均无法播放」，
     * 而第二条线路根本还没轮到 —— 用户手动切到第二条却能播，就是这个原因。
     * 这里保证「一条线路在本轮里只算一次失败」，让每条线路都拿到公平的起播机会。
     */
    private var countedFailureSourceIndex = -1
    private var givenUp = false
    var maxRetry: Int = 6

    /** 连续失败达到上限时回调，通知 UI 停止重试并提示 */
    var onGiveUp: ((String) -> Unit)? = null

    var onSourceChanged: ((Source, Int, Int) -> Unit)? = null

    /**
     * 视频显示尺寸回调（已按像素宽高比折算）：参数为「显示宽, 显示高」。
     *
     * 用途是判断画面比例，从而算出黑边需要放大多少：
     * 4:3 的老频道在 16:9 屏幕上必然左右留黑，这个信息从轨道宽高比就能拿到，
     * 比去采样画面像素可靠得多（Exo 是把 SurfaceView 本身按比例缩小，
     * 采样 SurfaceView 只能拿到纯视频内容，看不到黑边）。
     */
    var onVideoSize: ((Int, Int) -> Unit)? = null
    /** 当前选中轨道的分辨率/码率/编码信息：供播放页信息层展示 */
    var onTrackInfo: ((PlaybackTrackInfo) -> Unit)? = null
    /** 参数：第几次恢复。不设上限，只要用户还在看这条频道就持续恢复 */
    var onReconnecting: ((Int) -> Unit)? = null
    /** 第几个参数：错误文案 / Media3 错误码（给用户截图定位用） */
    var onError: ((String, Int) -> Unit)? = null

    private val okHttp = HttpCompat.clientBuilder()
        // 央视频源含大量 404 占位分片，先在响应层清洗掉，从根上避免误判为线路故障
        .addInterceptor(HlsPlaylistCleanInterceptor())
        // 时间放宽一点点：坏源快速失败，好源也不会被误杀。
        // 读超时不能太紧：CDN 抖动时 5 秒分片偶尔要十几秒才回完，
        // 10 秒超时会直接被判失败并重连，表现为「播一会儿卡一下」。
        .connectTimeout(8, TimeUnit.SECONDS)
        // 部分源使用「阻塞式播放列表刷新」，服务器会挂住请求直到有新分片，
        // 15 秒正好卡在临界点会被误判超时、触发重连，表现为周期性卡顿。
        .readTimeout(25, TimeUnit.SECONDS)
        // 弱网优化：允许重试、缓存连接，避免频繁重建 TCP/TLS 连接
        .retryOnConnectionFailure(true)
        // 直播是高频小分片请求：复用空闲连接，减少反复 TCP/TLS 握手的开销，
        // 弱网下能明显减少分片拉取延迟抖动（TVBox 等壳子同样依赖连接复用）。
        .connectionPool(okhttp3.ConnectionPool(8, 15, TimeUnit.SECONDS))
        .build()

    init {
        val okHttpFactory = OkHttpDataSource.Factory(okHttp)
            // 很多直播源只放行常见播放器/浏览器 UA，自定义 UA 会被直接拒绝(403)
            .setUserAgent("VLC/3.0.18 LibVLC/3.0.18")
        val dataSourceFactory = DefaultDataSource.Factory(context, okHttpFactory)

        // DefaultMediaSourceFactory 会依据依赖自动识别 HLS(m3u8) 与渐进式流
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

        // 带宽估计器：ABR 依据它选码率。给一个偏保守的初始估计（1.5Mbps），
        // 避免弱网上手就冲高码率导致反复缓冲；之后由实际下载数据自动校正。
        bandwidthMeter = DefaultBandwidthMeter.Builder(context)
            .setInitialBitrateEstimate(1_500_000L)
            .build()

        // 硬解失败时允许回退软解，避免个别 TV 芯片在特定分辨率上直接卡死。
        // 解码器优先策略（设置页可调）：有些老盒子硬解 MP2/H.264 High 会花屏或卡死，
        // 改成软解优先往往能正常播放；反之低端 CPU 软解 4K 会掉帧，就用硬解优先。
        //
        // 关键改动（v1.229）：把 FFmpeg 音频渲染器挂进 ExoPlayer 自己。
        // 系统没有 MP2 / AC3 / DTS 解码器时，Exo 在「建轨」阶段就选中 FFmpeg 渲染器，
        // 音画仍然共用同一套时钟和同一个 Surface —— 不停播、不切内核、不黑屏、不需要提示。
        // 有硬解的设备（如小米盒子4 的 MP2 硬解）仍走硬解，行为不变。
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>
            ) {
                super.buildAudioRenderers(
                    context, extensionRendererMode, mediaCodecSelector,
                    enableDecoderFallback, audioSink, eventHandler, eventListener, out
                )
                if (extensionRendererMode == DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF) return
                try {
                    // 追加在系统渲染器之后：硬解优先，FFmpeg 只在系统解不了时兜底
                    out.add(FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
                } catch (t: Throwable) {
                    // 个别机型 FFmpeg 动态库加载失败：保持原有 VLC 兜底路径可用，不影响起播
                }
            }

            /**
             * 视频软解：把 FFmpeg 视频渲染器挂进 ExoPlayer 自己。
             *
             * 这是「HEVC 不换内核也能播」的关键。以前 HEVC 只能整条流交给 VLC：
             * 换内核要重建 Surface 与解码管线，中间必然黑一下。挂进 Exo 之后，
             * 硬解不认这条轨时由 Exo 的渲染器选择自动落到 FFmpeg —— 同一会话、
             * 同一个 Surface、不重建、不黑屏、不弹提示。
             *
             * 档位映射与设置页的「解码器优先级」一致：
             *  - hardware：完全不挂软解，保持「硬解不了就换源」的原行为；
             *  - auto：追加在系统渲染器之后，硬解失败才兜底（跳帧 + 跳滤波，保分辨率）；
             *  - software：插到系统渲染器之前，全软解（再叠加半分辨率，保流畅）。
             */
            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: ArrayList<Renderer>
            ) {
                super.buildVideoRenderers(
                    context, extensionRendererMode, mediaCodecSelector,
                    enableDecoderFallback, eventHandler, eventListener,
                    allowedVideoJoiningTimeMs, out
                )
                if (extensionRendererMode == DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF) return
                if (decoderPriority == "hardware") return
                try {
                    val preferSoftware = decoderPriority == "software"
                    val renderer = FfmpegVideoRenderer(
                        allowedVideoJoiningTimeMs,
                        eventHandler,
                        eventListener,
                        MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                        Runtime.getRuntime().availableProcessors(),
                        4,
                        4,
                        FFMPEG_SKIP_FRAME_NONREF,
                        FFMPEG_SKIP_LOOP_FILTER_ALL,
                        if (preferSoftware) FFMPEG_LOWRES_HALF else 0,
                        // 软解优先档：无条件 HANDLED 参选；自动档只让 HEVC 抢在硬解前面，
                        // 其余编码降为 EXCEEDS，硬解能播就归硬解（避免软解白烧 CPU 拖出缓冲）
                        preferSoftware
                    )
                    // 软解优先插到最前面（索引 0），自动档追加到最后只作兜底。
                    // Exo 选渲染器只比 supportsFormat 的分数，平手时保留先注册的那个，
                    // 所以「插到硬解前面」是软解档能真正生效的唯一手段。
                    val index = if (preferSoftware) 0 else out.size
                    out.add(index, renderer)
                } catch (t: Throwable) {
                    // FFmpeg so 加载失败：保持原有硬解 + VLC 兜底路径，不影响起播
                }
            }
        }
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(buildCodecSelector(decoderPriority))
            // ON = 扩展渲染器排在系统渲染器之后（硬解优先），只在系统解不了时接手
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        // 轨道选择优化（针对「看一会儿开始卡顿」）：
        // HLS 自适应码率切到不同分辨率时，硬解需要重建解码器，画面会明显顿一下，
        // 在电视盒子上表现为周期性的卡顿。这里禁止「非无缝」切换，
        // 只在解码器可平滑切换的轨道间自适应，宁可少切也不顿。
        val selector = DefaultTrackSelector(context).apply {
            setParameters(
                buildUponParameters()
                    .setAllowVideoMixedMimeTypeAdaptiveness(false)
                    .setAllowVideoNonSeamlessAdaptiveness(false)
            )
        }
        trackSelector = selector

        player = ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory)
            .setTrackSelector(selector)
            .setMediaSourceFactory(mediaSourceFactory)
            .setBandwidthMeter(bandwidthMeter)
            // 卡一次，就把「该站多远」往后挪 3 秒（默认只挪 0.5 秒）。
            // 单码率直播源（免费 IPTV 绝大多数是单码率）没法靠切低码率救，
            // 只能靠「多备一段」硬扛：每次断粮都自动加厚，越卡的源最后自动站得越远。
            // 上限受直播窗口约束，站过头会被 Media3 夹回窗口内，不会失效。
            .setLivePlaybackSpeedControl(
                DefaultLivePlaybackSpeedControl.Builder()
                    .setTargetLiveOffsetIncrementOnRebufferMs(3_000)
                    .build()
            )
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        bufferMinMs,
                        bufferMaxMs,
                        bufferForPlaybackMs,
                        bufferForPlaybackAfterRebufferMs
                    )
                    // 时间优先：按"可播放秒数"而非字节数管理缓冲，直播弱网更稳
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
            )
            .build()

        // 电视盒子长时间播放时 WiFi 会进入省电模式，表现为「播一会儿卡一下」，
        // 播放期间请求网络唤醒锁，避免无线链路休眠丢包。
        player.setWakeMode(C.WAKE_MODE_NETWORK)

        // 卡死看门狗：只靠错误回调不够——有些不健康的直播源既不报错也不出画面，
        // 播放器停在缓冲态「动也不动」，必须靠进度巡检兜底。
        mainHandler.postDelayed(freezeCheckRunnable, FREEZE_CHECK_INTERVAL_MS)

        // 网络变化监听：断网恢复后立即在原线路上重连，缩短黑屏时间
        networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                mainHandler.post {
                    if (suspended) return@post
                    if (currentMediaItem == null) return@post
                    val state = player.playbackState
                    val needRecover = state == Player.STATE_IDLE || state == Player.STATE_BUFFERING
                    val stalled = lastProgressAtMs > 0L &&
                        System.currentTimeMillis() - lastProgressAtMs > 5_000L
                    if (player.playWhenReady && (needRecover || stalled)) {
                        // 网络刚回来，重置退避，立刻在原线路上重连
                        lastReconnectMs = 0L
                        scheduleReconnect(System.currentTimeMillis())
                    }
                }
            }
        }
        try {
            val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            // 固件兼容：registerDefaultNetworkCallback 是 API 24（Android 7.0）才有的方法。
            // 小米盒子4 等国产盒子的低版本固件里没有这个实现，直接调用会抛
            // NoSuchMethodError —— 它属于 Error 而不是 Exception，catch(Exception) 根本接不住，
            // 会一路冒到外层，表现为「播放器初始化失败」或直接闪退、完全无法播放。
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(networkCallback)
            } else {
                // 老固件退回 API 21 就有的「按 NetworkRequest 注册」，效果等价
                val request = android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(request, networkCallback)
            }
            connectivityManager = cm
        } catch (t: Throwable) {
            // 网络监听只是让断网恢复更快（卡死看门狗已能兜底），
            // 任何异常/错误都不能影响播放器初始化，失败就当作没有这个能力。
            connectivityManager = null
        }

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                // 出画面即撤销起播看门狗：之后交给卡死巡检与原线路重连
                if (state == Player.STATE_READY) {
                    mainHandler.removeCallbacks(startWatchdogRunnable)
                }
                // 真正出画面：确认这条线路可用，进入锁台状态
                if (state == Player.STATE_READY && player.playWhenReady) {
                    // 质量回传：记录本次尝试的首帧耗时，只记第一次出画
                    if (attemptSource != null && attemptFfMs < 0) {
                        attemptFfMs = System.currentTimeMillis() - attemptStartedAtMs
                    }
                    // 首次出画面：这条线路可用，记一次成功（播放中的重连不重复计入）
                    if (!hasEverPlayed) {
                        // 已经出画：把起播短缓冲恢复成用户设定，保证后续抗抖动能力
                        applyStartBuffer(false)
                        health.noteSuccess(currentSourceUrl())
                        // 记住「这个频道上次看的是哪条线路」：下次起播优先按 URL 找回它，
                        // 服务端重排/删掉前面的线路也不会串到别的线路上
                        currentChannel?.let { ch ->
                            sourceMemory.remember(
                                ch.normalizedName(),
                                currentSourceUrl(),
                                currentSourceIndex
                            )
                        }
                    }
                    hasEverPlayed = true
                    consecutiveFailures = 0
                    countedFailureSourceIndex = -1
                    silent404Count = 0
                    // 画面已出来：延迟检查音轨是否可用，覆盖「不报错但没声音」的场景
                    scheduleAudioCheck()
                    val now = System.currentTimeMillis()
                    // 距离上次重连已经很久：视为新一轮观看，恢复重连机会
                    if (lastReconnectMs > 0L && now - lastReconnectMs >= RECONNECT_RESET_WINDOW_MS) {
                        reconnectAttempts = 0
                    }
                    if (givenUp) givenUp = false
                }
            }

            /** 视频尺寸变化：交给界面判断画面比例（黑边检测的可靠依据） */
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width <= 0 || videoSize.height <= 0) return
                val ratio = if (videoSize.pixelWidthHeightRatio > 0f) videoSize.pixelWidthHeightRatio else 1f
                val w = (videoSize.width * ratio).toInt()
                val h = videoSize.height
                mainHandler.post { onVideoSize?.invoke(w, h) }
            }

            /**
             * 音轨信息一出现就先看编码：**确认 Exo 解不了**才换软解内核，
             * 不必等到「无声几秒」再切；同时覆盖 HLS 切码率后音轨从 AAC 变成 AC-3 的情况。
             *
             * 注意 needsSoftwareDecode 已经带上了「Exo 报告该轨不被支持」这一条件，
             * 所以设备自带 MP2/AC-3 硬解的盒子（小米盒子 4 等）不会被误切到 VLC。
             */
            override fun onTracksChanged(tracks: Tracks) {
                if (!suspended) notifyTrackInfo(tracks)
                if (suspended) return
                // MPEG-2 视频轨（老式 TS 直播流常见）：Android 盒子没有硬解，Exo 会「状态正常、
                // 时间轴在走、进度条在动，但一帧画面都不出」。它既不报错，也检测不到无声，
                // 只能按编码判定这条线路不可用，直接跳过换下一条（软解 MPEG-2 也跑不动）。
                if (!mpeg2SkipApplied && hasMpeg2VideoTrack(tracks)) {
                    mpeg2SkipApplied = true
                    noteAttemptFailure("decode")
                    // 单线路频道换不动，跳了只会原地打转，保留当前画面（让用户自己能看见问题）
                    if ((currentChannel?.sources?.size ?: 0) > 1 && switchToNextSource(force = true)) return
                }
                // HEVC（H.265）视频轨被 Exo 判定不支持时，直接交给 VLC：
                // VLC 自带 FFmpeg 可解 HEVC，硬解不可用会自动退回软解；音频保持正常。
                // 这一路判断与音频兼容独立，不能因音频已回退就漏掉。
                if (!videoFallbackApplied && hasUnsupportedHevcTrack(tracks)) {
                    if (triggerVideoFallback(currentSource)) return
                }
                if (audioCompatApplied || videoOnlyRequested || !audioCompatOn) return
                val info = try {
                    AudioCodecSupport.inspect(tracks)
                } catch (t: Throwable) {
                    return
                }
                val mime = info.mime ?: return
                if (mime == lastAudioMime) return
                lastAudioMime = mime
                // 起播阶段的第一次轨道回调不处理：交给出画后的无声检测统一判断，
                // 避免 Exo 还在起播就被停掉，造成「点台后黑屏一下」。
                if (!hasEverPlayed) return
                if (info.needsSoftwareDecode) {
                    triggerAudioFallback(currentSource, info)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // 兜底内核接管期间 Exo 已停止，不再处理任何错误
                if (suspended) return
                // 正在探测地址类型：Exo 还挂在旧媒体源上，这个错误属于上一条线路，
                // 马上就会 setMediaItem 换掉，按当前频道处理反而会把状态算乱
                if (probePending) return
                val now = System.currentTimeMillis()
                val code = error.errorCode

                // 分片缺失一律不上报界面：
                //  - 播放中：静默分级恢复，绝不弹「分片不存在」的红字；
                //  - 起播阶段：下面按普通起播失败处理，静默切下一条线路。
                //
                // 关键修正（v1.36）：免费源/央视频的分片 404，Media3 抛的是
                // ERROR_CODE_IO_BAD_HTTP_STATUS(2004)，不是 ERROR_CODE_IO_FILE_NOT_FOUND(2005)。
                // 旧代码只认 2005，导致播放中每隔几秒的占位分片 404 被误当成故障弹红字
                // （「线路读取失败…错误码2004」），而画面其实一直在正常播放。
                // 这里把「2004 且确属 404」也纳入静默：用 cause 链里的 HTTP 状态码 + 文案双重判断，
                // 保证 403/5xx 等真实故障仍然照常上报，不会被误伤。
                val missingSegment = code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
                    (code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && isHttp404(error))
                if (missingSegment && hasEverPlayed) {
                    recoverFromMissingSegment(now)
                    return
                }

                // HEVC 视频解码失败（含 10bit/高码率超出盒子硬解能力）：交给 VLC，
                // 它会在硬解不可用时自动退回 FFmpeg 软解。先于音频判断，避免被误判为音频错误。
                if (!videoFallbackApplied && isVideoDecodeErrorCode(code) &&
                    isHevcMime(currentVideoMime())
                ) {
                    if (triggerVideoFallback(currentSource)) return
                }

                // 音频编码设备不支持（典型：只有 MP3 解码器、没有 MP2 解码器）：
                // 直接换源/换台也播不了，反而会黑屏。优先交给 VLC 兜底内核（音频 FFmpeg 软解），
                // 界面未接管时才退化为关闭音频轨继续出画面。
                if (!audioCompatApplied && isAudioDecodeError(error)) {
                    triggerAudioFallback(currentSource, currentAudioInfo())
                    return
                }

                // 质量回传：走到这里说明是本次尝试的真实故障，记下原因码（超时/403/分片缺失/解码失败）。
                // 只做标记，不在这里上报——最迟在换线/退出时按「是否出过画面」统一判定，
                // 中途自愈的情况仍然算成功样本。
                noteAttemptFailure(PlaybackErrorUtils.failureReason(error))

                // 错误文案节流上报，并附带错误码：用户截图即可定位，不再靠猜
                if (!missingSegment && now - lastErrorReportMs >= 2500L) {
                    lastErrorReportMs = now
                    onError?.invoke(error.message ?: "播放错误", code)
                }

                // 落后直播窗口：回到直播点重试即可，不必换源也不必重连
                if (code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    return
                }

                if (givenUp) return

                // ★ 核心：已经成功播放过 => 锁台，绝不在播放途中跳到下一条线路。
                // 一个分片请求失败通常只是瞬时抖动，重连原线路比换源体验好得多。
                if (hasEverPlayed) {
                    scheduleReconnect(now)
                    return
                }

                // 起播阶段（从没出过画面）才算线路不可用，才允许按顺序换线路。
                // 解码失败、音轨初始化失败属于设备能力问题，换源同样播不了。
                if (code !in 2000..3999) return

                // 按「线路」计数而不是按「错误回调」计数：同一条线路连续报多次错只算一次失败。
                // 否则第一条线路的几次 HLS/分片错误就能在换到第二条之前触发熔断，
                // 出现「自动换源提示所有线路无法播放、手动切第二条却能播」的矛盾。
                if (countedFailureSourceIndex != currentSourceIndex) {
                    countedFailureSourceIndex = currentSourceIndex
                    consecutiveFailures++
                }
                // 熔断必须同时满足「失败次数到上限」和「所有线路都已试过」：
                // 只要还有线路没轮到，就继续换，绝不提前判「全部失败」——
                // 否则第一条线路的几次错误就能把额度吃光，用户看到「所有线路均无法播放」，
                // 手动切到第二条却能播。遍历上限由 switchToNextSource 内部的 2 轮机制兜底。
                val allSourcesTried = currentChannel?.let { ch ->
                    ch.sources.isNotEmpty() && ch.sources.indices.all { it in triedIndices }
                } ?: false
                if (consecutiveFailures >= maxRetry && allSourcesTried) {
                    givenUp = true
                    val total = currentChannel?.sources?.size ?: 0
                    onGiveUp?.invoke("所有线路均无法播放（已试 $total 条），请检查网络或直播源")
                    return
                }
                // 换线时机要区分错误性质：
                //  - 403/404/410、文件不存在 = 这条线路本身不可用，换源才有意义 → 立即切；
                //  - 超时、分片错误、解析失败这类可恢复错误 → 先给当前线路完整起播窗口。
                //
                // 此前这里统一写死 4 秒冷却就切走，而一条新线路建连+拉清单+攒首帧通常要
                // 5~10 秒，源 2 还没出画就被切走，于是出现「自动换源提示所有线路无法播放、
                // 手动切到第二条却能播」——手动切过去没人催它，它自己就出画了。
                if (!isFatalSourceError(error)) {
                    val grace = maxOf(MIN_STARTUP_GRACE_MS, switchCooldownMs)
                    if (sourceStartAtMs > 0L && now - sourceStartAtMs < grace) return
                }
                lastErrorSwitchMs = now
                if (!switchToNextSource(force = true)) {
                    givenUp = true
                    onGiveUp?.invoke("所有线路均无法播放，请检查网络或直播源")
                }
            }
        })
    }

    /**
     * 判断一个 2004(BAD_HTTP_STATUS) 错误是否由 HTTP 404 分片缺失引起。
     * Media3 把 404 分片统一归为 2004；沿 cause 链找 InvalidResponseCodeException.responseCode==404，
     * 再辅以文案特征兜底（不同 Media3 版本包装层级可能不同）。
     * 只有确属 404 才静默；403/5xx 等真实线路故障仍照常上报，不被误伤。
     */
    private fun isHttp404(error: PlaybackException): Boolean =
        PlaybackErrorUtils.isHttp404(error)

    /**
     * 沿 cause 链取 HTTP 状态码。
     *
     * 修正（v1.231）：这里原先用反射调 `cause.getResponseCode()`，但 Media3 的
     * [HttpDataSource.InvalidResponseCodeException] 只暴露 `public final int responseCode`
     * 字段，没有同名 getter，反射每次必抛 NoSuchMethodException 被 catch 吞掉 ——
     * 于是 403/404/410 判定**从未生效过**，等于一直走「可恢复错误」分支：
     * 播放中分片 404 会弹红字重连而不是静默恢复，起播时死线路也要等满
     * max(8 秒, 切源冷却) 才切走。现在直接读字段。
     */
    private fun httpStatus(error: PlaybackException): Int? =
        PlaybackErrorUtils.httpStatus(error)

    /**
     * 文案兜底：只在「Response code: NNN」「HTTP NNN」这类明确形态上命中。
     *
     * 不用裸 `contains("404")`：异常文案里通常带着完整 URL，频道地址里出现 404/403
     * 这类数字会被误判成状态码，进而把一条本来正常的线路当成死线路立刻切走。
     * Exo 的 PlaybackException 顶层文案固定是「Source error」，真正的原因只在 cause 链里，
     * 所以这里逐层扫 cause 的 message。
     */
    private fun causeChainMentionsStatus(error: PlaybackException, code: Int): Boolean =
        PlaybackErrorUtils.causeChainMentionsStatus(error, code)

    /**
     * 该错误是否说明「这条线路本身不可用」，从而值得立刻换源。
     *
     * 只认明确的 HTTP 状态：403（拒绝/防盗链）、404（地址失效）、410（已删除），
     * 以及 Media3 的「文件不存在」。超时、连接被重置、分片解析失败都可能是瞬时抖动，
     * 不在此列 —— 那些要先给线路完整起播窗口，否则会把本可播的源误杀。
     */
    private fun isFatalSourceError(error: PlaybackException): Boolean =
        PlaybackErrorUtils.isFatalSourceError(error)

    /** HEVC 与 H.265 是同一编码；Media3 的标准 mime 是 video/hevc，个别源写成 video/h265 */
    private fun isHevcMime(mime: String?): Boolean = PlaybackErrorUtils.isHevcMime(mime)

    /**
     * 视频轨是否被 Exo 明确判定为不支持（支持时不触发兜底，避免影响正常 HEVC 频道）。
     *
     * 修正（v1.231）：只看**当前选中**的轨道组。多视频轨的 HLS 里，未选中的 HEVC 轨
     * 不被支持时，这里原先会返回 true，把选中的、本来能正常播的 H.264 频道切到 VLC。
     * 一个视频组都没选中时（轨道刚回调、选择结果还没落地）退回全量扫描，
     * 避免把 v1.224 引入的 HEVC 兜底整条弄丢。
     */
    private fun hasUnsupportedHevcTrack(tracks: Tracks): Boolean =
        PlaybackErrorUtils.hasUnsupportedHevcTrack(tracks)

    /** 当前视频轨是否 MPEG-2：这类线路盒子解不了，只会黑屏，需直接跳过 */
    private fun hasMpeg2VideoTrack(tracks: Tracks): Boolean =
        PlaybackErrorUtils.hasMpeg2VideoTrack(tracks)

    /** 读取当前视频轨 mime，用于解码失败时确认是否 HEVC（同样优先认选中组） */
    private fun currentVideoMime(): String? {
        return try {
            val videoGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            val selected = videoGroups.filter { it.isSelected }
            val target = if (selected.isNotEmpty()) selected else videoGroups
            for (group in target) {
                for (i in 0 until group.length) {
                    val mime = group.getTrackFormat(i).sampleMimeType
                    if (!mime.isNullOrBlank()) return mime
                }
            }
            null
        } catch (t: Throwable) {
            null
        }
    }

    /** 解码器类错误码：初始化失败 / 超出能力 / 格式不支持 */
    private fun isVideoDecodeErrorCode(code: Int): Boolean =
        PlaybackErrorUtils.isVideoDecodeErrorCode(code)

    /**
     * 把当前线路交给 VLC 解码 HEVC。
     * 与音频兜底完全独立：不关闭 Exo 音轨，VLC 接管后音频由 FFmpeg 正常解码。
     */
    private fun triggerVideoFallback(source: Source?): Boolean {
        if (videoFallbackApplied || source == null) return false
        val fallback = onVideoFallback ?: return false
        videoFallbackApplied = true
        fallback.invoke(source, "H.265")
        return true
    }

    /**
     * 判断错误是否由「音频解码器不支持」引起。
     * Media3 里音频/视频解码失败共用 4001(初始化失败)/4003(超出能力)/4004(格式不支持)，
     * 靠错误文案里的音频关键字区分；不能只凭错误码就把视频也关掉。
     */
    private fun isAudioDecodeError(error: PlaybackException): Boolean =
        PlaybackErrorUtils.isAudioDecodeError(error)

    /**
     * 开关音频轨。
     * 关闭音频轨后视频仍正常播放（无声），比整条线路被判失败/黑屏体验好得多；
     * 对不支持的音频编码（MP2/AC3/DTS）这是唯一能在 Exo 侧兜底的手段。
     */
    private fun applyAudioEnabled(enabled: Boolean) {
        try {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !enabled)
                .build()
        } catch (t: Throwable) {
            // 老固件/老 Media3 实现异常时忽略，绝不能影响播放
        }
    }

    /** 读取当前音轨信息；播放器正在切换/释放时可能抛异常，一律返回 null */
    private fun currentAudioInfo(): AudioCodecSupport.Info? = try {
        AudioCodecSupport.inspect(player.currentTracks)
    } catch (t: Throwable) {
        null
    }

    /**
     * 把当前线路交给软解内核（VLC：视频硬解 + 音频 FFmpeg 软解）。
     *
     * 进入前先关闭 Exo 的音频轨：软解内核启动需要一两秒，这段时间里 Exo 若继续
     * 尝试解码会重复抛错，表现为状态栏一直在报错。
     *
     * @return true = 已接管；false = 之前已经接管过（避免重复启动内核）
     */
    private fun triggerAudioFallback(source: Source?, info: AudioCodecSupport.Info?): Boolean {
        if (audioCompatApplied) return false
        audioCompatApplied = true
        applyAudioEnabled(false)
        val label = info?.label?.takeIf { it.isNotBlank() && it != "未知" } ?: "音频"
        val fallback = onAudioFallback
        if (source != null && fallback != null) {
            fallback.invoke(source, label)
        } else {
            // 界面没有接管兜底内核：保持无声播放，至少让画面留在屏幕上
            scheduleReconnect(System.currentTimeMillis())
        }
        return true
    }

    /** 设置页「AC-3 / MP2 自动软解」开关，保存后立即生效 */
    fun setAudioCompatEnabled(enabled: Boolean) {
        audioCompatOn = enabled
    }

    /** 设置页「仅视频」开关 */
    fun setAudioOutputEnabled(enabled: Boolean) {
        videoOnlyRequested = !enabled
        applyAudioEnabled(enabled)
    }

    // ---------------- 轨道信息与音轨 / 字幕选择 ----------------

    /** 汇总当前选中轨道的分辨率、码率与音视频编码，回调给界面信息层 */
    private fun notifyTrackInfo(tracks: Tracks) {
        if (onTrackInfo == null) return
        val info = TrackSelectionSupport.collect(tracks) ?: return
        mainHandler.post { onTrackInfo?.invoke(info) }
    }

    /** 列出某类轨道（C.TRACK_TYPE_AUDIO / C.TRACK_TYPE_TEXT）的全部候选 */
    fun trackChoices(type: Int): List<TrackChoice> =
        TrackSelectionSupport.choices(player, type)

    /** 选中指定音轨/字幕轨；choice 传 null 表示关闭该类轨道（如关闭字幕） */
    fun selectTrack(type: Int, choice: TrackChoice?) {
        TrackSelectionSupport.select(player, type, choice)
    }

    /** 换台时清掉音轨/字幕的手动覆盖，避免上一频道的选择影响新频道 */
    fun clearTrackOverrides() {
        TrackSelectionSupport.clear(player)
    }

    /**
     * 兜底内核接管 / 交还时调用。
     * 挂起时会停掉 Exo 并撤销所有巡检与重连——部分盒子的硬解码器实例有限，
     * 不彻底停止 Exo 会占着 MediaCodec，导致 VLC 起不来。
     */
    fun setSuspended(value: Boolean) {
        if (suspended == value) return
        suspended = value
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(startWatchdogRunnable)
        mainHandler.removeCallbacks(audioCheckRunnable)
        audioCheckScheduled = false
        audioChecked = false
        if (value) {
            try {
                player.pause()
                player.stop()
            } catch (t: Throwable) {
                // 停止失败不影响兜底内核启动
            }
        }
    }

    /**
     * 兜底内核也失败时调用：回到 Exo 主内核继续播当前线路。
     * disableAudio=true 保持无声（音频兜底失败时的旧行为）；
     * disableAudio=false 恢复音轨（HEVC 视频兜底失败时用，视频解不了但声音正常）。
     * 同时标记 audioCompatApplied，避免再次触发回退形成死循环。
     */
    fun continueWithoutAudio(disableAudio: Boolean = true) {
        suspended = false
        audioCompatApplied = true
        applyAudioEnabled(!disableAudio)
        lastProgressPositionMs = 0L
        lastProgressAtMs = 0L
        switchPolicy.resetFreezeRecoveries()
        val item = currentMediaItem ?: return
        try {
            player.setMediaItem(item, C.TIME_UNSET)
            player.prepare()
            player.playWhenReady = true
        } catch (t: Throwable) {
            scheduleReconnect(System.currentTimeMillis())
            return
        }
        mainHandler.removeCallbacks(startWatchdogRunnable)
        mainHandler.postDelayed(startWatchdogRunnable, startTimeoutMs())
    }

    /** 首轮起播 12 秒快速换线；重试轮 20 秒，避免弱源被误杀 */
    private fun startTimeoutMs(): Long =
        if (switchPolicy.isFirstStartupRound) START_TIMEOUT_FIRST_MS else START_TIMEOUT_RETRY_MS

    /** 当前线路是否已经成功出过画面（给 UI 判断看门狗是否需要兜底） */
    fun hasPlayed(): Boolean = hasEverPlayed

    /**
     * 扣一次自动换线额度；额度耗尽时按策略提示一次「已停止自动换线」。
     *
     * @return true = 还有额度，可以换线；false = 额度已用完，调用方必须停下、保持当前线路。
     */
    private fun takeSwitchBudget(now: Long): Boolean =
        when (switchPolicy.consumeBudget(now)) {
            SourceSwitchPolicy.Budget.ALLOWED -> true
            SourceSwitchPolicy.Budget.EXHAUSTED_NOTIFY -> {
                onAllSourcesStuck?.invoke()
                false
            }
            SourceSwitchPolicy.Budget.EXHAUSTED -> false
        }

    /**
     * 挑下一条要换过去的线路（不含当前线路）。
     *
     * 优先选「还没试过的」；都试过之后按序号轮转，而不是永远回到序号最小的那条 ——
     * 否则 4 条线路的频道播放中换过一轮后，会永久在 1、2 号之间来回，
     * 3、4 号再也用不上。这也是「跳来跳去总是那几个」的来源。
     */
    private fun pickNextSourceIndex(channel: Channel): Int? {
        val candidates = channel.sources.indices.filter { it != currentSourceIndex }
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it !in triedIndices }
            ?: candidates.firstOrNull { it > currentSourceIndex }
            ?: candidates.first()
    }

    /**
     * 线路顺序 = 播放列表里的原始顺序（不再做测速排序）。
     * 起播走第一条，只有起播一直失败时才按顺序切到下一未尝试线路。
     */
    private fun rankedIndices(channel: Channel, excludeTried: Boolean): List<Int> {
        val candidates = channel.sources.indices.filter { !excludeTried || it !in triedIndices }
        return health.sort(channel.sources, candidates)
    }

    /**
     * 起播线路：优先回到上次真正播成功的那条。
     *
     * 查找顺序固定为 URL → 下标 → 健康度排序后的第一条：
     * - URL 还在：服务端重排、删掉别的线路都不影响，仍然播同一条；
     * - URL 没了（聚合源整批换 IP）：退回上次的下标，尽量保持原来的位置习惯；
     * - 下标也越界：按原来的健康度排序从头试。
     * 记忆只影响「先试哪条」，失败后仍走原有的自动换线逻辑，不会把频道锁死。
     */
    private fun preferredStartIndex(channel: Channel, ranked: List<Int>): Int {
        val memory = sourceMemory.recall(channel.normalizedName()) ?: return ranked.first()
        val byUrl = channel.sources.indexOfFirst {
            SourceMemoryStore.urlHash(it.url) == memory.urlHash
        }
        if (byUrl >= 0) return byUrl
        if (memory.index in channel.sources.indices) return memory.index
        return ranked.first()
    }

    /** 起播一个频道：优先上次播成功的那条线路，否则按健康度排序取第一条；没有任何源时给出提示 */
    fun playChannel(channel: Channel) {
        currentChannel = channel
        // 换台 = 重新给一份换线预算，并按新频道重置所有换线计数 / 冷却
        switchPolicy.resetForNewChannel(channel.sources.size)
        triedIndices.clear()
        // 换频道 = 软解阶段的重试记录也作废，新频道每条线路都该有一次软解机会
        fallbackTriedIndices.clear()
        consecutiveFailures = 0
        countedFailureSourceIndex = -1
        givenUp = false
        // 新频道重新给音频一次机会：上一条频道因 MP2/AC3 不支持而降级的「无声播放」不延续
        audioCompatApplied = false
        // 换台后上一频道的音轨/字幕选择不再适用，清掉覆盖，交给默认轨道选择
        clearTrackOverrides()
        // 每次起播都重置冷却基准，避免上一条频道的冷却时间影响新频道
        lastSwitchTimeMs = 0L
        lastErrorSwitchMs = 0L
        lastErrorReportMs = 0L
        val ranked = rankedIndices(channel, excludeTried = false)
        if (ranked.isEmpty()) {
            onError?.invoke("该频道暂无线路", -1)
            return
        }
        // 直播流用 C.TIME_UNSET：让它从"当前直播点"起播，而不是从时移窗口最开头回放
        switchTo(preferredStartIndex(channel, ranked), positionMs = C.TIME_UNSET)
    }

    /**
     * 切到下一条未尝试线路（起播阶段专用）。
     * 注意：只要当前线路已经成功播放过，这里一律返回 false（锁台），
     * 起播看门狗与错误处理受这一条保护。
     * 播放中确实需要换线时走 [switchToNextSourceOnStall]（卡顿）或
     * [switchToNextSourceManually]（用户主动），它们有各自的冷却与熔断。
     */
    fun switchToNextSource(force: Boolean = false): Boolean {
        val channel = currentChannel ?: return false
        if (hasEverPlayed || givenUp) return false
        val now = System.currentTimeMillis()
        if (!force && now - lastSwitchTimeMs < switchCooldownMs) return false

        var ranked = rankedIndices(channel, excludeTried = true)
        if (ranked.isEmpty()) {
            // 所有线路按顺序都试过仍未成功：清空尝试记录再来一轮。
            // 免费源常常「第一条彻底挂了、第二条偶尔能起」，只试一遍就放弃太早；
            // 但必须限制轮数，否则会在两条死线路之间无限循环。
            // 新一轮从「当前线路的下一条」开始，避免又先重试刚失败的那一条。
            if (!switchPolicy.tryBeginStartupRound(MAX_STARTUP_ROUNDS)) return false
            triedIndices.clear()
            // 新一轮：每条线路重新获得一次失败计数，避免上一轮的结论挡住重试
            countedFailureSourceIndex = -1
            ranked = health.sort(
                channel.sources,
                channel.sources.indices
                    .filter { it != currentSourceIndex }
                    .ifEmpty { channel.sources.indices.toList() }
            )
        }
        // 确认要换线了才计失败：冷却期内的重复请求不算线路问题
        health.noteFailure(currentSourceUrl())
        switchTo(ranked.first(), C.TIME_UNSET)
        return true
    }

    /** 当前正在播放的线路序号（0 起）；尚未起播时为 -1。供「手动换源」弹窗标出当前项。 */
    val playingSourceIndex: Int get() = currentSourceIndex

    /** 当前线路的 URL，用于线路健康度统计 */
    private fun currentSourceUrl(): String? =
        currentChannel?.sources?.getOrNull(currentSourceIndex)?.url

    /**
     * 当前正在播放的线路地址；尚未起播时为 null。
     *
     * 给界面侧做「这帧/这次切内核还算不算数」的判据用：抓帧、停内核都是异步的，
     * 期间用户可能已经换了台，必须能一眼看出手上的东西是不是已经过期。
     */
    val playingUrl: String? get() = currentSource?.url

    /**
     * 手动切到指定的第 index 条线路（0 起）。
     *
     * 与 [switchToNextSourceManually] 的区别：那个只能顺序切「下一条」，遇到
     * 「前几条都能播但都不理想」时就绕不过去；这里由用户直接指定目标线路。
     *
     * 无视锁台、冷却与熔断——用户明确点了某条线路就必须立刻切过去；
     * 同时清空自动换线的失败记录，避免旧结论影响新线路的起播判断。
     */
    fun switchToSource(index: Int): Boolean {
        val channel = currentChannel ?: return false
        if (index !in channel.sources.indices) return false
        if (index == currentSourceIndex) return false

        // 用户亲自指定线路：补满额度并清空熔断 / 卡死统计，别让他被旧结论挡住
        switchPolicy.resetForManualSwitch(System.currentTimeMillis(), channel.sources.size)
        hasEverPlayed = false
        givenUp = false
        triedIndices.clear()
        // 用户亲自指定线路：软解阶段的失败记录一并清空，别再拿旧结论挡他
        fallbackTriedIndices.clear()
        switchTo(index, C.TIME_UNSET)
        return true
    }

    /**
     * 订阅源定时刷新后调用：把「正在播放的这一路」同步到最新数据。
     *
     * 判据很简单——看当前正在播的 URL 还在不在新列表里：
     *  - 还在：说明这条线路没变，什么都不做。这是绝大多数情况，用户完全无感。
     *  - 不在了：源站已经把这个 IP 换掉/淘汰了（这类聚合源由 iptv_finder_docker
     *    定期扫描生成，失效 IP 会被剔除），继续守着旧地址只会一直重连、报 2004。
     *    此时就地起播新数据里的线路，不退出播放页，画面重连一次即可恢复。
     *
     * @return true 表示确实换了线路（画面会重新连接一次）
     */
    fun resyncPlayingChannel(newChannel: Channel): Boolean {
        val cur = currentChannel ?: return false
        if (cur.normalizedName() != newChannel.normalizedName()) return false
        if (newChannel.sources.isEmpty()) return false
        val playingUrl = currentSource?.url
        if (playingUrl != null) {
            val newIdx = newChannel.sources.indexOfFirst { it.url == playingUrl }
            if (newIdx >= 0) {
                // 线路还在，只是顺序可能变了：只修正索引，绝不打断当前画面
                currentSourceIndex = newIdx
                currentSource = newChannel.sources[newIdx]
                return false
            }
        }
        // 当前地址已被新数据淘汰（聚合源定期扫描会剔除失效 IP）：
        // 就地换到新线路，不退出播放页，画面重连一次即可恢复
        playChannel(newChannel)
        return true
    }
    /**
     * 手动换线：用户明确要求换一条线路时调用，无视「锁台」限制。
     * 用于自动换源仍找不到可用线路、或用户想主动避开当前卡顿线路的场景。
     */
    fun switchToNextSourceManually(): Boolean {
        val channel = currentChannel ?: return false
        if (channel.sources.size <= 1) return false
        val next = pickNextSourceIndex(channel) ?: return false

        // 手动换线 = 用户主动重置：清空锁台、失败熔断与卡死统计，并把换线额度补满
        switchPolicy.resetForManualSwitch(System.currentTimeMillis(), channel.sources.size)
        hasEverPlayed = false
        givenUp = false
        triedIndices.clear()
        // 用户主动换线同样清空软解失败记录：他明确指出「这条不行」，就别再自动跳回
        fallbackTriedIndices.clear()
        switchTo(next, C.TIME_UNSET)
        return true
    }

    /**
     * 卡顿自动换线：绕过「锁台」限制，但有独立的冷却与防乒乓机制。
     *
     * 为什么不能直接复用 [switchToNextSource]：那个入口在 hasEverPlayed=true 时一律返回 false，
     * 所以设置里打开「卡顿自动换线路」也永远不生效——这正是「卡顿却不换线」的根因。
     *
     * 与卡死换线（[forceSwitchToNextSource]）的区别：
     *  - 这里是「还能播，但一直缓冲/反复卡」，属于线路带宽不足，换线收益明显；
     *  - 卡死换线是画面完全定格后的兜底。两者计数分开，互相不会清空对方的冷却。
     */
    fun switchToNextSourceOnStall(): Boolean {
        if (suspended || givenUp) return false
        val channel = currentChannel ?: return false
        if (channel.sources.size <= 1) return false

        val now = System.currentTimeMillis()
        // 冷却 / 熔断 / 防抖全部交给策略：这里只负责失败时保持原线路
        if (!switchPolicy.allowStallSwitch(now, channel.sources.size)) return false

        val next = pickNextSourceIndex(channel) ?: return false
        // 观众预算：额度用完就不再换线，留在原线路继续重连 —— 重连不黑屏，比换线温和得多
        if (!takeSwitchBudget(now)) return false

        // 新线路起播期间不参与卡死判定，避免「刚切过去还在建缓冲就被判卡死」
        switchPolicy.commitStallSwitch(now)
        givenUp = false
        switchTo(next, C.TIME_UNSET)
        onStallSwitched?.invoke(next, channel.sources.size)
        return true
    }

    /**
     * 兜底内核（VLC）彻底失败后的换线入口：先换线路，全部线路都试过才允许降级。
     *
     * 为什么必须单独开一个入口：软解接管期间本类处于 [suspended] 状态，
     * [switchToNextSourceOnStall] 与 [switchToNextSource] 都会被「挂起 / 锁台」挡掉。
     * 于是 VLC 一旦卡死，旧代码只能重启同一条线路，`MAX_HARD_RESTARTS` 用完就直接
     * 变成无声播放 —— 明明换条线路就能看，却在一条烂线路上吊死。这正是
     * 「只有 MP2 那几个频道老是卡」最直接的原因。
     *
     * 每条线路在软解阶段只试一次，天然不会来回乒乓；用户手动换源会清空这份记录，
     * 相当于重新给一次机会。
     *
     * @return true = 已经切到新线路（界面应等它重新起播）；false = 没有可换的线路
     */
    fun switchToNextSourceAfterFallbackFailure(): Boolean {
        val channel = currentChannel ?: return false
        fallbackTriedIndices.add(currentSourceIndex)
        val next = channel.sources.indices.firstOrNull {
            it != currentSourceIndex && it !in fallbackTriedIndices
        } ?: return false
        // 软解失败换线同样要花观众的忍耐额度：三条自动换线路径共用一份预算
        if (!takeSwitchBudget(System.currentTimeMillis())) return false

        // 「锁台」结论只对 Exo 成立：软解阶段失败说明这条线路在这个内核上不可用，
        // 新线路必须拿到完整的起播机会（含卡死换线、起播看门狗、无声检测）。
        hasEverPlayed = false
        givenUp = false
        switchPolicy.resetAfterFallbackSwitch(System.currentTimeMillis())
        // switchTo 内部会解除挂起、把 audioCompatApplied 复位，并重新排无声检测，
        // 新线路于是会再走一遍「识别音轨 → 仍需软解就再开 VLC」的完整流程。
        switchTo(next, C.TIME_UNSET)
        onFallbackSwitched?.invoke(next, channel.sources.size)
        return true
    }

    /** 无扩展名地址的探测序号：连续换台时只让最后一次探测的结果生效 */
    private var probeSeq = 0

    /**
     * 是否正处在「地址类型探测」窗口内。
     *
     * 探测期间 Exo 还挂在**上一条线路**的媒体源上（我们刻意没有提前 setMediaItem），
     * 这段时间里来的错误、卡死判定都属于上一条线路，按当前频道处理会把状态搞乱
     * （比如拿新频道的线路表去算 currentSourceIndex）。
     */
    private var probePending = false

    /**
     * 地址类型判不出来时，先探测再起播（P2-7）。
     *
     * 为什么值得多等这一下：把无扩展名的 HLS 地址当渐进式流交给 Media3，
     * 结果是「连接成功 → 把播放列表当视频下载解析 → 报解析错误 → 换线」，
     * 用户看到的是「线路明明能播却报错」，而且每条线路都要白等一遍起播窗口。
     * 一次 HEAD 通常几十毫秒，结论还会按 URL 缓存，后续重连/换源不再发请求。
     */
    private fun deferSwitchForProbe(index: Int, positionMs: Long, url: String) {
        val seq = ++probeSeq
        probePending = true
        // 探测期间这条线路还没真正起播：先撤掉排队中的重连/看门狗/无声检测，
        // 免得它们拿「上一条线路的媒体源」判定失败。
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(startWatchdogRunnable)
        mainHandler.removeCallbacks(audioCheckRunnable)
        audioCheckScheduled = false

        val finish: (SourceKindResolver.Kind) -> Unit = { kind ->
            // 只认最后一次：seq 不匹配说明用户已经换台/换源，这次结果作废
            if (seq == probeSeq) {
                probeSeq++
                probePending = false
                switchTo(index, positionMs, kind)
            }
        }
        // 兜底：探测线程异常或回调丢失时不能让画面停在上一台
        mainHandler.postDelayed({ finish(SourceKindResolver.Kind.HLS) }, PROBE_TIMEOUT_MS)
        SourceKindResolver.probeAsync(url) { isHls ->
            finish(
                if (isHls) SourceKindResolver.Kind.HLS
                else SourceKindResolver.Kind.PROGRESSIVE
            )
        }
    }

    /**
     * 开始一次新的「起播尝试」：换台、换线都算一次独立尝试；
     * 同一条线路的原地重连不另开一次，只计入这次的卡顿数。
     *
     * 之所以按「尝试」而不是按「频道」统计：同一条频道切到第二条线路后能不能播，
     * 才是服务端最关心的信息；按频道合并会把「前面几条线路都挂」的情况抹平。
     */
    private fun beginAttempt(source: Source, startedAtMs: Long) {
        attemptSource = source
        attemptStartedAtMs = startedAtMs
        attemptFfMs = -1L
        attemptFailed = false
        attemptStalls = 0
        attemptSession = java.util.UUID.randomUUID().toString()
        attemptFailReason = ""
    }

    /** 记下本次尝试的失败原因：只保留第一次，后续错误多半是它的连锁反应 */
    private fun noteAttemptFailure(reason: String) {
        if (attemptSource == null) return
        attemptFailed = true
        if (attemptFailReason.isBlank()) attemptFailReason = reason
    }

    /**
     * 结束当前尝试并按规则上报。
     *
     * 判定门槛与服务端保持一致：
     *  - 出过画面且观看满 5 秒 → 成功样本（带首帧耗时、卡顿次数、观看时长）；
     *  - 一直没出画面且确实报过错 → 失败样本。
     * 其余情况（出画面但只看了几秒、没出画面也没报错）不上报，避免污染统计。
     */
    private fun finishAttempt() {
        val source = attemptSource ?: return
        val startedAt = attemptStartedAtMs
        val ffMs = attemptFfMs
        val failed = attemptFailed
        val stalls = attemptStalls
        val session = attemptSession
        val caps = attemptCaps()
        val reason = attemptFailReason

        attemptSource = null
        attemptStartedAtMs = 0L
        attemptFfMs = -1L
        attemptFailed = false
        attemptStalls = 0
        attemptSession = ""
        attemptFailReason = ""

        val now = System.currentTimeMillis()
        if (ffMs >= 0) {
            // 观看时长从「首帧出现」开始算：起播等待不算观看，和用户主观感受一致
            val watchS = (now - (startedAt + ffMs)) / 1000
            if (watchS >= 5) {
                // 能看但一直重连：带上卡顿标记，服务端据此算「虽成功但卡」
                QualityReporter.report(
                    source, true, ffMs, stalls, watchS, session, caps,
                    if (stalls > 0) "stall" else ""
                )
            }
        } else if (failed) {
            QualityReporter.report(
                source, false, -1L, stalls, (now - startedAt) / 1000, session, caps,
                reason.ifBlank { "other" }
            )
        }
    }

    /** 上报用的解码能力标记：服务端按 hevc / h264 分组看质量 */
    private fun attemptCaps(): String {
        val mime = currentVideoMime() ?: return "unknown"
        return when {
            mime.contains("hevc", true) || mime.contains("h265", true) -> "hevc"
            mime.contains("avc", true) || mime.contains("h264", true) -> "h264"
            else -> "unknown"
        }
    }

    /**
     * 真正执行切源：记录尝试、设置媒体源、从直播点起播。
     *
     * @param forcedKind 已确定的地址类型（探测回来后由 [deferSwitchForProbe] 传入）；
     *                   为 null 时按 URL 自行判断，判断不出就先探测再回来。
     */
    private fun switchTo(
        index: Int,
        positionMs: Long,
        forcedKind: SourceKindResolver.Kind? = null
    ) {
        val channel = currentChannel ?: return
        val source = channel.sources.getOrNull(index) ?: return

        // 真正开始切了：无论上一轮探测有没有结论，探测窗口到此结束
        probePending = false

        // 类型判定放在改任何状态之前：判不出来要先去探测，这期间不能动
        // currentSourceIndex / triedIndices，否则探测回来时状态已经错位。
        val kind = forcedKind ?: SourceKindResolver.resolve(source.url)
        if (kind == SourceKindResolver.Kind.UNKNOWN) {
            deferSwitchForProbe(index, positionMs, source.url)
            return
        }

        // 换到新线路之前，先把上一次起播尝试的结果结算掉（换台、自动换线都走这里）
        finishAttempt()

        triedIndices.add(index)
        currentSourceIndex = index
        currentSource = source
        // 切源即恢复 Exo 正常工作（若此前被兜底内核挂起），并给音频兼容一次重新判断的机会
        suspended = false
        audioCompatApplied = false
        videoFallbackApplied = false
        mpeg2SkipApplied = false
        lastSwitchTimeMs = System.currentTimeMillis()
        // 每条线路从这一刻开始计算自己的起播窗口；同时把「上次换线时间」归到此刻，
        // 避免上一条线路的冷却/节流结论直接套到新线路上。
        sourceStartAtMs = lastSwitchTimeMs
        lastErrorSwitchMs = lastSwitchTimeMs
        // 质量回传：新线路从这一刻开始算一次独立尝试
        beginAttempt(source, sourceStartAtMs)

        val builder = MediaItem.Builder().setUri(source.url)
        // 只有确认是 HLS 才显式指定类型。无扩展名的 HLS 地址（/live/index?type=1）
        // 不指定就会被 DefaultMediaSourceFactory 当成渐进式流去下载解析（P2-7）。
        if (kind == SourceKindResolver.Kind.HLS) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        // 直播点站位：0 = 交给 Media3 自动（它按「3 倍分片时长」算，6 秒分片约 18 秒），
        // 大于 0 时按用户指定秒数往后站。
        //
        // 这里刻意不去锁 min/maxPlaybackSpeed：Media3 的变速控制器一旦被锁成 1.0，
        // 会把自己算出来的目标偏移置为「未设置」，LoadControl 就失去「该缓冲到哪」的
        // 依据，反而更容易在起播时只攒 1.5 秒就开播 —— 那是「看着看着卡一下」的来源。
        if (liveDelayMs > 0) {
            builder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(liveDelayMs.toLong())
                    .build()
            )
        }
        val mediaItem = builder.build()
        currentMediaItem = mediaItem

        // 换线路 = 全新开始：解除锁台、清空重连计数、取消排队中的重连与无声检测
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(audioCheckRunnable)
        audioCheckScheduled = false
        audioChecked = false
        audioCheckRetries = 0
        lastAudioMime = null
        hasEverPlayed = false
        reconnectAttempts = 0
        lastReconnectMs = 0L
        silent404Count = 0
        lastSilent404Ms = 0L
        lastSilent404RecoverMs = 0L
        // 换线路后重新开始计时，避免把上一条线路的静止时长算到新线路上
        lastProgressPositionMs = 0L
        lastProgressAtMs = 0L
        switchPolicy.resetFreezeRecoveries()
        // 新线路重新开始，贴边退避的冷却也一起清零
        lastEdgeNudgeMs = 0L

        // 起播用短缓冲（见 applyStartBuffer），必须在 prepare 之前设好才生效
        applyStartBuffer(true)
        player.setMediaItem(mediaItem, positionMs)
        player.prepare()
        player.playWhenReady = true
        // 预热下一条候选线路：把 DNS/TCP/TLS 握手提前做掉，真正切过去时省几百毫秒
        warmupNextSources(channel, index)

        // 每次切源都重新布防起播看门狗（关键修复）：
        // 旧实现只在 MainActivity.openChannel 布防一次，播放器内部换线后没有兜底，
        // 新线路若始终不出画面就会一直黑屏，自动换源表现为「只换一次就停住」。
        mainHandler.removeCallbacks(startWatchdogRunnable)
        mainHandler.postDelayed(startWatchdogRunnable, startTimeoutMs())
        // 切源后按当前策略设置音频轨（「仅视频」或已触发音频兼容回退时关闭）
        applyAudioEnabled(!videoOnlyRequested && !audioCompatApplied)

        channel.selectedIndex = index
        onSourceChanged?.invoke(source, index, channel.sources.size)
    }

    /**
     * 起播短缓冲：把「攒够多少秒才开播」临时降到 1 秒，出画后立刻恢复用户设定。
     *
     * Media3 要等缓冲够 bufferForPlaybackMs 才开播，用户设 1.5 秒时哪怕首帧早就到了
     * 也要再等半秒。短缓冲只作用于起播这一瞬，出画即恢复，因此不会削弱播放中的抗抖动
     * 能力（低配盒子不会因为这一下更容易卡）。
     */
    private fun applyStartBuffer(fast: Boolean) {
        if (fastBufferApplied == fast) return
        fastBufferApplied = fast
        val playBuffer = if (fast) fastStartBufferMs else bufferForPlaybackMs
        try {
            player.setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        bufferMinMs,
                        bufferMaxMs,
                        playBuffer,
                        bufferForPlaybackAfterRebufferMs
                    )
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
            )
        } catch (t: Throwable) {
            // 参数不被接受就沿用原 LoadControl，绝不因此影响播放
        }
    }

    /**
     * 预热最近的候选线路（不含当前这条）。失败静默，不影响任何播放逻辑。
     */
    private fun warmupNextSources(channel: Channel, currentIndex: Int) {
        val urls = try {
            rankedIndices(channel, excludeTried = true)
                .filter { it != currentIndex }
                .take(2)
                .mapNotNull { channel.sources.getOrNull(it)?.url }
        } catch (t: Throwable) {
            emptyList()
        }
        if (urls.isNotEmpty()) connectionWarmup.warm(urls)
    }

    /**
     * 排期一次无声检测：每条线路只在首次出画后排一次，避免反复缓冲时不断推迟。
     */
    private fun scheduleAudioCheck() {
        if (audioCheckScheduled || audioChecked ||
            audioCompatApplied || videoOnlyRequested || suspended
        ) {
            return
        }
        audioCheckScheduled = true
        mainHandler.removeCallbacks(audioCheckRunnable)
        mainHandler.postDelayed(audioCheckRunnable, AUDIO_CHECK_DELAY_MS)
    }

    /**
     * 音频巡检：出画后确认音轨是否真的能出声。
     *
     * 两种情况都要接管：
     *  1. 识别到 AC-3 / E-AC-3 / MP2 / DTS —— 盒子即使「有解码器」也常常只支持直通，
     *     表现为画面正常、完全没有声音，而且不报任何错误，只靠 onPlayerError 永远等不到；
     *  2. 没有任何受支持的音轨 —— 设备根本没有该编码的解码器，Exo 会静默跳过。
     *
     * 界面未注册兜底回调时，这里退化为「关闭音频轨继续出画面」，至少不会黑屏。
     */
    private fun checkAudioAvailability() {
        audioCheckScheduled = false
        if (audioChecked) return
        if (suspended || audioCompatApplied || videoOnlyRequested) return
        if (!hasEverPlayed) return
        val source = currentSource ?: return

        val info = currentAudioInfo() ?: return
        if (!info.hasAnyAudioTrack) {
            // 部分 HLS 的音轨信息要等第一个分片解析完才出现：补查几次，
            // 不能因为「暂时没看到音轨」就直接判成无声。
            if (audioCheckRetries < 3) {
                audioCheckRetries++
                audioCheckScheduled = true
                mainHandler.removeCallbacks(audioCheckRunnable)
                mainHandler.postDelayed(audioCheckRunnable, 800L)
            }
            return
        }

        audioChecked = true
        // 两个条件都写清楚：①Exo 完全解不了（unknown 编码也算）②用户开了自动软解且编码在候选名单里
        // 并且 Exo 确实解不了。设备自带 MP2/AC-3 硬解的盒子会走第一个条件为 false、
        // 第二个条件也被 needsSoftwareDecode 内部挡掉，于是留在 Exo 主内核，声音照常。
        val needFallback = !info.hasUsableTrack ||
            (audioCompatOn && info.needsSoftwareDecode)
        if (needFallback) {
            triggerAudioFallback(source, info)
        }
    }

    /**
     * 起播看门狗：切源后 [startTimeoutMs] 仍未出画面，判定该线路无响应，自动换下一条。
     * 成功出画面时会在 onPlaybackStateChanged(READY) 撤销，因此不会打断正常播放。
     */
    private fun checkStartTimeout() {
        if (suspended) return
        if (probePending) return
        if (currentMediaItem == null) return
        if (hasEverPlayed) return
        if (player.playbackState == Player.STATE_READY) return
        // 质量回传：起播窗口内一直没出画面就是「起播超时」，只有一条线路也要记一次失败
        noteAttemptFailure("timeout")
        val channel = currentChannel ?: return
        if (channel.sources.size <= 1) {
            // 只有一条线路时没有可换的目标，保持原线路继续重试
            return
        }
        if (switchToNextSource(force = true)) {
            onStartTimeoutSwitched?.invoke()
        } else if (!givenUp) {
            givenUp = true
            onGiveUp?.invoke("所有线路均无响应（已试 ${channel.sources.size} 条），请检查网络或直播源")
        }
    }

    /**
     * 播放进度巡检：直播是连续流，只要在正常播放，currentPosition 一定在前进。
     * 进度静止超过 [FREEZE_TIMEOUT_MS] 就视为卡死，按「回直播点 → 重建播放项 → 换线路」逐级恢复。
     * 用户主动暂停（playWhenReady=false）时不计入。
     */
    private fun checkFreeze() {
        if (suspended) return
        if (probePending) return
        if (currentMediaItem == null) return
        // 起播阶段交给内置的起播看门狗（随每次切源重新布防），这里只负责「已经播出来之后再卡死」
        if (!hasEverPlayed) {
            lastProgressPositionMs = player.currentPosition
            lastProgressAtMs = System.currentTimeMillis()
            return
        }
        val now = System.currentTimeMillis()
        if (!player.playWhenReady || player.playbackState == Player.STATE_IDLE) {
            lastProgressPositionMs = player.currentPosition
            lastProgressAtMs = now
            return
        }
        if (lastProgressAtMs == 0L) {
            lastProgressPositionMs = player.currentPosition
            lastProgressAtMs = now
            return
        }

        val pos = player.currentPosition
        // 贴边退避要在「判定卡死」之前做：走到直播边缘只是短暂断粮，
        // 用几秒库存就能续上；等真判成卡死再走重连流程，用户已经多看了好几秒转圈。
        nudgeOffLiveEdge(now)
        val progressAdvanced = pos != lastProgressPositionMs
        if (progressAdvanced) {
            lastProgressPositionMs = pos
            lastProgressAtMs = now
            // 进度恢复前进：连续恢复计数清零（窗口内的历史卡死次数保留，用于判断要不要换线路）
            if (player.playbackState == Player.STATE_READY) {
                // 稳定播放够久：策略层会归还一次换线额度并清空连续换线计数
                switchPolicy.onProgressAdvanced(now, currentChannel?.sources?.size ?: 1)
            }
        }

        // 唯一可靠的判据：直播是连续流，正常播放时 currentPosition 一定在前进，
        // 长时间静止不动才是真的卡死。
        // （旧版还叠加了「多久没出视频帧」的判据，但它监听的是丢帧偏移回调——
        //   只在掉帧时才触发，「一段时间没触发」恰恰说明播放很顺畅，
        //   结果每次顺畅播放十几秒就被误判成卡死，进而反复恢复、换源。）
        val progressStuck = !progressAdvanced && now - lastProgressAtMs >= FREEZE_TIMEOUT_MS
        if (!progressStuck) return

        // 刚换过线路：新线路起播、建缓冲期间不干预，避免连续跳线；
        // 恢复过一次仍然卡死，或短时间内反复卡死，则直接换线路 —— 判定都在策略层
        val outcome = switchPolicy.evaluateFreeze(now)
        if (outcome.decision == SourceSwitchPolicy.FreezeDecision.GRACE) {
            lastProgressAtMs = now
            return
        }

        // ===== 判定卡死 =====
        lastProgressAtMs = now
        if (outcome.decision == SourceSwitchPolicy.FreezeDecision.SWITCH &&
            forceSwitchToNextSource()
        ) {
            return
        }

        onReconnecting?.invoke(switchPolicy.freezeRecoveryCount)
        try {
            if (outcome.recoverLevel <= 1) {
                // 一级恢复：回到直播点并重新准备，尽量保留最后一帧
                lastProgressAtMs = now
                player.seekToDefaultPosition()
                player.prepare()
                player.playWhenReady = true
            } else {
                // 二级恢复：整条重建，重新拉取播放列表拿新分片地址
                val item = currentMediaItem ?: return
                player.setMediaItem(item, C.TIME_UNSET)
                player.prepare()
                player.playWhenReady = true
            }
        } catch (e: Exception) {
            try {
                val item = currentMediaItem ?: return
                player.setMediaItem(item, C.TIME_UNSET)
                player.prepare()
                player.playWhenReady = true
            } catch (ignored: Exception) {
                // 交给下一轮巡检继续尝试
            }
        }
    }

    /**
     * 直播贴边退避：播放点走到窗口最右端时，往回挪几秒。
     *
     * 直播的窗口是有右端点的：播放点一旦贴到右端点，就必须停下等「下一个分片生成 +
     * 播放列表刷新」，用户看到的就是「进度条走到头，停一两秒，然后跳一下接着走」。
     * 此时往回 seek 到窗口内已缓冲的分片，既没有下载开销也不会黑屏，
     * 却能立刻把连续播放接上——本质上是把「等分片」变成「提前几秒播」。
     *
     * 只在 STATE_BUFFERING 时动手，且带冷却：正常播放时绝不干预，不会莫名其妙后退。
     */
    private fun nudgeOffLiveEdge(now: Long) {
        if (player.playbackState != Player.STATE_BUFFERING) return
        if (!player.isCurrentMediaItemLive) return
        val offset = player.currentLiveOffset
        if (offset == C.TIME_UNSET || offset < 0L || offset >= EDGE_MIN_OFFSET_MS) return
        if (now - lastEdgeNudgeMs < EDGE_NUDGE_COOLDOWN_MS) return
        val back = EDGE_TARGET_OFFSET_MS - offset
        if (back <= 0L) return
        lastEdgeNudgeMs = now
        try {
            player.seekTo((player.currentPosition - back).coerceAtLeast(0L))
        } catch (e: Exception) {
            // 退避失败就走原来的卡死恢复流程，不需要额外处理
        }
    }

    /**
     * 卡死兜底换线路：绕过「锁台」限制。
     * 锁台是为了避免正常观看时被换走，但画面已经彻底定格的场景下，
     * 继续守着一条死线路毫无意义，必须主动换到下一条。
     */
    private fun forceSwitchToNextSource(): Boolean {
        val channel = currentChannel ?: return false
        if (channel.sources.size <= 1) return false

        val now = System.currentTimeMillis()
        // 冷却 / 熔断交给策略：所有线路都卡死时停止自动换线，冷却后再允许
        if (!switchPolicy.allowFreezeSwitch(now, channel.sources.size)) return false

        val next = pickNextSourceIndex(channel) ?: return false
        // 与卡顿换线共用同一份预算：所有自动换线路径都是同一种「下注」
        if (!takeSwitchBudget(now)) return false
        // 换线路前清空卡死统计，避免新线路立刻被判死
        switchPolicy.commitFreezeSwitch(now)
        givenUp = false
        switchTo(next, C.TIME_UNSET)
        onFreezeSwitched?.invoke(next, channel.sources.size)
        return true
    }

    /**
     *
     * 免费源/央视频的分片列表与 CDN 边缘常有一拍延迟：分片已写进 m3u8，
     * 但边缘节点上还没生成，请求就返回 404。这类错误基本都会自愈，
     * 因此只做分级恢复，绝不把它当播放失败上报给界面：
     *   第 1 次：原地重新准备，跳过缺失分片、保留已缓冲内容，观感几乎无感；
     *   第 2 次：回到直播点重新准备；
     *   第 3 次：重建当前 MediaItem，强制重新拉取播放列表（分片地址已刷新）；
     *   第 4 次起：走原线路重连退避，仍然不换台、不提示。
     */
    private fun recoverFromMissingSegment(now: Long) {
        // 一次 404 会按轨道/重试重复回调，短间隔内只处理一次
        if (now - lastSilent404RecoverMs < SILENT404_MIN_INTERVAL_MS) return
        lastSilent404RecoverMs = now

        if (now - lastSilent404Ms > SILENT404_WINDOW_MS) silent404Count = 0
        lastSilent404Ms = now
        silent404Count++

        mainHandler.removeCallbacks(reconnectRunnable)
        when {
            silent404Count == 1 -> try {
                // 先原地重新准备：只重拉播放列表跳过缺失分片，已缓冲内容全部保留，观感无感
                player.prepare()
            } catch (e: Exception) {
                scheduleReconnect(now)
            }

            silent404Count == 2 -> try {
                // 原地重拉不够，才回到直播边缘
                player.seekToDefaultPosition()
                player.prepare()
            } catch (e: Exception) {
                scheduleReconnect(now)
            }

            silent404Count == 3 -> try {
                // 连续 404：整条重建，播放列表会重新请求，拿到最新分片地址
                val item = currentMediaItem
                if (item != null) {
                    player.setMediaItem(item, C.TIME_UNSET)
                    player.prepare()
                    player.playWhenReady = true
                } else {
                    scheduleReconnect(now)
                }
            } catch (e: Exception) {
                scheduleReconnect(now)
            }

            else -> scheduleReconnect(now)
        }
    }

    /** 播放中出错：安排在原线路上恢复（带退避），不换线路、不设次数上限 */
    private fun scheduleReconnect(now: Long) {
        if (suspended) return
        mainHandler.removeCallbacks(reconnectRunnable)
        if (lastReconnectMs > 0L && now - lastReconnectMs >= RECONNECT_RESET_WINDOW_MS) {
            reconnectAttempts = 0
        }
        reconnectAttempts++
        lastReconnectMs = now
        // 质量回传：原线路重连次数直接当作本次尝试的卡顿次数
        if (attemptSource != null) attemptStalls++
        // 轻度退避：从 0.5 秒起、最多 4 秒。用户还在看就一直恢复，
        // 不再因为「重试 5 次用尽」把人丢在黑屏里。
        mainHandler.postDelayed(reconnectRunnable, minOf(500L * reconnectAttempts, 4000L))
    }

    /**
     * 执行原线路恢复：复用当前 MediaItem，回到直播边缘。
     * 不再 setMediaItem（那会清空画面、造成明显黑屏），只 seek + prepare，
     * 尽量保留最后一帧，让恢复过程几乎无感。
     */
    private fun performReconnect() {
        if (suspended) return
        if (currentMediaItem == null) return
        onReconnecting?.invoke(reconnectAttempts)
        try {
            // Media3 官方推荐的直播流恢复方式：先回直播点，再重新准备
            player.seekToDefaultPosition()
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.playWhenReady = true
        } catch (e: Exception) {
            // 极端状态（例如播放器正在释放）下退化为重建 MediaItem
            val item = currentMediaItem ?: return
            player.setMediaItem(item, C.TIME_UNSET)
            player.prepare()
            player.playWhenReady = true
        }
    }

    fun attachView(view: androidx.media3.ui.PlayerView) {
        view.player = player
    }

    /**
     * 按用户选择调整解码器优先顺序。
     * MediaCodecSelector 返回的列表顺序就是 Exo 的尝试顺序：
     * 把 softwareOnly 排到前面即为「软解优先」，排到后面即为「硬解优先」。
     * auto 直接用系统默认顺序，行为与旧版本完全一致。
     */
    private fun buildCodecSelector(priority: String): MediaCodecSelector {
        if (priority != "hardware" && priority != "software") return MediaCodecSelector.DEFAULT
        val preferSoftware = priority == "software"
        return MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val infos: List<MediaCodecInfo> = MediaCodecUtil.getDecoderInfos(
                mimeType, requiresSecureDecoder, requiresTunnelingDecoder
            )
            infos.sortedBy { if (it.softwareOnly == preferSoftware) 0 else 1 }
        }
    }

    fun release() {
        // 质量回传：退出播放前把最后这次尝试结算掉（必须在 player.release() 之前取轨道信息）
        finishAttempt()
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(freezeCheckRunnable)
        mainHandler.removeCallbacks(startWatchdogRunnable)
        mainHandler.removeCallbacks(audioCheckRunnable)
        audioCheckScheduled = false
        audioChecked = false
        // 释放后探测回调可能还会回来：把序号推走让它作废，并退出探测窗口
        probeSeq++
        probePending = false
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (t: Throwable) {
            // 忽略：可能未注册成功，或老固件不支持
        }
        player.release()
    }
}

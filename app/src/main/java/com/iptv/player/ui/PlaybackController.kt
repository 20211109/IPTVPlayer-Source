package com.iptv.player.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import com.iptv.player.R
import com.iptv.player.config.PlaybackSettings
import com.iptv.player.data.Channel
import com.iptv.player.data.Source
import com.iptv.player.player.PlaybackTrackInfo
import com.iptv.player.player.PlayerManager
import com.iptv.player.player.QualityReporter
import com.iptv.player.player.StallDetector
import com.iptv.player.player.VlcFallbackPlayer

/**
 * 播放页控制器：起播、换源、内核切换（VLC 兜底）与换内核时的「旧画面静止图」。
 *
 * 从 MainActivity 中整体抽出，Activity 只保留「点击频道 → 调用 openChannel」这类入口。
 * 播放引擎实例（[playerManager] / [stallDetector] / 兜底内核）都由本类持有，
 * 画面比例、去黑边、列表与状态栏等界面逻辑仍留在 Activity，通过 [Host] 协作，
 * 保证这次拆分只搬代码、不改行为。
 *
 * 两条硬规则（与拆分前一致）：
 * 1) 起播失败必须兜住异常，不能冒到主线程导致闪退。
 * 2) 换内核期间先用一张静止画面盖住黑屏窗口，等兜底内核真的出画再淡出。
 */
class PlaybackController(
    private val activity: AppCompatActivity,
    private val host: Host
) {

    /** 播放控制器需要 Activity 侧配合的状态、视图与动作 */
    interface Host {
        var currentChannel: Channel?
        var currentLineLabel: String
        var debugStatsText: String
        var debugTrackText: String
        var lastVideoW: Int
        var lastVideoH: Int
        var channelBeforePlay: Channel?

        val focusedChannel: Channel?
        /** 列表页当前是否可见（用于记录进入播放前的焦点频道） */
        val isListVisible: Boolean

        val playSettings: PlaybackSettings
        val pagePlayer: FrameLayout
        val videoHost: FrameLayout
        val tvPlayerTitle: TextView
        val tvStatusFocus: TextView
        val tvStatusProgram: TextView
        val tvStatusLines: TextView
        val btnSwitchLine: Button
        val pbLoading: ProgressBar
        val statsBar: View
        val tvDebug: TextView

        fun isTvUi(): Boolean
        fun isFocusOnTopBarButton(): Boolean
        fun setStatus(text: String, colorRes: Int)
        fun toast(msg: String)
        fun showPlayerPage()
        fun updateNavPlaying(channel: Channel?)
        fun updateMiniPlayButton()
        fun updateDebugLine()
        fun cachedProgram(channel: Channel): String
        fun loadEpg(channel: Channel)
        fun markPlayingChannel(name: String)
        fun rememberLastChannel(name: String)
        fun resetAutoCrop()
        fun resetAutoCropKeepResult()
        fun applyVideoLayout()
        fun applyAspectCrop(silent: Boolean = false, force: Boolean = false)
        fun scheduleAutoCrop(delayMs: Long)
        fun friendlyError(raw: String, code: Int): String
        /** 服务端指出本地订阅已过期：立刻重新拉取一次订阅列表 */
        fun refreshPlaylistNow()
        /** 当前频道只有一条线路且播不出来：自动切到下一个频道 */
        fun advanceToNextChannelOnFailure()
        fun runOnUi(block: () -> Unit)
    }

    private val uiHandler = Handler(Looper.getMainLooper())

    /** 主内核（Exo）播放器；空表示尚未创建或已被释放 */
    var playerManager: PlayerManager? = null
        private set

    /** 卡顿检测器，随主内核一起创建 / 释放 */
    var stallDetector: StallDetector? = null
        private set

    /** 当前 PlayerView（切换渲染方式时整体重建） */
    var playerViewRef: PlayerView? = null
        private set

    /** MP2 等设备缺失音频解码器时临时接管的 VLC 兜底播放器（视频硬解 + 音频软件解码） */
    var fallbackPlayer: VlcFallbackPlayer? = null
        private set

    /** 兜底内核启动超时计时器 */
    private var fallbackTimeoutRunnable: Runnable? = null

    /**
     * 换内核期间盖在画面上的「旧画面静止图」。
     *
     * 为什么需要它：Exo 一停，它的 surface 立刻变黑；VLC 又是新建一个 SurfaceView，
     * 在出首帧之前这块窗口同样是黑的。两段黑叠起来就是用户说的「切软解时黑屏一下」。
     * 这里在停 Exo **之前**把当前这一帧拷贝下来贴在画面上，等 VLC 真的出画再淡出，
     * 于是黑屏窗口被一张静止画面盖住，观感变成「画面定格一下 → 平滑过渡」。
     */
    private var kernelSwitchFrame: ImageView? = null
    /** 上面那张静止图对应的位图，移除时要回收（1080p 一整屏约 8MB） */
    private var kernelSwitchBitmap: Bitmap? = null
    /** 抓帧令牌：抓帧是异步的，期间换台/再切一次内核都要让这次结果作废 */
    private var kernelSwitchToken = 0
    /** 是否已经排了「延迟淡出」：避免重建管线时重复挂一次动画 */
    private var kernelSwitchHidePending = false
    /**
     * 那条延迟淡出任务的引用。必须留着才能在切台/重切内核时撤销它 ——
     * 否则它到点会执行，而此时屏幕上可能已经换成了新一轮的静止图，会被它顺手淡掉。
     */
    private var kernelSwitchHideRunnable: Runnable? = null

    /** 打开频道开始播放 */
    fun openChannel(channel: Channel) {
        // 设计图：返回键要回到「刚才看的那个频道」位置。记录进入播放前的焦点频道；
        // 若是从播放页直接换台（此时列表不可见），保留第一次进入时的位置不动。
        if (host.isListVisible) host.channelBeforePlay = host.focusedChannel
        // 换台/重新起播前，先释放可能存在的兜底内核并把 Exo 视图恢复显示
        releaseVlcFallback()
        playerViewRef?.visibility = View.VISIBLE
        host.currentChannel = channel
        // 换台后旧的轨道信息立即作废，等新频道的 onTracksChanged 再填
        host.debugTrackText = ""
        host.updateDebugLine()
        host.markPlayingChannel(channel.name)
        host.rememberLastChannel(channel.name)
        host.tvPlayerTitle.text = channel.name
        // 底部状态栏在播放页也可见，左侧信息要换成「正在播的频道」，
        // 否则会一直停在列表里最后一次聚焦的那个频道上。
        host.tvStatusFocus.text = channel.name
        host.tvStatusProgram.text = host.cachedProgram(channel)
        host.tvStatusLines.text = "${channel.sources.size} ${activity.getString(R.string.source_count)}"
        // 左侧栏左下角同步显示「正在播放 频道名」（TV）
        host.updateNavPlaying(channel)
        host.updateMiniPlayButton()
        // 只有手机布局、多条线路时才显示「换线」按钮；TV 已改用右键换源
        host.btnSwitchLine.visibility =
            if (!host.isTvUi() && channel.sources.size > 1) View.VISIBLE else View.GONE
        host.setStatus("正在连接…", R.color.yellow)
        host.showPlayerPage()
        // 换台先清掉上一台的黑边判断结果，等出画后按新画面重新判断
        // 视频尺寸也要清：上一台是 4:3、这一台是 16:9 时，留着旧值会先错放大一次
        host.lastVideoW = 0
        host.lastVideoH = 0
        host.resetAutoCrop()
        host.applyVideoLayout()

        if (playerManager == null) initPlayer()

        // 播放启动本身也加保护：老盒子 ExoPlayer 在 setMediaItem/prepare 阶段
        // 偶发抛异常（解码器能力、MediaItem 状态等），不能让它冒到主线程导致闪退
        try {
            stallDetector?.onSourceSwitched()
            playerManager?.playChannel(channel)
        } catch (t: Throwable) {
            host.setStatus("播放启动失败：${t.message ?: t.javaClass.simpleName}", R.color.red)
            host.toast("播放启动失败，请重试或换一个频道")
            return
        }

        // 起播看门狗已下沉到 PlayerManager：每次内部切源都会重新布防，
        // 避免「换到一条死线路后没人兜底、永久黑屏」的问题。

        // 加载节目单（后台，失败静默）
        host.loadEpg(channel)
    }

    /**
     * 手动换源：弹出当前频道的全部线路，由用户指定要切哪一条。
     *
     * 早先是「顺序切下一条」，但实际用起来最需要的是「我就想跳过第 1 条去试第 3 条」，
     * 顺序切换绕不过去，而且自动换线有冷却/熔断，用户主动操作时不该被这些保护挡住。
     */
    fun switchSourceManually() {
        val pm = playerManager ?: return
        val channel = host.currentChannel ?: return
        if (channel.sources.size <= 1) {
            host.toast("当前频道只有一条线路，没有可切换的备用源")
            return
        }
        SourcePickerDialog(activity, channel, pm.playingSourceIndex) { index ->
            applyManualSource(index)
        }.show()
    }

    /** 真正切到用户指定的线路：换源弹窗与 TV 右键共用同一套交还内核/状态更新逻辑 */
    private fun applyManualSource(index: Int) {
        val pm = playerManager ?: return
        val channel = host.currentChannel ?: return
        val total = channel.sources.size
        if (index !in channel.sources.indices) return
        // 选中的就是当前线路时什么都别做：VLC 交还 Exo 后如果 switchToSource 因
        // 「同一下标」直接返回 false，会留下一个已停的 Exo，画面变黑。
        if (index == pm.playingSourceIndex) return
        // 兜底内核接管期间换源：先交还控制权，让 Exo 重新起播新线路。
        // 注意必须等用户真的选了某条线路再释放 VLC —— 放在弹窗之前会把
        // 「打开换源弹窗后又取消」变成黑屏：VLC 已停、Exo 也还停着。
        if (fallbackPlayer != null) {
            releaseVlcFallback()
            playerViewRef?.visibility = View.VISIBLE
            pm.setSuspended(false)
        }
        if (pm.switchToSource(index)) {
            host.currentLineLabel = "线路 ${index + 1}/$total"
            host.setStatus("${host.currentLineLabel} · 连接中…", R.color.yellow)
        }
    }

    /** TV 播放页右键：顺序切到当前频道的下一条线路，最后一条之后回到第一条 */
    fun switchSourceNext() {
        val pm = playerManager ?: return
        val channel = host.currentChannel ?: return
        val total = channel.sources.size
        if (total <= 1) {
            host.toast("当前频道只有一条线路，没有可切换的备用源")
            return
        }
        val next = (pm.playingSourceIndex + 1).coerceAtLeast(0) % total
        applyManualSource(next)
    }

    private fun initPlayer() {
        // 应用用户可调的缓冲参数。
        // 关键修正：Media3 的 DefaultLoadControl 要求 bufferForPlaybackMs 与
        // bufferForPlaybackAfterRebufferMs 都不能超过 minBufferMs，否则构造时直接抛
        // IllegalArgumentException —— 表现为「选中频道按确定瞬间闪退」。
        // 旧代码把上限误写为 maxS*1000，用户一旦调小「最小缓冲」或调大
        // 「起播缓冲/卡顿后缓冲」就会触发，这是本次电视端闪退的主因。
        val minS = host.playSettings.bufferMinS.coerceIn(2, 60)
        val maxS = host.playSettings.bufferMaxS.coerceIn(minS + 1, 120)
        val minBufferMs = minS * 1000
        val playStart = host.playSettings.playStartMs.coerceIn(200, minBufferMs)
        val rebuffer = host.playSettings.rebufferMs.coerceIn(200, minBufferMs)
        // 卡顿换源方式：开关打开 = 连续卡满设定秒数直接换线；关闭 = 沿用「窗口内卡顿次数」
        val stallBySecs = host.playSettings.stallSwitchBySecs
        val stallSecsMs = host.playSettings.stallSwitchSecs * 1000L
        // 按秒数模式：连续换线的冷却也用同一个秒数，
        // 否则会出现「卡 3 秒已经判定，却还要再等切源冷却 10 秒」的割裂感。
        val cooldownMs =
            if (stallBySecs) stallSecsMs else host.playSettings.stallCooldownS.coerceIn(2, 60) * 1000L
        // 直播延迟：0 = 交给 Media3 自动判断（约 3 个分片），>0 = 按用户设定的秒数往后站
        val liveDelayMs =
            host.playSettings.liveDelayS.coerceIn(0, PlaybackSettings.MAX_LIVE_DELAY) * 1000
        val pm = try {
            PlayerManager(
                activity,
                bufferMinMs = minBufferMs,
                bufferMaxMs = maxS * 1000,
                bufferForPlaybackMs = playStart,
                bufferForPlaybackAfterRebufferMs = rebuffer,
                liveDelayMs = liveDelayMs,
                switchCooldownMs = cooldownMs,
                decoderPriority = host.playSettings.decoderPriority
            )
        } catch (t: Throwable) {
            // 兜底：即便老盒子因奇怪参数/解码能力抛错，也绝不能闪退
            try {
                PlayerManager(
                    activity,
                    bufferMinMs = 15_000,
                    bufferMaxMs = 40_000,
                    bufferForPlaybackMs = 1_500,
                    bufferForPlaybackAfterRebufferMs = 1_500,
                    liveDelayMs = 0,
                    switchCooldownMs = cooldownMs,
                    decoderPriority = host.playSettings.decoderPriority
                )
            } catch (t2: Throwable) {
                host.toast("播放器初始化失败：${t2.message ?: t2.javaClass.simpleName}")
                return
            }
        }
        pm.maxRetry = host.playSettings.maxRetry
        // 播放质量回传总开关：关掉后一个包都不发（不是发了被服务端忽略）
        QualityReporter.enabledProvider = { host.playSettings.telemetryEnabled }
        // 服务端回执说「这份订阅里的线路已经对不上」时，立刻重拉一次列表，
        // 否则客户端会一直拿着已下线的旧地址反复失败（已在 5 分钟内限频）
        QualityReporter.onStaleSubscription = {
            host.runOnUi { host.refreshPlaylistNow() }
        }
        pm.setAudioOutputEnabled(host.playSettings.audioEnabled)
        // AC-3 / MP2 音轨自动交给软解内核（iptv-finder 源里很常见）
        pm.setAudioCompatEnabled(host.playSettings.audioCompat)
        lateinit var sd: StallDetector
        sd = StallDetector(
            onStall = stall@{
                // 用户可关闭「卡顿自动换线路」，关掉后只在状态条提示，不打断观看
                if (!host.playSettings.autoSwitchOnStall) return@stall
                // 注意：这里必须走「卡顿换线」专用入口。
                // 旧代码调用 switchToNextSource()，而该方法在已出过画面时会直接返回 false，
                // 所以即使打开开关也永远不会换线 —— 这就是「卡顿不切线路」的根因。
                val switched = pm.switchToNextSourceOnStall()
                if (switched) {
                    sd.onSourceSwitched()
                    host.runOnUi { host.toast("持续卡顿，已切换到下一条线路") }
                }
            },
            onStats = { buffers, dropped, bw ->
                // 丢帧回调非常频繁，未开启调试行时不要往主线程丢任务，避免播放时掉帧。
                // 写 tvDebug 而不是 tvStats：tvStats 归 setStatus() 独占，两者共用会被互相覆盖。
                if (host.playSettings.showStats) {
                    host.runOnUi {
                        host.debugStatsText = "缓冲：$buffers · 丢帧：$dropped · $bw Kbps"
                        host.updateDebugLine()
                    }
                }
            },
            windowMs = host.playSettings.stallWindowS.coerceIn(1, 60) * 1000L,
            stallCountThreshold = host.playSettings.stallCount.coerceIn(1, 10),
            cooldownMs = cooldownMs,
            // 按秒数模式：单次缓冲卡满 N 秒立即换线；关闭时保持原来的 10 秒硬卡死门槛
            switchBySeconds = stallBySecs,
            hardStallMs = if (stallBySecs) stallSecsMs else StallDetector.DEFAULT_HARD_STALL_MS,
            // 按秒数模式不设起播宽限：wasPlaying 已排除首屏缓冲，
            // 再压 8 秒会让「卡 N 秒换源」在切台后 8 秒内完全失效。
            graceMs = if (stallBySecs) 0L else 8_000L,
            // 用户主动暂停时不算卡顿，避免暂停久了被自动换线
            isPaused = { !pm.player.playWhenReady }
        )
        pm.player.addAnalyticsListener(sd)
        // 轨道信息（分辨率 / 码率 / 音视频编码）：调试行开启时展示，换台与自适应切码率都会刷新
        pm.onTrackInfo = { info: PlaybackTrackInfo ->
            host.runOnUi {
                host.debugTrackText = info.summary()
                host.updateDebugLine()
            }
        }
        pm.onSourceChanged = { _, idx, total ->
            // 播放器内部自动换线 / 手动换线都会走到这里：同步重置卡顿检测，
            // 否则 StallDetector 会把新线路起播缓冲算成上一条线路的卡顿。
            sd.onSourceSwitched()
            host.runOnUi {
                host.currentLineLabel = if (total > 1) "线路 ${idx + 1}/$total" else "直播"
                host.setStatus("${host.currentLineLabel} · 连接中…", R.color.yellow)
                // 换了线路就可能是完全不同的画面比例：丢掉上一条线路的放大倍数与视频尺寸
                host.lastVideoW = 0
                host.lastVideoH = 0
                host.resetAutoCrop()
                host.scheduleAutoCrop(3_000L)
            }
        }
        // 视频显示尺寸（已折算像素宽高比）：判断黑边的第一手依据。
        // 4:3 老频道在 16:9 屏上必然左右留黑，这个信息从轨道里就能拿到，
        // 比采样像素可靠得多 —— Exo 是把 SurfaceView 按比例缩小，采不到黑边。
        pm.onVideoSize = { vw, vh ->
            host.runOnUi {
                host.lastVideoW = vw
                host.lastVideoH = vh
                host.applyAspectCrop()
            }
        }
        // 起播看门狗（在 PlayerManager 内，随每次切源重新布防）自动换线后的提示
        pm.onStartTimeoutSwitched = {
            host.runOnUi { host.toast("这条线路无响应，已自动换线路") }
        }
        // 设备缺少 AC-3 / MP2 等音频解码器时：临时切换到 VLC 兜底内核（视频硬解 + 音频软解），
        // 保证这类频道一定出声；兜底内核也起不来时再退化为无声播放。
        pm.onAudioFallback = { source, codec ->
            host.runOnUi { startVlcFallback(source, codec) }
        }
        // HEVC（H.265）视频轨 Exo 解不了时：交给 VLC 内核解码，音频保持正常。
        pm.onVideoFallback = { source, codec ->
            host.runOnUi { startVlcFallback(source, codec, isVideo = true) }
        }
        pm.onReconnecting = { attempt ->
            host.runOnUi {
                host.setStatus(
                    "${host.currentLineLabel} · 信号恢复中（第 $attempt 次，不换台）",
                    R.color.yellow
                )
            }
        }
        // 画面彻底卡死且恢复无效时，看门狗会强制换到其他线路并在这里提示
        pm.onFreezeSwitched = { idx, total ->
            host.runOnUi {
                host.currentLineLabel = if (total > 1) "线路 ${idx + 1}/$total" else "直播"
                // 只在状态栏提示，不弹 toast：偶发一次换线很正常，弹窗反而打断观看
                host.setStatus("${host.currentLineLabel} · 画面卡顿，已切换线路", R.color.yellow)
            }
        }
        // 软解内核彻底卡死后自动换线：用户需要知道画面为什么从头来了一遍
        pm.onFallbackSwitched = { idx, total ->
            host.runOnUi {
                host.currentLineLabel = if (total > 1) "线路 ${idx + 1}/$total" else "直播"
                host.setStatus("${host.currentLineLabel} · 软解卡顿，换线路重试…", R.color.yellow)
            }
        }
        // 换线额度用完（这个频道的线路都不稳）：停止一切自动换线，留在当前线路继续重连
        pm.onAllSourcesStuck = {
            host.runOnUi {
                host.setStatus("${host.currentLineLabel} · 线路都不稳定，已停止自动换线", R.color.red)
                host.toast("这个频道的线路都不太稳，已停止自动换线；可手动换源，或稍后再试")
            }
        }
        pm.onError = { msg, code ->
            host.runOnUi { host.setStatus(host.friendlyError(msg, code), R.color.red) }
        }
        pm.onGiveUp = { msg ->
            host.runOnUi {
                // 只有一条线路、又没有备用源可换：与其让用户盯着失败的台，直接切到下一个频道。
                // 多线路频道维持原行为（提示后留在当前频道，等用户手动换源或稍后重试）。
                val singleSource = (host.currentChannel?.sources?.size ?: 0) <= 1
                if (singleSource) {
                    host.advanceToNextChannelOnFailure()
                } else {
                    host.toast(msg)
                    host.setStatus(msg, R.color.red)
                }
            }
        }

        // 缓冲/播放状态：转圈提示 + 状态栏如实反映当前是否真的在播
        // （旧版只在切源时改文字，播放成功后一直是「连接中…」，非常容易误判）
        pm.player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                host.pbLoading.visibility =
                    if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                host.updateMiniPlayButton()
                when (state) {
                    Player.STATE_READY -> {
                        host.setStatus("${host.currentLineLabel} · 播放中", R.color.green)
                        // 真正出画后再采样黑边：起播那一帧往往是全黑的，早了会误判
                        host.scheduleAutoCrop(2_000L)
                    }
                    Player.STATE_BUFFERING -> {
                        host.setStatus("${host.currentLineLabel} · 缓冲中…", R.color.yellow)
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // 列表页迷你卡的播放/暂停图标必须跟着真实状态走，
                // 否则在播放页暂停/继续后退回列表，图标还是旧的。
                host.updateMiniPlayButton()
            }
        })

        pm.attachView(ensurePlayerView())
        playerManager = pm
        stallDetector = sd
        host.applyVideoLayout()
        host.statsBar.visibility = View.VISIBLE
        host.tvDebug.visibility = if (host.playSettings.showStats) View.VISIBLE else View.GONE
    }

    /**
     * 创建（或按渲染方式重建）PlayerView 并挂到当前播放器。
     * surface 兼容性最好、更省电；texture 支持动画缩放，个别老盒子上用它更稳。
     */
    private fun ensurePlayerView(): PlayerView {
        val wantTexture = host.playSettings.renderMode == "texture"
        val existing = playerViewRef
        if (existing != null && existing.tag == host.playSettings.renderMode) {
            playerManager?.let { existing.player = it.player }
            return existing
        }
        existing?.player = null
        host.videoHost.removeAllViews()
        val layout = if (wantTexture) R.layout.view_player_texture else R.layout.view_player_surface
        val pv = activity.layoutInflater.inflate(layout, host.videoHost, false) as PlayerView
        pv.tag = host.playSettings.renderMode
        host.videoHost.addView(pv)
        playerViewRef = pv
        playerManager?.let { pv.player = it.player }
        return pv
    }

    // ── VLC 兜底内核 ─────────────────────────────────────────────

    /**
     * VLC 侧的直播缓存时长，跟随用户的「直播延迟」设置。
     *
     * 下限 4 秒：低于一个 HLS 分片就必然在每个分片边界停一下；
     * 上限 15 秒：VLC 的 demux 缓存是整段 TS 驻留内存，再大对小盒子不划算。
     * 用户选「自动」(0) 时用 8 秒——VLC 没有 Exo 那种按窗口自动计算的机制，
     * 必须给个固定值，8 秒约等于一个半分片，是最稳的折中。
     */
    private fun vlcCachingMs(): Int {
        val s = host.playSettings.liveDelayS
        if (s <= 0) return 8_000
        return (s * 1000).coerceIn(4_000, 15_000)
    }

    /**
     * 启动 VLC 兜底内核：视频优先硬解、驱动不允许时自动退回软解，音频由 FFmpeg 解码，
     * 专门解决 AC-3 / E-AC-3 / MP2 音轨「有画面没声音」的问题。
     *
     * @param codecLabel 识别到的音频编码（AC-3、MP2…），仅用于状态提示
     */
    private fun startVlcFallback(
        source: Source,
        codecLabel: String = "音频",
        isVideo: Boolean = false
    ) {
        // 先抓一帧旧画面，再往下走：Exo 一 stop 它的 surface 就黑，而 VLC 从建 SurfaceView
        // 到出首帧还要 1~2 秒，这段黑洞就是「切软解黑屏一下」。抓帧是异步的（PixelCopy），
        // 但只有一帧的工夫（约 16~50ms），Exo 在这期间照常播放，用户看不出来。
        val token = ++kernelSwitchToken
        val urlAtStart = playerManager?.playingUrl
        captureSwitchFrame { bmp ->
            // 抓帧期间换了台 / 又切了一次内核：这次结果作废，交给新的那次去处理。
            // 不拦的话会拿着上一条流去起 VLC，把新频道的播放顶掉。
            if (token != kernelSwitchToken || playerManager?.playingUrl != urlAtStart) {
                bmp?.recycle()
                return@captureSwitchFrame
            }
            startVlcFallbackNow(source, codecLabel, bmp, isVideo)
        }
    }

    /**
     * 真正的切换动作。原样保留原来的顺序，只多了一步「把旧画面贴上去」。
     *
     * @param frame 切换前抓到的最后一帧；null 表示这台设备抓不到（API<24、不支持 PixelCopy、
     *              自定义缩放模式），此时行为与旧版完全一致，只是少了那层遮挡。
     */
    private fun startVlcFallbackNow(
        source: Source,
        codecLabel: String,
        frame: Bitmap?,
        isVideo: Boolean = false
    ) {
        val pm = playerManager
        if (pm == null) {
            frame?.recycle()
            return
        }
        // 同一时间只保留一个兜底内核
        releaseVlcFallback()
        // 换内核不等于换画面：沿用主内核已经算出的黑边结论，不要清成「完整画面」，
        // 否则首帧会先按未裁切的比例出来、稍后再放大铺满（「上下拉一下」）
        host.resetAutoCropKeepResult()
        // 必须在停 Exo 之前贴上去，否则中间会露出一帧黑
        if (frame != null) showSwitchFrame(frame)
        // 必须先停掉 Exo：硬解码器实例有限，Exo 不释放 VLC 就起不来
        pm.setSuspended(true)
        playerViewRef?.visibility = View.GONE
        host.pbLoading.visibility = View.VISIBLE
        // 编码名缺失时避免出现「音频 音频」「H.265 H.265」的重复文案。
        // 视频兜底用「H.265 视频」，音频兜底保持原来的「AC-3 音频」等文案不变。
        val reasonDesc = if (isVideo) {
            if (codecLabel.isBlank()) "H.265 视频" else "$codecLabel 视频"
        } else {
            if (codecLabel.isBlank() || codecLabel == "音频") "音频" else "$codecLabel 音频"
        }
        host.setStatus("${host.currentLineLabel} · $reasonDesc，兼容内核启动中…", R.color.yellow)

        var handled = false

        fun giveUp(reason: String) {
            if (handled) return
            handled = true
            // 先放掉 VLC 再决定下一步：盒子上的 MediaCodec 实例有限，
            // 不释放它，接下来无论是换线还是回到 Exo 都起不来
            releaseVlcFallback()
            playerViewRef?.visibility = View.VISIBLE

            // ① 优先换线路。软解管线已经救不回来（重建到上限仍然定格）时，
            //    重启同一条线路只是原地打转 —— 那正是「MP2 那几个频道老是卡」的由来。
            //    libvlc 本身起不来属于全局问题，换成哪条都一样，跳过换线省十几秒。
            if (VlcFallbackPlayer.isLineFailure(reason) &&
                playerManager?.switchToNextSourceAfterFallbackFailure() == true
            ) {
                host.pbLoading.visibility = View.VISIBLE
                host.toast("这条线路软解卡住了，换线路重试")
                return
            }

            // ② 所有线路的软解都失败过，才降级回主内核。
            host.pbLoading.visibility = View.GONE
            if (isVideo) {
                // HEVC 视频兜底失败：声音本来正常，回到 Exo 时恢复音轨，不能按音频失败处理。
                playerManager?.continueWithoutAudio(false)
                host.toast("$reasonDesc 解码失败（$reason），已回到主内核播放")
                host.setStatus(
                    "${host.currentLineLabel} · H.265 解码不可用，已回到主内核",
                    R.color.yellow
                )
            } else {
                playerManager?.continueWithoutAudio()
                host.toast("$reasonDesc 软解失败（$reason），已转为无声播放")
                host.setStatus(
                    "${host.currentLineLabel} · 音频编码不支持，已无声播放",
                    R.color.yellow
                )
            }
        }

        val fallback = VlcFallbackPlayer(
            activity,
            host.videoHost,
            // 这个回调要幂等：横竖屏切换后内核会按新尺寸重建一次，重建完成同样会回调，
            // 此时只需把转圈收掉、状态恢复成「播放中」，不能当成二次起播处理。
            onPrepared = preparedCb@{
                if (handled) return@preparedCb
                fallbackTimeoutRunnable?.let { uiHandler.removeCallbacks(it) }
                fallbackTimeoutRunnable = null
                host.pbLoading.visibility = View.GONE
                host.updateMiniPlayButton()
                // 出画后再按轨道比例定一次画幅：软解频道以前完全不走比例判断，
                // 手机上就一直留着左右黑边（这里补上，且与主内核同一套规则）。
                // force：VLC 重建管线（转屏、卡死恢复）后是新实例，画幅要重灌一遍。
                host.applyAspectCrop(silent = true, force = true)
                // VLC 的 Playing 事件代表音视频轨都已解出来，这时候是真的有声音了
                val playingDesc = if (isVideo) "$reasonDesc 解码" else "$reasonDesc 软解"
                host.setStatus(
                    "${host.currentLineLabel} · 播放中（$playingDesc）",
                    R.color.green
                )
                // 首帧已经出来了，但先别急着揭掉那张静止图：setVideoScale 是异步下发，
                // Playing 后 400ms / 1200ms 还有重试，画幅可能在这期间才真正生效。
                // 多盖这一会儿，就把「画面上下拉一下」藏在了静止画面后面。
                hideSwitchFrame(switchFrameHoldMs())
                // 软解路径出画更慢，多等一会儿再采样黑边
                host.scheduleAutoCrop(3_500L)
            },
            onFailed = { reason -> giveUp(reason) },
            // 横竖屏切换 / 画面比例变化时 VLC 要按新尺寸重建视频输出：
            // 给个转圈提示，避免用户以为卡住了（重建约 0.5–1.5 秒）
            onRestarting = {
                if (!handled) {
                    host.pbLoading.visibility = View.VISIBLE
                    host.setStatus("${host.currentLineLabel} · 画面重排中…", R.color.yellow)
                    // 重建期间 VLC 的画面会短暂消失/错位。静止图还在的话就继续盖着并重新计时，
                    // 否则用户会先看到「往右一拉」、再看到「上下缩一下」。
                    extendSwitchFrameHold(switchFrameHoldMs())
                }
            },
            // 与 Exo 侧的「直播延迟」同量级：用户把这个值调大后，两条内核都要跟着变厚，
            // 否则同一频道换内核就换了一套缓冲表现，用户会觉得「一会儿稳一会儿卡」。
            networkCachingMs = vlcCachingMs()
        )
        fallbackPlayer = fallback
        // 新实例的 zoomMode 是默认的 fit，必须先把「当前决策」原样灌进去，
        // 再按轨道比例重新判一次（force：换了内核要重灌，不能因为「决策没变」就跳过）。
        host.applyVideoLayout()
        // 切软解前 Exo 已经把轨道尺寸记下来了：这里立刻按同一套规则决定画幅，
        // 不用等出画后再采样，软解频道从第一帧起就和主内核一致。
        host.applyAspectCrop(silent = true, force = true)
        if (!fallback.play(source.url)) {
            // play() 内部已回调 onFailed，这里兜住「没有任何回调」的极端情况
            giveUp("启动失败")
            return
        }
        // VLC 自带硬解失败自动降级，不需要像 IJK 那样换一套参数重试，超时即判失败
        val timeout = Runnable { giveUp("启动超时") }
        fallbackTimeoutRunnable = timeout
        uiHandler.postDelayed(timeout, FALLBACK_START_TIMEOUT_MS)
    }

    /** 释放兜底内核（如果有）。调用方负责恢复 PlayerView 的显示。 */
    fun releaseVlcFallback() {
        fallbackTimeoutRunnable?.let { uiHandler.removeCallbacks(it) }
        fallbackTimeoutRunnable = null
        val fb = fallbackPlayer
        try {
            fb?.release()
        } catch (t: Throwable) {
            // 个别盒子上 libvlc 释放可能抛异常：绝不能因此中断换台/退出流程
        } finally {
            fallbackPlayer = null
            // 内核都放掉了，那张静止图留着就是冻住的画面，必须一起收掉
            clearSwitchFrame()
        }
    }

    /** 释放主内核与卡顿检测器（重建播放引擎、退出应用时用） */
    fun releaseEngine() {
        stallDetector?.release()
        stallDetector = null
        playerManager?.release()
        playerManager = null
        playerViewRef?.player = null
        playerViewRef = null
    }

    // ── 换内核时的「旧画面静止图」─────────────────────────────────
    // 见 kernelSwitchFrame 的注释：用来抹掉 Exo 停播到 VLC 出画之间的黑色空洞，
    // 顺带把 VLC 画幅下发的那一下跳动藏在静止画面后面。

    /**
     * 抓当前正在显示的这一帧。必须在停 Exo 之前调用。
     *
     * 抓不到一律回调 null（由调用方走原来的路径），**任何情况下都不影响播放**：
     * API<24、设备不支持 PixelCopy（个别盒子/DRM）、surface 无效、内存不足都算在内。
     */
    private fun captureSwitchFrame(onDone: (Bitmap?) -> Unit) {
        val pv = playerViewRef
        if (pv == null || pv.visibility != View.VISIBLE) return onDone(null)
        if (host.pagePlayer.visibility != View.VISIBLE) return onDone(null)
        // 自定义缩放会把播放视图撑得比屏幕大（靠视图尺寸实现），整屏贴图对不上位置，
        // 贴上去反而会露出错位的画面 —— 这一档干脆不贴。
        if (host.playSettings.zoomMode == "scale") return onDone(null)
        val hostW = host.videoHost.width
        val hostH = host.videoHost.height
        if (hostW <= 0 || hostH <= 0) return onDone(null)
        val target = pv.videoSurfaceView

        if (host.playSettings.renderMode == "texture") {
            // 按 TextureView 自己的尺寸取图（不做缩放）：贴回去时要按它的真实位置 1:1 摆，
            // 若这里就拉成整屏，FIT 模式下的 4:3 频道会被横向拉长。
            val tv = target as? TextureView
            if (tv == null || !tv.isAvailable || tv.width <= 0 || tv.height <= 0) return onDone(null)
            return onDone(runCatching { tv.getBitmap(tv.width, tv.height) }.getOrNull())
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return onDone(null)
        val sv = target as? SurfaceView ?: return onDone(null)
        if (!sv.holder.surface.isValid) return onDone(null)
        val w = sv.width
        val h = sv.height
        if (w <= 0 || h <= 0) return onDone(null)
        // 一整屏位图，4K 盒子上约 33MB。分配失败就放弃遮挡，让切换走老路。
        val dst = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            return onDone(null)
        }

        // 只交付一次，且必须交付一次。
        // 「必须」：PixelCopy 的回调在 surface 被销毁等情况下可能永远不来，
        //         那样 VLC 就永远不会被启动，频道会卡在「有画面没声音」——
        //         所以加一道超时，到点就按「抓不到」继续切换。
        // 「只交付一次」：超时先到之后，迟到的回调只负责回收自己的位图。
        var finished = false
        val timeout = Runnable {
            if (finished) return@Runnable
            finished = true
            onDone(null)
        }
        uiHandler.postDelayed(timeout, SWITCH_FRAME_CAPTURE_TIMEOUT_MS)

        try {
            // srcRect 传 null = 抓整张 surface，自动缩放到 dst。
            // 绝不能传 Rect(0,0,sv.width,sv.height)：sv 是视图尺寸（竖屏约 1256×706），
            // 而 surface 的实际像素可能更大（如 1920×1080）。用视图尺寸当 srcRect 只会
            // 抓到左上角 1256×706 那一块（完整画面的 65%），再贴回全宽视图就放大了
            // 1920/1256≈1.53 倍 —— 正是竖屏切换瞬间「画面突然放大、台标变大」的根因。
            // 传 null 后 dst 拿到的是完整画面按比例缩到视图尺寸，贴回去 1:1，不放大。
            PixelCopy.request(sv, null, dst, { result ->
                if (finished) {
                    // 已经按超时走掉了，这张图没人用，回收掉
                    if (!dst.isRecycled) dst.recycle()
                    return@request
                }
                finished = true
                uiHandler.removeCallbacks(timeout)
                if (result == PixelCopy.SUCCESS) {
                    onDone(dst)
                } else {
                    dst.recycle()
                    onDone(null)
                }
            }, uiHandler)
        } catch (t: Throwable) {
            // 部分盒子/DRM 内容不支持拷贝：这一轮不遮挡
            finished = true
            uiHandler.removeCallbacks(timeout)
            if (!dst.isRecycled) dst.recycle()
            onDone(null)
        }
    }

    /** 把抓到的旧画面贴到播放区最上层（转圈和顶部栏仍在它之上） */
    private fun showSwitchFrame(bmp: Bitmap) {
        clearSwitchFrame()
        if (host.pagePlayer.visibility != View.VISIBLE) {
            bmp.recycle()
            return
        }
        val iv = ImageView(activity).apply {
            layoutParams = frameLayoutParamsFor()
            // 抓的就是那一块区域的原始像素，必须 1:1 铺回去，留一点缩放差都会看到错位
            scaleType = ImageView.ScaleType.FIT_XY
            setImageBitmap(bmp)
            // 只负责挡黑，不参与交互（否则会把遥控焦点和点击从播放页截走）
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        // videoHost 是第 0 个子view，插在 1 就是「盖住画面、但在转圈与顶部栏之下」
        host.pagePlayer.addView(iv, 1)
        kernelSwitchFrame = iv
        kernelSwitchBitmap = bmp
    }

    /**
     * 覆盖层在播放区里的摆放位置。
     *
     * 视频层（SurfaceView / TextureView）不一定等于播放区大小：
     * - FIT（默认）：按比例内缩，两侧或上下留黑边，比播放区小；
     * - ZOOM（裁切铺满）：被摆得比播放区大，多出的部分由父布局裁掉；
     * - FILL（拉伸）：正好等于播放区。
     * 所以不能简单地 MATCH_PARENT + FIT_XY，否则前两种都会画面错位/变形。
     * 拿不到几何信息时退回整屏，与旧行为一致。
     */
    private fun frameLayoutParamsFor(): FrameLayout.LayoutParams {
        val full = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        val target = playerViewRef?.videoSurfaceView ?: return full
        val w = target.width
        val h = target.height
        if (w <= 0 || h <= 0) return full
        val targetLoc = IntArray(2)
        val hostLoc = IntArray(2)
        try {
            target.getLocationInWindow(targetLoc)
            host.pagePlayer.getLocationInWindow(hostLoc)
        } catch (t: Throwable) {
            return full
        }
        // ZOOM 时这两个值可能是负数，负 margin 正好还原「超出播放区被裁掉」的效果
        return FrameLayout.LayoutParams(w, h).apply {
            leftMargin = targetLoc[0] - hostLoc[0]
            topMargin = targetLoc[1] - hostLoc[1]
        }
    }

    /** 淡出并回收静止图；delayMs 给「画幅还没下发完」留出遮挡时间 */
    private fun hideSwitchFrame(delayMs: Long = 0L) {
        // 已经安排过就不要再排一次：VLC 重建管线（转屏、卡死恢复）后会再回调一次 onPrepared
        if (kernelSwitchFrame == null || kernelSwitchHidePending) return
        kernelSwitchHidePending = true
        val start = Runnable {
            kernelSwitchHidePending = false
            kernelSwitchHideRunnable = null
            // 这里刻意不清 kernelSwitchFrame / kernelSwitchBitmap：
            // 因为接下来要淡出 200ms，这期间用户完全可能换台，
            // clearSwitchFrame() 还得靠这两个引用把旧画面立刻摘掉。
            // 真正清空放在动画结束（fadeOutFrame 内），并核对引用没被换掉。
            val iv = kernelSwitchFrame ?: return@Runnable
            val bmp = kernelSwitchBitmap
            fadeOutFrame(iv, bmp)
        }
        kernelSwitchHideRunnable = start
        if (delayMs > 0L) uiHandler.postDelayed(start, delayMs) else start.run()
    }

    /**
     * 静止图该盖多久。
     *
     * 横屏：等 setVideoScale 的重试（400/1200ms）落定即可。
     * 竖屏：VLC 的 vout 要按「宽高互换」的窗口重建一次，重建前后画面会先偏一下、
     * 再缩一下 —— 那正是竖屏下「先往右拉、再上下拉」的来源，需要盖得更久。
     */
    private fun switchFrameHoldMs(): Long {
        // 优先按画面区实际比例判断；起播瞬间还没量到尺寸时退回系统方向
        val w = host.videoHost.width
        val h = host.videoHost.height
        val portrait = if (w > 0 && h > 0) {
            h > w
        } else {
            activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        }
        if (!portrait) return SWITCH_FRAME_HOLD_MS
        // 竖屏：视频层已经按视频比例定尺寸（VlcFallbackPlayer.fitAspect），
        // 出画即最终几何，不再需要用长遮挡去藏「拉一下」—— 盖住首帧前的黑就够。
        // 拿不到轨道比例时 fitAspect 不会启用，退回旧的长遮挡。
        return if (host.lastVideoW > 0 && host.lastVideoH > 0) SWITCH_FRAME_HOLD_VERTICAL_FIT_MS
        else SWITCH_FRAME_HOLD_VERTICAL_MS
    }

    /** 重新开始遮挡计时（VLC 重建 vout 时用）：已经在淡出/已揭开就不管了 */
    private fun extendSwitchFrameHold(delayMs: Long) {
        if (kernelSwitchFrame == null) return
        kernelSwitchHideRunnable?.let { uiHandler.removeCallbacks(it) }
        kernelSwitchHideRunnable = null
        kernelSwitchHidePending = false
        hideSwitchFrame(delayMs)
    }

    private fun fadeOutFrame(iv: ImageView, bmp: Bitmap?) {
        fun finish() {
            // 只有引用仍指向这一次的对象才清空：淡出期间可能已经贴上了新一轮的图，
            // 那两张属于下一轮，不能被这里顺手清掉（否则那张图就再也没人回收了）。
            if (kernelSwitchFrame === iv) kernelSwitchFrame = null
            if (kernelSwitchBitmap === bmp) kernelSwitchBitmap = null
            detachFrameView(iv)
            recycleFrameBitmap(bmp)
        }
        try {
            iv.animate().cancel()
            iv.animate().alpha(0f).setDuration(SWITCH_FRAME_FADE_MS)
                .withEndAction { finish() }.start()
        } catch (t: Throwable) {
            // 动画起不来就直接摘掉，别让冻住的画面留在屏幕上
            finish()
        }
    }

    /**
     * 立刻收掉静止图（切台、失败降级、退出播放页时用，不等淡出）。
     *
     * 关键：淡出要等 480ms 才真正开始，这期间那层图还挂在屏幕上。
     * 所以这里必须在「还在等」的阶段就把它摘掉，否则切台后会有半秒
     * 盖着上一台的静止画面 —— 比黑屏难受得多。
     */
    private fun clearSwitchFrame() {
        // 排期中的淡出必须一起撤掉：不撤的话它到点会执行，把下一轮刚贴上去的新图淡掉
        kernelSwitchHideRunnable?.let { uiHandler.removeCallbacks(it) }
        kernelSwitchHideRunnable = null
        kernelSwitchHidePending = false
        val iv = kernelSwitchFrame ?: return
        kernelSwitchFrame = null
        val bmp = kernelSwitchBitmap
        kernelSwitchBitmap = null
        detachFrameView(iv)
        recycleFrameBitmap(bmp)
    }

    private fun detachFrameView(iv: ImageView) {
        try {
            (iv.parent as? android.view.ViewGroup)?.removeView(iv)
        } catch (t: Throwable) {
            // 已经不在树上了
        }
    }

    private fun recycleFrameBitmap(bmp: Bitmap?) {
        if (bmp == null) return
        try {
            if (!bmp.isRecycled) bmp.recycle()
        } catch (t: Throwable) {
            // 忽略：回收失败最多是多占一点内存，绝不能让播放流程崩
        }
    }

    /** 兜底内核没有 PlayerView 控制条：遥控确认键直接暂停/继续 */
    fun toggleFallbackPlayback() {
        val fb = fallbackPlayer ?: return
        // 焦点停在顶部栏按钮上时，这一下属于按钮（换源/返回/全屏），
        // 触发暂停会把「点换源」变成「已暂停」，必须挡掉。
        if (host.isFocusOnTopBarButton()) return
        val playing = fb.togglePlayPause()
        host.toast(if (playing) "继续播放" else "已暂停")
    }
}

/** VLC 兜底内核启动超时：超时视为不可用，回退到 Exo 无声播放 */
private const val FALLBACK_START_TIMEOUT_MS = 12_000L

/**
 * 换内核时那层「旧画面静止图」，在 VLC 出首帧之后再压多久才淡出。
 *
 * 要盖住两件事：① VLC 首帧之前那块黑洞；② setVideoScale 是异步下发，
 * Playing 之后 400ms / 1200ms 各有一次重试，画幅可能到那时才真正生效
 * （表现为画面「上下拉一下」）。
 *
 * 1.83 实测：只盖 480ms 不够 —— 裁切是在 1200ms 那次重试才真正落到屏幕上的。
 * 这里取 1300ms，把最后一次重试连同它的渲染延迟一起盖住。
 * 代价是揭开前多定格约半秒，但覆盖层显示的是切换前的同一路画面，
 * 观感是「画面稍稍停了一下」，比看得见的比例跳变好得多。
 */
private const val SWITCH_FRAME_HOLD_MS = 1_300L

/**
 * 竖屏下的遮挡时长：VLC 要按宽高互换的窗口重建一次 vout（约 1–2 秒），
 * 重建前后的位移与缩放都在这一段里，必须整段盖住。
 */
private const val SWITCH_FRAME_HOLD_VERTICAL_MS = 2_200L

/**
 * 竖屏 + 已按视频比例定视频层尺寸时的遮挡时长。
 *
 * 这一档的几何已经被钉死在渲染缓冲上（VlcFallbackPlayer.fitBufferSize）：
 * 缓冲 / 窗口 / libvlc 视口恒定同一个尺寸，视图只负责显示多大，任何重排都到不了屏幕上。
 * 所以静止图不再需要拿去盖「缩放动作」，只盖住 VLC 首帧之前那块黑就够。
 *
 * 1.86 取 1 秒、1.87 取 2.1 秒都是为了让遮挡替几何兜底，代价是切开后要干等一两秒；
 * 1.88 从根上修好之后压到 0.7 秒 —— Playing 事件本身就代表已经有画面了，
 * 多出来的这点只是让首帧稳定一帧再揭开。
 */
private const val SWITCH_FRAME_HOLD_VERTICAL_FIT_MS = 700L

/** 静止图淡出时长：太长会像卡了一下，太短又能看到硬切 */
private const val SWITCH_FRAME_FADE_MS = 200L

/**
 * 抓「切换前最后一帧」的超时。
 *
 * PixelCopy 的回调在 surface 被销毁、DRM 内容、个别盒子上可能永远不返回；
 * 而抓帧没回来，后面的切换动作就不会发生 —— 表现是「有画面没声音」一直不好。
 * 到点按「抓不到」继续走，最多损失一层遮挡，绝不阻塞播放。
 */
private const val SWITCH_FRAME_CAPTURE_TIMEOUT_MS = 400L

package com.iptv.player.player

import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.analytics.AnalyticsListener
import kotlin.math.max

/**
 * 卡顿检测器：
 *
 * 两类卡顿都要能发现，否则会出现「明明一直转圈，却从不换线路」：
 *  1. 间歇卡顿：播放中进入缓冲、持续超过 [minStallMs] 后恢复，窗口内累计到阈值算一次；
 *  2. 硬卡死：进入缓冲后长时间回不到 READY（分片一直拉不到）。
 *     旧实现只统计「离开缓冲」的时刻，永久卡在缓冲态的频道因此永远不计数——
 *     这是「卡顿不自动换线」的另一个根因，这里用定时巡检补上。
 *
 * 丢帧只做统计展示、不作为切源依据（盒子解码能力差异很大，丢几帧很正常）。
 */
class StallDetector(
    private val onStall: () -> Unit,
    private val onStats: ((bufferCount: Int, droppedFrames: Int, bwKbps: Long) -> Unit)? = null,
    private val windowMs: Long = 12_000L,
    private val stallCountThreshold: Int = 3,
    private val cooldownMs: Long = 10_000L,
    /** 单次缓冲至少持续多久才算一次卡顿 */
    private val minStallMs: Long = 1_500L,
    /** 起播后多久内不统计卡顿（首屏缓冲不算） */
    private val graceMs: Long = 8_000L,
    /**
     * 持续缓冲超过该时长直接判定为硬卡死，一次即触发换线。
     *
     * 从 8 秒放宽到 10 秒：HLS 分片普遍 6 秒，弱源拉一个分片要 8–12 秒是常态，
     * 卡在 8 秒等于把「正常慢分片」当成「线路废了」，换线反而让观众多黑屏一次。
     *
     * 设置里的「卡顿持续 N 秒直接换源」打开时，这里会换成用户填的秒数。
     */
    private val hardStallMs: Long = DEFAULT_HARD_STALL_MS,
    /**
     * true = 按「连续卡顿秒数」判定换源：单次缓冲卡满 [hardStallMs] 立即换线，
     * 不再累计「窗口内卡顿次数」。
     *
     * 这是设置里「卡顿持续多少秒直接换源」开关在检测层的落地：电视上用户只能看到
     * 画面一直转圈，等第二次、第三次卡顿才动作太迟钝；关掉开关则完全回到旧的次数判定。
     */
    private val switchBySeconds: Boolean = false,
    /** 用户是否主动暂停：暂停时不应把「停在缓冲态」算成卡顿，更不能因此换线 */
    private val isPaused: () -> Boolean = { false }
) : AnalyticsListener {

    companion object {
        /** 关闭「按秒数换源」时的硬卡死门槛：连续缓冲 10 秒才换线 */
        const val DEFAULT_HARD_STALL_MS = 10_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val stallTimestamps = ArrayDeque<Long>()
    private var wasPlaying = false
    private var bufferStartedAt = 0L
    private var lastTriggerMs = 0L
    private var startedAtMs = System.currentTimeMillis()
    private var droppedFramesAccum = 0
    private var bandwidthKbps = 0L
    /** 当前是否停在缓冲态：硬卡死定时器据此决定要不要继续观察 */
    private var buffering = false

    /**
     * 单次缓冲算不算一次卡顿的实际门槛。
     *
     * 用户可以把统计窗口调到 1 秒级（设置里已放开下限）。若门槛仍是固定的 1.5 秒，
     * 窗口内永远攒不出一次卡顿，「统计窗口」就成了摆设。这里让门槛跟着窗口收缩，下限 300 毫秒：
     * 窗口 ≥ 4.5 秒时仍是原来的 1.5 秒，老配置行为完全不变。
     */
    private val effectiveMinStallMs: Long =
        minStallMs.coerceAtMost((windowMs / 3).coerceAtLeast(300L))

    private val hardStallCheck = object : Runnable {
        override fun run() {
            if (!buffering || bufferStartedAt <= 0L) return
            if (isPaused()) {
                // 用户暂停期间不判卡顿
                buffering = false
                bufferStartedAt = 0L
                return
            }
            val now = System.currentTimeMillis()
            if (now - bufferStartedAt < hardStallMs) {
                handler.postDelayed(this, hardStallMs)
                return
            }
            recordStall(now, hard = true)
            // 换线失败（单线路 / 冷却中）时继续观察，别让这条线路永久卡在黑屏
            if (buffering) {
                bufferStartedAt = System.currentTimeMillis()
                handler.postDelayed(this, hardStallMs)
            }
        }
    }

    override fun onPlaybackStateChanged(
        eventTime: AnalyticsListener.EventTime,
        state: Int
    ) {
        val now = System.currentTimeMillis()
        when (state) {
            Player.STATE_READY -> {
                // 离开缓冲态：先结算本次缓冲时长，再清理状态。
                // 顺序很重要：recordStall 可能同步触发换线并回调 onSourceSwitched，
                // 若在它之后再写状态，会把新线路的计数状态覆盖掉。
                val bufferedMs = if (bufferStartedAt > 0L) now - bufferStartedAt else 0L
                bufferStartedAt = 0L
                buffering = false
                handler.removeCallbacks(hardStallCheck)
                wasPlaying = true
                // 按秒数模式只看「单次缓冲卡了多久」，恢复后不再累计次数
                if (!switchBySeconds && bufferedMs >= effectiveMinStallMs) recordStall(now)
            }
            Player.STATE_BUFFERING -> {
                if (isPaused()) {
                    // 用户暂停时不累计卡顿时长
                    buffering = false
                    bufferStartedAt = 0L
                    handler.removeCallbacks(hardStallCheck)
                } else if (wasPlaying && now - startedAtMs >= graceMs) {
                    // 只有"曾播放过再进入缓冲"才算，起播首次缓冲不计
                    buffering = true
                    if (bufferStartedAt <= 0L) {
                        bufferStartedAt = now
                        handler.removeCallbacks(hardStallCheck)
                        handler.postDelayed(hardStallCheck, hardStallMs)
                    }
                }
            }
            Player.STATE_ENDED, Player.STATE_IDLE -> {
                wasPlaying = false
                buffering = false
                bufferStartedAt = 0L
                handler.removeCallbacks(hardStallCheck)
            }
        }
        prune()
        onStats?.invoke(stallTimestamps.size, droppedFramesAccum, bandwidthKbps)
    }

    override fun onDroppedVideoFrames(
        eventTime: AnalyticsListener.EventTime,
        droppedFrames: Int,
        elapsedMs: Long
    ) {
        // 仅统计展示：盒子解码能力差异大，丢帧不代表网络卡，不能据此换源
        droppedFramesAccum += droppedFrames
        prune()
        onStats?.invoke(stallTimestamps.size, droppedFramesAccum, bandwidthKbps)
    }

    override fun onBandwidthEstimate(
        eventTime: AnalyticsListener.EventTime,
        totalLoadTimeMs: Int,
        totalBytesLoaded: Long,
        bitrateEstimate: Long
    ) {
        // bitrateEstimate 单位为 bit/s，换算为 Kbps
        bandwidthKbps = bitrateEstimate / 1000
    }

    /** 切换线路后由外部调用：清空计数、重置起播宽限期并进入冷却 */
    fun onSourceSwitched() {
        handler.removeCallbacks(hardStallCheck)
        stallTimestamps.clear()
        droppedFramesAccum = 0
        wasPlaying = false
        buffering = false
        bufferStartedAt = 0L
        startedAtMs = System.currentTimeMillis()
        lastTriggerMs = System.currentTimeMillis()
    }

    /** 播放器释放时调用，移除定时任务，避免界面销毁后仍持有引用 */
    fun release() {
        handler.removeCallbacks(hardStallCheck)
        buffering = false
        bufferStartedAt = 0L
    }

    /**
     * @param hard true = 持续缓冲卡满设定秒数（硬卡死），单次即触发；
     *             false = 间歇卡顿恢复，累计到窗口内次数阈值才触发（仅旧模式使用）。
     */
    private fun recordStall(now: Long, hard: Boolean = false) {
        // 先按窗口剔除过期记录：窗口被调短后，很久以前那次卡顿不能继续算进「窗口内次数」，
        // 否则窗口设多短都不影响判定，等于设置失效。
        while (stallTimestamps.isNotEmpty() && now - stallTimestamps.first() > windowMs) {
            stallTimestamps.removeFirst()
        }
        stallTimestamps.addLast(now)
        // 按秒数模式不累计次数，只有硬卡死一条触发路径
        val reached = hard || (!switchBySeconds && stallTimestamps.size >= stallCountThreshold)
        if (!reached) return
        // 按秒数模式不再叠加本层冷却：换线准入已由 SourceSwitchPolicy 统一把关，
        // 两层各扣一次「切源冷却」会让「卡 3 秒就换」实际变成 20 秒才换。
        if (!switchBySeconds && now - lastTriggerMs < cooldownMs) return

        lastTriggerMs = now
        stallTimestamps.clear()
        // 先清掉缓冲起点：onStall 里可能同步切源并回调 onSourceSwitched，
        // 之后的硬卡死定时器不应该把新线路的起播缓冲当成旧线路的卡顿。
        bufferStartedAt = 0L
        handler.removeCallbacks(hardStallCheck)
        onStall()
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        while (stallTimestamps.isNotEmpty() && now - stallTimestamps.first() > windowMs) {
            stallTimestamps.removeFirst()
        }
        // 丢帧计数缓慢衰减，避免长期累积
        droppedFramesAccum = max(0, droppedFramesAccum - 1)
    }
}

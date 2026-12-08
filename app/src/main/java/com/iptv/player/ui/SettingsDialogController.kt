package com.iptv.player.ui

import android.view.View
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.iptv.player.R
import com.iptv.player.config.HttpCompat
import com.iptv.player.config.PlaybackSettings
import com.iptv.player.config.UiLayoutPrefs
import com.iptv.player.data.Channel

/**
 * 播放参数设置弹窗。
 *
 * 从 MainActivity 中整体抽出，Activity 只保留「打开弹窗」这一行调用。
 * 这里只负责读取 / 写回 [PlaybackSettings]，所有会动到播放器的动作
 * （重建引擎、重新起播、立即应用画面比例等）都通过 [Host] 交回 Activity 执行，
 * 保证弹窗本身不持有播放器状态。
 *
 * 两条硬规则（与拆分前一致）：
 * 1) 数值项一律不用 EditText。电视遥控器上没有数字键，改成「选中数值按确定 →
 *    弹数字键盘 → 输完再按确定才写入」。
 * 2) 保存后立刻重建播放引擎并重新加载当前频道，避免「改完参数不重启应用不生效」。
 */
class SettingsDialogController(
    private val activity: AppCompatActivity,
    private val playSettings: PlaybackSettings,
    private val uiLayoutPrefs: UiLayoutPrefs,
    private val host: Host
) {

    /** 弹窗需要 Activity 侧配合的动作 */
    interface Host {
        /** 本次启动以来成功完成的订阅源刷新轮数 */
        val sourceRefreshRounds: Int

        /** 上一轮订阅源刷新的结果描述 */
        val sourceRefreshResultText: String

        /** 当前刷新任务序号：进行中的旧任务据此作废 */
        val sourceRefreshToken: Int

        fun toast(message: String)
        fun scheduleSourceRefresh()
        fun performSourceRefresh(seq: Int)

        /** 播放页当前是否可见 */
        fun isPlayerShowing(): Boolean

        /** 当前正在播放的频道（未起播时为 null） */
        fun currentChannelOrNull(): Channel?

        fun rebuildPlayer()
        fun openChannel(channel: Channel)

        /** 画面比例 / 自动去黑边设置变化后的立即应用（不打断播放） */
        fun applyVideoLayoutSettingsChange()

        /** 同步调试统计行的显示 / 隐藏 */
        fun setStatsVisible(visible: Boolean)

        fun setAudioCompatEnabled(enabled: Boolean)
        fun setAudioOutputEnabled(enabled: Boolean)

        /** 延迟重建 Activity（切换手机 / TV 布局后生效） */
        fun recreateDelayed(delayMs: Long)
    }

    fun show() {
        val view = activity.layoutInflater.inflate(R.layout.dialog_settings, null)
        setupCollapsibleSections(view)
        val vWindow = view.findViewById<TextView>(R.id.vStallWindow)
        val vStallSecs = view.findViewById<TextView>(R.id.vStallSecs)
        val vCount = view.findViewById<TextView>(R.id.vStallCount)
        val vCooldown = view.findViewById<TextView>(R.id.vCooldown)
        val vBufMin = view.findViewById<TextView>(R.id.vBufferMin)
        val vBufMax = view.findViewById<TextView>(R.id.vBufferMax)
        val vPlayStart = view.findViewById<TextView>(R.id.vPlayStart)
        val vRebuffer = view.findViewById<TextView>(R.id.vRebuffer)
        val vLiveDelay = view.findViewById<TextView>(R.id.vLiveDelay)
        val vRetry = view.findViewById<TextView>(R.id.vMaxRetry)
        val cbStats = view.findViewById<CheckBox>(R.id.cbShowStats)
        val cbTelemetry = view.findViewById<CheckBox>(R.id.cbTelemetry)
        val cbInsecure = view.findViewById<CheckBox>(R.id.cbInsecureTls)
        val cbAutoSwitch = view.findViewById<CheckBox>(R.id.cbAutoSwitch)
        val cbSwitchBySecs = view.findViewById<CheckBox>(R.id.cbSwitchBySecs)
        val spZoom = view.findViewById<Spinner>(R.id.spZoomMode)
        val vZoomScale = view.findViewById<TextView>(R.id.vZoomScale)
        val spDecoder = view.findViewById<Spinner>(R.id.spDecoder)
        val spRender = view.findViewById<Spinner>(R.id.spRender)
        val cbAudio = view.findViewById<CheckBox>(R.id.cbAudio)
        val cbAudioCompat = view.findViewById<CheckBox>(R.id.cbAudioCompat)
        val cbAutoCrop = view.findViewById<CheckBox>(R.id.cbAutoCrop)
        val spCropStrength = view.findViewById<Spinner>(R.id.spCropStrength)
        val spSourceRefresh = view.findViewById<Spinner>(R.id.spSourceRefresh)
        val vRefreshCount = view.findViewById<TextView>(R.id.vRefreshCount)
        val vRefreshResult = view.findViewById<TextView>(R.id.vRefreshResult)
        val rowLayoutMode = view.findViewById<View>(R.id.layoutModeRow)
        val spLayoutMode = view.findViewById<Spinner>(R.id.spLayoutMode)
        // 界面布局入口：手机与 TV 都收进设置弹窗，两端共用同一个下拉
        rowLayoutMode.visibility = View.VISIBLE
        val layoutModeValues = arrayOf(
            UiLayoutPrefs.MODE_AUTO, UiLayoutPrefs.MODE_PHONE, UiLayoutPrefs.MODE_TV
        )
        spLayoutMode.setSelection(
            layoutModeValues.indexOf(uiLayoutPrefs.mode).coerceAtLeast(0)
        )
        val zoomValues = activity.resources.getStringArray(R.array.zoom_mode_values)
        val decoderValues = activity.resources.getStringArray(R.array.decoder_values)
        val renderValues = activity.resources.getStringArray(R.array.render_values)

        // 档位位置 0..4 → 0/10/20/30/60 分钟
        val refreshMinutesOptions = listOf(0, 10, 20, 30, 60)
        spSourceRefresh.setSelection(
            refreshMinutesOptions.indexOf(playSettings.sourceRefreshMin).coerceAtLeast(0)
        )
        vRefreshCount.text = "${host.sourceRefreshRounds} 次"
        vRefreshResult.text = host.sourceRefreshResultText

        // 数值项：选中后按确定弹数字键盘，确认才写入 tag/text
        NumberFieldBinder.bind(activity, vWindow, "卡顿统计窗口", playSettings.stallWindowS, 1, 60, " 秒") { host.toast(it) }
        // 卡顿持续秒数：开关打开时按它直接换源，关闭时不参与判定
        NumberFieldBinder.bind(
            activity, vStallSecs, "卡顿持续多少秒换源", playSettings.stallSwitchSecs,
            PlaybackSettings.MIN_STALL_SECS, PlaybackSettings.MAX_STALL_SECS, " 秒"
        ) { host.toast(it) }
        NumberFieldBinder.bind(activity, vCount, "窗口内卡顿几次后切源", playSettings.stallCount, 1, 10, " 次") { host.toast(it) }
        NumberFieldBinder.bind(activity, vCooldown, "切源冷却", playSettings.stallCooldownS, 3, 60, " 秒") { host.toast(it) }
        NumberFieldBinder.bind(activity, vRetry, "连续失败重试上限", playSettings.maxRetry, 1, 20, " 次") { host.toast(it) }
        NumberFieldBinder.bind(activity, vBufMin, "最小缓冲", playSettings.bufferMinS, 5, 60, " 秒") { host.toast(it) }
        NumberFieldBinder.bind(activity, vBufMax, "最大缓冲", playSettings.bufferMaxS, 10, 120, " 秒") { host.toast(it) }
        NumberFieldBinder.bind(activity, vPlayStart, "起播缓冲", playSettings.playStartMs, 200, 20000, " 毫秒") { host.toast(it) }
        NumberFieldBinder.bind(activity, vRebuffer, "卡顿后缓冲", playSettings.rebufferMs, 200, 20000, " 毫秒") { host.toast(it) }
        NumberFieldBinder.bind(
            activity, vLiveDelay, "直播延迟", playSettings.liveDelayS, 0,
            PlaybackSettings.MAX_LIVE_DELAY, " 秒"
        ) { host.toast(it) }
        NumberFieldBinder.bind(activity, vZoomScale, "自定义缩放", playSettings.zoomScalePct, 50, 200, " %") { host.toast(it) }

        cbStats.isChecked = playSettings.showStats
        cbTelemetry.isChecked = playSettings.telemetryEnabled
        cbInsecure.isChecked = playSettings.insecureTls
        cbAutoSwitch.isChecked = playSettings.autoSwitchOnStall
        cbSwitchBySecs.isChecked = playSettings.stallSwitchBySecs
        spZoom.setSelection(zoomValues.indexOf(playSettings.zoomMode).coerceAtLeast(0))
        spDecoder.setSelection(decoderValues.indexOf(playSettings.decoderPriority).coerceAtLeast(0))
        spRender.setSelection(renderValues.indexOf(playSettings.renderMode).coerceAtLeast(0))
        cbAudio.isChecked = playSettings.audioEnabled
        cbAudioCompat.isChecked = playSettings.audioCompat
        cbAutoCrop.isChecked = playSettings.autoCrop
        spCropStrength.setSelection(playSettings.autoCropStrength.coerceIn(0, 3))

        val dialog = AlertDialog.Builder(activity)
            .setTitle("播放参数设置")
            .setView(view)
            .setPositiveButton("保存") { _, _ ->
                // 先记录旧值：只有真正变化时才需要重建播放器/视图
                val oldTls = playSettings.insecureTls
                val oldZoomMode = playSettings.zoomMode
                val oldZoomScale = playSettings.zoomScalePct
                val oldDecoder = playSettings.decoderPriority
                val oldRender = playSettings.renderMode
                val oldAudio = playSettings.audioEnabled
                val oldAutoCrop = playSettings.autoCrop
                val oldCropStrength = playSettings.autoCropStrength
                val oldRefreshMin = playSettings.sourceRefreshMin
                val oldLayoutMode = uiLayoutPrefs.mode
                // 这一组只影响「播放引擎怎么建」与「卡顿检测策略」，
                // 全部在 PlayerManager / StallDetector 构造时读取，改完必须重建才生效
                val oldEngine = listOf(
                    playSettings.stallSwitchBySecs, playSettings.stallSwitchSecs,
                    playSettings.stallWindowS, playSettings.stallCount, playSettings.stallCooldownS,
                    playSettings.bufferMinS, playSettings.bufferMaxS, playSettings.playStartMs,
                    playSettings.rebufferMs, playSettings.liveDelayS, playSettings.maxRetry
                )

                playSettings.stallWindowS = NumberFieldBinder.valueOr(vWindow, PlaybackSettings.DEF_STALL_WINDOW)
                playSettings.stallCount = NumberFieldBinder.valueOr(vCount, PlaybackSettings.DEF_STALL_COUNT)
                playSettings.stallCooldownS = NumberFieldBinder.valueOr(vCooldown, PlaybackSettings.DEF_STALL_COOLDOWN)
                playSettings.stallSwitchBySecs = cbSwitchBySecs.isChecked
                playSettings.stallSwitchSecs =
                    NumberFieldBinder.valueOr(vStallSecs, PlaybackSettings.DEF_STALL_SECS)
                playSettings.bufferMinS = NumberFieldBinder.valueOr(vBufMin, PlaybackSettings.DEF_BUFFER_MIN)
                playSettings.bufferMaxS = NumberFieldBinder.valueOr(vBufMax, PlaybackSettings.DEF_BUFFER_MAX)
                playSettings.playStartMs = NumberFieldBinder.valueOr(vPlayStart, PlaybackSettings.DEF_PLAY_START)
                playSettings.rebufferMs = NumberFieldBinder.valueOr(vRebuffer, PlaybackSettings.DEF_REBUFFER)
                playSettings.liveDelayS = NumberFieldBinder.valueOr(vLiveDelay, PlaybackSettings.DEF_LIVE_DELAY)
                playSettings.maxRetry = NumberFieldBinder.valueOr(vRetry, PlaybackSettings.DEF_MAX_RETRY)
                playSettings.showStats = cbStats.isChecked
                playSettings.telemetryEnabled = cbTelemetry.isChecked
                playSettings.autoSwitchOnStall = cbAutoSwitch.isChecked
                playSettings.zoomMode = zoomValues[spZoom.selectedItemPosition.coerceIn(0, zoomValues.size - 1)]
                playSettings.zoomScalePct = NumberFieldBinder.valueOr(vZoomScale, PlaybackSettings.DEF_ZOOM_SCALE).coerceIn(50, 200)
                playSettings.decoderPriority =
                    decoderValues[spDecoder.selectedItemPosition.coerceIn(0, decoderValues.size - 1)]
                playSettings.renderMode =
                    renderValues[spRender.selectedItemPosition.coerceIn(0, renderValues.size - 1)]
                playSettings.audioEnabled = cbAudio.isChecked
                playSettings.audioCompat = cbAudioCompat.isChecked
                playSettings.autoCrop = cbAutoCrop.isChecked
                playSettings.autoCropStrength = spCropStrength.selectedItemPosition.coerceIn(0, 3)
                // 刷新档位变化（含开启/关闭）后立即重排定时任务
                val newRefreshMin = refreshMinutesOptions[
                    spSourceRefresh.selectedItemPosition.coerceIn(0, refreshMinutesOptions.size - 1)
                ]
                if (newRefreshMin != oldRefreshMin) {
                    playSettings.sourceRefreshMin = newRefreshMin
                    host.scheduleSourceRefresh()
                    // 首次开启时立刻跑一轮，不必干等一个完整周期才知道有没有生效
                    if (oldRefreshMin == 0 && newRefreshMin > 0) {
                        host.performSourceRefresh(host.sourceRefreshToken)
                    }
                }

                HttpCompat.allowInsecureTls = playSettings.insecureTls
                host.setStatsVisible(playSettings.showStats)

                val engineNow = listOf(
                    playSettings.stallSwitchBySecs, playSettings.stallSwitchSecs,
                    playSettings.stallWindowS, playSettings.stallCount, playSettings.stallCooldownS,
                    playSettings.bufferMinS, playSettings.bufferMaxS, playSettings.playStartMs,
                    playSettings.rebufferMs, playSettings.liveDelayS, playSettings.maxRetry
                )
                // 证书 / 解码器 / 渲染方式都在播放器或视图创建时固定，必须重建后生效；
                // 缓冲与卡顿参数同理 —— 以前漏了这一组，用户改完「毫无反应」。
                val needRebuild = oldTls != playSettings.insecureTls ||
                    oldDecoder != playSettings.decoderPriority ||
                    oldRender != playSettings.renderMode ||
                    oldEngine != engineNow

                if (needRebuild) {
                    val wasPlaying = host.isPlayerShowing()
                    val channel = host.currentChannelOrNull()
                    host.rebuildPlayer()
                    if (wasPlaying && channel != null) {
                        // 正在看直播：直接按新参数重新起播，用户不用退出频道再进来
                        host.openChannel(channel)
                        host.toast("已按新参数重新加载当前频道")
                    } else {
                        host.toast("参数已保存，进入频道时生效")
                    }
                } else {
                    // 画面比例/缩放可以立即生效，不打断播放
                    val zoomChanged = oldZoomMode != playSettings.zoomMode ||
                        oldZoomScale != playSettings.zoomScalePct
                    if (zoomChanged || oldAutoCrop != playSettings.autoCrop ||
                        oldCropStrength != playSettings.autoCropStrength
                    ) {
                        // 比例或开关变了：先撤掉上一轮自动放大，再按新设置重排；
                        // 开关重新打开时立刻按视频比例判一次，像素采样作为补充
                        host.applyVideoLayoutSettingsChange()
                    }
                    // 音频兼容开关对下一条频道/下一次识别生效，不需要重建播放器
                    host.setAudioCompatEnabled(playSettings.audioCompat)
                    // 音频开关立即生效
                    if (oldAudio != playSettings.audioEnabled) {
                        host.setAudioOutputEnabled(playSettings.audioEnabled)
                        host.toast(if (playSettings.audioEnabled) "已开启声音" else "已关闭声音（仅视频）")
                    } else {
                        host.toast("参数已保存")
                    }
                }

                // 界面布局：从设置弹窗的下拉切换（手机 / TV 通用）。变化才重建，避免无谓闪一下。
                val newLayoutMode = layoutModeValues[
                    spLayoutMode.selectedItemPosition.coerceIn(0, layoutModeValues.size - 1)
                ]
                if (newLayoutMode != oldLayoutMode) {
                    uiLayoutPrefs.mode = newLayoutMode
                    host.toast(activity.getString(R.string.layout_switched, uiLayoutPrefs.modeLabel))
                    host.recreateDelayed(350L)
                }
            }
            .setNeutralButton("恢复默认") { _, _ ->
                playSettings.reset()
                // 档位被清零：立即撤销已排期的定时刷新，不等当前这一轮到点才停
                host.scheduleSourceRefresh()
                host.toast("已恢复默认参数")
                // 重开一次让界面上的数值同步成默认值（旧实现只弹个 toast，界面还是旧数字）
                activity.window?.decorView?.post { show() }
            }
            .setNegativeButton("取消", null)
            .create()

        // 强制深色弹窗背景 + 浅色标题：系统浅色模式下也不会出现「白底白字」
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_dark)
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)
                ?.setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        dialog.show()
    }

    /**
     * 设置弹窗分组折叠：点标题（遥控器确定键或触摸）展开/收起对应分组。
     * 只切换分组内容的 visibility，不改任何控件的值 —— 保存逻辑仍在「保存」里统一读取。
     */
    private fun setupCollapsibleSections(view: View) {
        val sections = listOf(
            Triple(R.id.headerStall, R.id.bodyStall, R.id.arrowStall),
            Triple(R.id.headerBuffer, R.id.bodyBuffer, R.id.arrowBuffer),
            Triple(R.id.headerVideo, R.id.bodyVideo, R.id.arrowVideo),
            Triple(R.id.headerRefresh, R.id.bodyRefresh, R.id.arrowRefresh)
        )
        for ((headerId, bodyId, arrowId) in sections) {
            val header = view.findViewById<View>(headerId)
            val body = view.findViewById<View>(bodyId)
            val arrow = view.findViewById<TextView>(arrowId)
            fun syncArrow() {
                arrow.text = if (body.visibility == View.VISIBLE) "收起 ▴" else "展开 ▾"
            }
            syncArrow()
            header.setOnClickListener {
                body.visibility =
                    if (body.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                syncArrow()
            }
        }
    }
}

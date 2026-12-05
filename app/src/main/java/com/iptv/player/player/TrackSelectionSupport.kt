package com.iptv.player.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer

/**
 * 轨道信息采集与音轨/字幕选择（从 PlayerManager 抽出）。
 *
 * 只依赖传进来的 [ExoPlayer]，不碰 PlayerManager 的换源/看门狗状态，
 * 因此这部分代码可以独立演进，主播放管理器只保留薄委托。
 */
internal object TrackSelectionSupport {

    /** 汇总当前选中轨道的分辨率、码率与音视频编码；一条都没选出来时返回 null */
    fun collect(tracks: Tracks): PlaybackTrackInfo? {
        var width = 0
        var height = 0
        var videoMime: String? = null
        var audioMime: String? = null
        var bitrate = 0L
        for (group in tracks.groups) {
            for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                val format = group.getTrackFormat(i)
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> {
                        if (format.width > 0) width = format.width
                        if (format.height > 0) height = format.height
                        format.sampleMimeType?.let { videoMime = it }
                        if (format.bitrate > 0) bitrate = format.bitrate.toLong()
                    }
                    C.TRACK_TYPE_AUDIO -> format.sampleMimeType?.let { audioMime = it }
                }
            }
        }
        if (width <= 0 && height <= 0 && videoMime == null && audioMime == null) return null
        return PlaybackTrackInfo(width, height, videoMime, audioMime, bitrate)
    }

    /** 列出某类轨道（C.TRACK_TYPE_AUDIO / C.TRACK_TYPE_TEXT）的全部候选 */
    fun choices(player: ExoPlayer, type: Int): List<TrackChoice> {
        val result = mutableListOf<TrackChoice>()
        val groups = player.currentTracks.groups
        for (gi in groups.indices) {
            val group = groups[gi]
            if (group.type != type) continue
            for (ti in 0 until group.length) {
                val format = group.getTrackFormat(ti)
                result.add(
                    TrackChoice(
                        label = buildLabel(format, result.size),
                        language = format.language,
                        groupIndex = gi,
                        trackIndex = ti,
                        selected = group.isTrackSelected(ti)
                    )
                )
            }
        }
        return result
    }

    /** 选中指定音轨/字幕轨；choice 传 null 表示关闭该类轨道（如关闭字幕） */
    fun select(player: ExoPlayer, type: Int, choice: TrackChoice?) {
        val builder = player.trackSelectionParameters.buildUpon()
        if (choice == null) {
            builder.setTrackTypeDisabled(type, true)
        } else {
            val groups = player.currentTracks.groups
            if (choice.groupIndex !in groups.indices) return
            val group = groups[choice.groupIndex].mediaTrackGroup
            builder.setTrackTypeDisabled(type, false)
            builder.setOverrideForType(TrackSelectionOverride(group, choice.trackIndex))
        }
        player.trackSelectionParameters = builder.build()
    }

    /** 换台时清掉手动覆盖，避免上一频道的选择影响新频道 */
    fun clear(player: ExoPlayer) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
    }

    private fun buildLabel(format: Format, index: Int): String {
        val name = format.label?.takeIf { it.isNotBlank() }
            ?: format.language?.takeIf { it.isNotBlank() }
            ?: "轨道 ${index + 1}"
        val codec = codecShortName(format.sampleMimeType)
        return if (codec != null) "$name · $codec" else name
    }
}

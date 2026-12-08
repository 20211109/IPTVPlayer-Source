package com.iptv.player.player

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.datasource.HttpDataSource

/**
 * 播放错误判定（从 PlayerManager 抽出，主播放管理器拆分的一部分）。
 *
 * 这里全部是无状态函数：只根据异常对象/轨道信息下结论，不读写播放器状态，
 * 因此可以脱离播放器单独推理与测试。PlayerManager 保留同名私有函数作为
 * 薄委托，避免改动大量调用点。
 */
internal object PlaybackErrorUtils {

    /**
     * 判断一个 2004(BAD_HTTP_STATUS) 错误是否由 HTTP 404 分片缺失引起。
     * Media3 把 404 分片统一归为 2004；沿 cause 链找 InvalidResponseCodeException.responseCode==404，
     * 再辅以文案特征兜底（不同 Media3 版本包装层级可能不同）。
     * 只有确属 404 才静默；403/5xx 等真实线路故障仍照常上报，不被误伤。
     */
    fun isHttp404(error: PlaybackException): Boolean {
        if (httpStatus(error) == 404) return true
        return causeChainMentionsStatus(error, 404)
    }

    /**
     * 沿 cause 链取 HTTP 状态码。
     *
     * 这里直接读 [HttpDataSource.InvalidResponseCodeException] 的 public final 字段，
     * 不用反射：该异常没有 getResponseCode()，反射每次必抛 NoSuchMethodException
     * 被 catch 吞掉，导致 403/404/410 判定从未生效。
     */
    fun httpStatus(error: PlaybackException): Int? {
        var node: Throwable? = error
        var depth = 0
        while (node != null && depth++ < 12) {
            if (node is HttpDataSource.InvalidResponseCodeException) return node.responseCode
            node = node.cause
        }
        return null
    }

    /**
     * 文案兜底：只在「Response code: NNN」「HTTP NNN」这类明确形态上命中。
     *
     * 不用裸 `contains("404")`：异常文案里通常带着完整 URL，频道地址里出现 404/403
     * 这类数字会被误判成状态码，进而把一条本来正常的线路当成死线路立刻切走。
     */
    fun causeChainMentionsStatus(error: PlaybackException, code: Int): Boolean {
        var node: Throwable? = error
        var depth = 0
        while (node != null && depth++ < 12) {
            val text = node.message
            if (text != null &&
                (text.contains("Response code: $code", ignoreCase = true) ||
                    text.contains("HTTP $code", ignoreCase = true))
            ) {
                return true
            }
            node = node.cause
        }
        return false
    }

    /**
     * 该错误是否说明「这条线路本身不可用」，从而值得立刻换源。
     *
     * 只认明确的 HTTP 状态：403（拒绝/防盗链）、404（地址失效）、410（已删除），
     * 以及 Media3 的「文件不存在」。超时、连接被重置、分片解析失败都可能是瞬时抖动，
     * 不在此列 —— 那些要先给线路完整起播窗口，否则会把本可播的源误杀。
     */
    fun isFatalSourceError(error: PlaybackException): Boolean {
        val code = error.errorCode
        if (code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) return true
        if (code != PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) return false
        val status = httpStatus(error)
        if (status != null) return status == 403 || status == 404 || status == 410
        // 拿不到字段时（个别包装层没有透传异常对象）再退回文案判断
        return causeChainMentionsStatus(error, 403) ||
            causeChainMentionsStatus(error, 404) ||
            causeChainMentionsStatus(error, 410)
    }

    /** HEVC 与 H.265 是同一编码；Media3 的标准 mime 是 video/hevc，个别源写成 video/h265 */
    fun isHevcMime(mime: String?): Boolean {
        if (mime.isNullOrBlank()) return false
        return mime.equals("video/hevc", ignoreCase = true) ||
            mime.equals("video/h265", ignoreCase = true)
    }

    /**
     * MPEG-2 视频轨（老式 TS 直播流常见）。
     *
     * Android 电视盒子基本不提供 MPEG-2 硬解，Exo 拿到这种流的典型表现是：
     * 状态一路走到 READY、时间轴照走、进度条在动，但**一帧画面都不出**（黑屏）。
     * 既不会报错，也无法靠「无声」检测出来，只能按编码直接判定这条线路不可用。
     */
    fun isMpeg2Mime(mime: String?): Boolean {
        if (mime.isNullOrBlank()) return false
        return mime.equals("video/mpeg2", ignoreCase = true) ||
            mime.equals("video/mp2v", ignoreCase = true)
    }

    /** 当前选中视频轨是否 MPEG-2（与 [hasUnsupportedHevcTrack] 同样只认选中组） */
    fun hasMpeg2VideoTrack(tracks: Tracks): Boolean {
        val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        val selected = videoGroups.filter { it.isSelected }
        val target = if (selected.isNotEmpty()) selected else videoGroups
        for (group in target) {
            for (i in 0 until group.length) {
                val mime = try {
                    group.getTrackFormat(i).sampleMimeType
                } catch (t: Throwable) {
                    null
                }
                if (isMpeg2Mime(mime)) return true
            }
        }
        return false
    }

    /**
     * 视频轨是否被 Exo 明确判定为不支持（支持时不触发兜底，避免影响正常 HEVC 频道）。
     *
     * 只看**当前选中**的轨道组：多视频轨的 HLS 里，未选中的 HEVC 轨不被支持时，
     * 若全量扫描会把选中的、本来能正常播的 H.264 频道切到 VLC。
     * 一个视频组都没选中时（轨道刚回调、选择结果还没落地）退回全量扫描。
     */
    fun hasUnsupportedHevcTrack(tracks: Tracks): Boolean {
        val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        val selected = videoGroups.filter { it.isSelected }
        val target = if (selected.isNotEmpty()) selected else videoGroups
        for (group in target) {
            if (group.isSupported) continue
            for (i in 0 until group.length) {
                val mime = try {
                    group.getTrackFormat(i).sampleMimeType
                } catch (t: Throwable) {
                    null
                }
                if (isHevcMime(mime)) return true
            }
        }
        return false
    }

    /** 解码器类错误码：初始化失败 / 超出能力 / 格式不支持 */
    fun isVideoDecodeErrorCode(code: Int): Boolean =
        code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED

    /**
     * 把播放错误归一成上报用的原因码（质量回传的 `reason` 字段）。
     *
     * 只保留能指导运维的几类：超时 / 403 防盗链 / 分片缺失 / 解码失败 / 网络不通，
     * 其余统一给 `other`。取值刻意用短英文常量，服务端可直接分组统计。
     */
    fun failureReason(error: PlaybackException): String {
        val code = error.errorCode
        if (code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) return "segment_missing"
        if (code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
            val status = httpStatus(error)
            if (status != null) {
                return when {
                    status == 403 -> "http_403"
                    status == 401 -> "http_401"
                    status == 404 || status == 410 -> "segment_missing"
                    status in 500..599 -> "http_5xx"
                    else -> "http_$status"
                }
            }
            // 拿不到 status 字段时退回文案判断（个别包装层不透传异常对象）
            if (causeChainMentionsStatus(error, 403)) return "http_403"
            if (causeChainMentionsStatus(error, 404)) return "segment_missing"
            return "http_bad_status"
        }
        if (code == PlaybackException.ERROR_CODE_TIMEOUT ||
            code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        ) {
            return "timeout"
        }
        if (code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        ) {
            return "network"
        }
        if (isVideoDecodeErrorCode(code) || isAudioDecodeError(error) ||
            code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
        ) {
            return "decode"
        }
        return "other"
    }

    /**
     * 判断错误是否由「音频解码器不支持」引起。
     * Media3 里音频/视频解码失败共用 4001(初始化失败)/4003(超出能力)/4004(格式不支持)，
     * 靠错误文案里的音频关键字区分；不能只凭错误码就把视频也关掉。
     */
    fun isAudioDecodeError(error: PlaybackException): Boolean {
        val code = error.errorCode
        // 音频输出通道自身的初始化/写入失败：一定与音频相关，无需再看文案
        if (code == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        ) {
            return true
        }
        if (code != PlaybackException.ERROR_CODE_DECODER_INIT_FAILED &&
            code != PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES &&
            code != PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
        ) {
            return false
        }
        var text = (error.message ?: "").lowercase()
        var cause: Throwable? = error.cause
        var depth = 0
        while (cause != null && depth++ < 8) {
            text += " " + (cause.message ?: "").lowercase()
            cause = cause.cause
        }
        return text.contains("audio") || text.contains("mp2") ||
            text.contains("mpeg audio") || text.contains("ac3") ||
            text.contains("eac3") || text.contains("dts")
    }
}

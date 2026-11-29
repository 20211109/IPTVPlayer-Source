package com.iptv.player.config

import android.content.Context

/**
 * 可调播放参数：全部落在 SharedPreferences，用户可在「设置」弹窗里修改，实时生效于下次起播/检测。
 */
class PlaybackSettings(context: Context) {

    private val sp = context.getSharedPreferences("playback_settings", Context.MODE_PRIVATE)

    companion object {
        const val KEY_STALL_WINDOW = "stall_window_s"          // 卡顿统计窗口（秒）
        const val KEY_STALL_COUNT = "stall_count"              // 窗口内卡顿次数阈值
        const val KEY_STALL_COOLDOWN = "stall_cooldown_s"      // 切源冷却（秒）
        // 换 key：v1.26 起默认缓冲加大（10/25 → 15/40，卡顿后 3s → 4s），
        // 老用户 SharedPreferences 里如果存过旧值，换 key 才能让新默认值生效。
        const val KEY_BUFFER_MIN = "buffer_min_s_v2"           // 最小缓冲（秒）
        const val KEY_BUFFER_MAX = "buffer_max_s_v2"           // 最大缓冲（秒）
        const val KEY_PLAY_START = "play_start_ms_v2"          // 起播缓冲（毫秒）
        const val KEY_REBUFFER = "rebuffer_ms_v2"              // 卡顿后起播缓冲（毫秒）
        // 直播延迟：播放点落后直播边缘多少秒。落后越多，手里常备的分片越多，
        // 网络抖一下也不必立刻转圈——这是「稳定优先」最有效的一个旋钮。
        const val KEY_LIVE_DELAY = "live_delay_s_v1"
        const val KEY_SHOW_STATS = "show_stats"                // 是否显示调试状态条
        const val KEY_MAX_RETRY = "max_retry"                  // 连续失败熔断阈值
        // 换 key：改为「默认开启」。老版本里该键已写入 false，换 key 才能让新默认对老用户生效。
        const val KEY_INSECURE_TLS = "insecure_tls_v2"         // 是否忽略证书校验（自签名源）
        // 换 key：默认值从「关闭」改为「开启」。
        // 旧版本用 v2 键写入过 false，换 key 才能让新默认对老用户生效；
        // 不想要换线的用户仍可在设置里手动关掉。
        const val KEY_AUTO_SWITCH = "auto_switch_on_stall_v3"  // 持续卡顿后是否自动换线路
        // AC-3 / MP2 等音轨自动交给软解内核（iptv-finder 源里这类编码很常见）
        const val KEY_AUDIO_COMPAT = "audio_compat_v1"
        // 检测到左右黑边时自动裁切铺满（换台/换源会重新判断）
        const val KEY_AUTO_CROP = "auto_crop_v1"
        // 去黑边档位：决定「多大比例差才动手」，动手时一律整幅裁切铺满
        const val KEY_AUTO_CROP_STRENGTH = "auto_crop_strength_v1"
        // 订阅源定时刷新间隔（分钟）：0=关闭，10/20/30/60。只刷已启用的源，失败保留本地缓存。
        const val KEY_SOURCE_REFRESH_MIN = "source_refresh_min_v1"

        // 画面缩放 / 比例
        const val KEY_ZOOM_MODE = "zoom_mode"                  // fit / stretch / crop / scale
        const val KEY_ZOOM_SCALE = "zoom_scale_pct"            // 自定义缩放百分比 50–200
        // 解码与渲染
        const val KEY_DECODER_PRIORITY = "decoder_priority"    // auto / hardware / software
        const val KEY_RENDER_MODE = "render_mode"              // surface / texture
        const val KEY_AUDIO_ENABLED = "audio_enabled"          // 关掉即「仅视频」
        // 视频强制软解：部分机顶盒硬解 MPEG-2/H.264 会局部花屏，开启后两个内核都走软解
        const val KEY_FORCE_SOFT_VIDEO = "force_soft_video"
        // 全程 VLC 模式（三档）：auto=1.96 行为 / soft=全程VLC全软解 / hard=全程VLC视频硬解
        // 换 key 是为了让 1.99 存过布尔开关的用户迁移到新档位（见 vlcMode 的 getter）
        const val KEY_VLC_MODE = "vlc_mode_v1"
        const val VLC_MODE_AUTO = "auto"
        const val VLC_MODE_SOFT = "soft"
        const val VLC_MODE_HARD = "hard"

        // 默认值
        const val DEF_STALL_WINDOW = 12
        const val DEF_STALL_COUNT = 3
        const val DEF_STALL_COOLDOWN = 10
        // 直播源分片一般 5 秒一个：最小缓冲 15 秒 = 常备三个分片，
        // 最大 40 秒可吸收弱网抖动（超出直播窗口的部分会被自动忽略）。
        const val DEF_BUFFER_MIN = 15
        const val DEF_BUFFER_MAX = 40
        const val DEF_PLAY_START = 1500
        // 卡顿后至少攒够 4 秒再恢复，否则刚恢复就再次耗尽形成连环卡顿
        const val DEF_REBUFFER = 4000
        /**
         * 默认 0 = 交给 Media3 自动。
         *
         * 自动档并不是「贴着直播边缘」：HLS 的默认目标是 3 倍分片时长
         * （6 秒分片 → 18 秒），本身就留了两三个分片的余量。再叠加
         * PlayerManager 里「每卡一次自动后移 3 秒」的增量，弱网会自己越站越远。
         * 所以默认不写死数值，避免在分片时长不同的源上反而把缓冲调薄。
         */
        const val DEF_LIVE_DELAY = 0
        /** 上限：再大就会超出多数免费源只保留 3～5 个分片的窗口，反而取不到 */
        const val MAX_LIVE_DELAY = 40
        const val DEF_MAX_RETRY = 6
        const val DEF_ZOOM_MODE = "fit"
        const val DEF_ZOOM_SCALE = 100
        const val DEF_DECODER_PRIORITY = "auto"
        const val DEF_RENDER_MODE = "surface"
        /** 视频强制软解默认关闭：保持 1.96 行为，只在该机顶盒硬解花屏时由用户手动打开 */
        const val DEF_FORCE_SOFT_VIDEO = false
        /** 全程 VLC 默认关闭（auto）：完全保持 1.96 行为 */
        const val DEF_VLC_MODE = VLC_MODE_AUTO
        /** 定时刷新默认关闭：新功能不擅自定时走网络流量 */
        const val DEF_SOURCE_REFRESH_MIN = 0
    }

    var stallWindowS: Int
        get() = sp.getInt(KEY_STALL_WINDOW, DEF_STALL_WINDOW)
        set(v) = sp.edit().putInt(KEY_STALL_WINDOW, v).apply()

    var stallCount: Int
        get() = sp.getInt(KEY_STALL_COUNT, DEF_STALL_COUNT)
        set(v) = sp.edit().putInt(KEY_STALL_COUNT, v).apply()

    var stallCooldownS: Int
        get() = sp.getInt(KEY_STALL_COOLDOWN, DEF_STALL_COOLDOWN)
        set(v) = sp.edit().putInt(KEY_STALL_COOLDOWN, v).apply()

    var bufferMinS: Int
        get() = sp.getInt(KEY_BUFFER_MIN, DEF_BUFFER_MIN)
        set(v) = sp.edit().putInt(KEY_BUFFER_MIN, v).apply()

    var bufferMaxS: Int
        get() = sp.getInt(KEY_BUFFER_MAX, DEF_BUFFER_MAX)
        set(v) = sp.edit().putInt(KEY_BUFFER_MAX, v).apply()

    var playStartMs: Int
        get() = sp.getInt(KEY_PLAY_START, DEF_PLAY_START)
        set(v) = sp.edit().putInt(KEY_PLAY_START, v).apply()

    var rebufferMs: Int
        get() = sp.getInt(KEY_REBUFFER, DEF_REBUFFER)
        set(v) = sp.edit().putInt(KEY_REBUFFER, v).apply()

    /**
     * 直播延迟（秒）：播放点离直播边缘的距离。
     * 0 表示交给播放器自动（3 倍分片时长）；调大会更抗卡，但画面更晚。
     */
    var liveDelayS: Int
        get() = sp.getInt(KEY_LIVE_DELAY, DEF_LIVE_DELAY).coerceIn(0, MAX_LIVE_DELAY)
        set(v) = sp.edit().putInt(KEY_LIVE_DELAY, v.coerceIn(0, MAX_LIVE_DELAY)).apply()

    var showStats: Boolean
        get() = sp.getBoolean(KEY_SHOW_STATS, false)
        set(v) = sp.edit().putBoolean(KEY_SHOW_STATS, v).apply()

    var maxRetry: Int
        get() = sp.getInt(KEY_MAX_RETRY, DEF_MAX_RETRY)
        set(v) = sp.edit().putInt(KEY_MAX_RETRY, v).apply()

    /**
     * 卡顿过多时是否自动换线路。
     * 默认开启：iptv-finder 抓到的免费源里经常有一条线路带宽不足、另一条正常的情况，
     * 一直守着卡顿线路重连只会让用户盯着转圈。开启后仍带冷却与「所有线路都试过」的熔断，
     * 不会两条线路来回跳。
     */
    var autoSwitchOnStall: Boolean
        get() = sp.getBoolean(KEY_AUTO_SWITCH, true)
        set(v) = sp.edit().putBoolean(KEY_AUTO_SWITCH, v).apply()

    /**
     * AC-3 / E-AC-3 / MP2 / DTS 音轨自动交给软解内核（VLC + FFmpeg）。
     * 默认开启：这类音轨在盒子上经常「有解码器但只支持直通」，表现为有画面没声音且不报错；
     * 主动切软解是唯一直观的解决办法。设备本身能正常解 AC-3 的用户可以关掉。
     */
    var audioCompat: Boolean
        get() = sp.getBoolean(KEY_AUDIO_COMPAT, true)
        set(v) = sp.edit().putBoolean(KEY_AUDIO_COMPAT, v).apply()

    /**
     * 自动去黑边：起播后采样画面四周，检测到对称黑边就整体放大到刚好盖住。
     *
     * 默认开启。之所以不像「按频道记忆比例」那样存下来，是因为换个线路后画面比例可能完全不同：
     * 记忆会把「本来就没黑边」的源也裁掉，而每次起播重新采样不会出现这个问题。
     */
    var autoCrop: Boolean
        get() = sp.getBoolean(KEY_AUTO_CROP, true)
        set(v) = sp.edit().putBoolean(KEY_AUTO_CROP, v).apply()

    /**
     * 去黑边档位（只决定「怎么摆画面」，判断规则在 MainActivity.decideCrop()）：
     * 0 自动（默认）：屏幕与画面比例差 ≤1.4 倍就裁切铺满，差得多就保留原比例
     * 1 一律裁切铺满：不管差多少都铺满，会裁掉更多画面
     * 2 保留原比例：只居中，不裁不拉
     * 3 一律拉伸铺满：一点不裁，画面横向变宽（4:3 拉成 16:9 约宽 33%）
     *
     * 为什么默认「自动」：手机是 19.5:9、电视是 16:9，同一个比例差在两块屏上的观感完全不同，
     * 固定百分比或固定档位必然有一边不合适；按比例差算，两边都能落在「几乎看不出被处理」的区间。
     */
    var autoCropStrength: Int
        get() = sp.getInt(KEY_AUTO_CROP_STRENGTH, 0)
        set(v) = sp.edit().putInt(KEY_AUTO_CROP_STRENGTH, v.coerceIn(0, 3)).apply()

    /**
     * 忽略 HTTPS 证书校验。
     * 默认开启：IPTV 源大量使用自签名/过期证书，关着会让整条线路直接拉流失败（黑屏），
     * 对普通用户来说「能看」优先于严格校验；需要严格校验的用户可以自己关掉。
     */
    var insecureTls: Boolean
        get() = sp.getBoolean(KEY_INSECURE_TLS, true)
        set(v) = sp.edit().putBoolean(KEY_INSECURE_TLS, v).apply()

    /** 画面比例：fit 适应 / stretch 拉伸铺满 / crop 裁切铺满 / scale 自定义缩放 */
    var zoomMode: String
        get() = sp.getString(KEY_ZOOM_MODE, DEF_ZOOM_MODE) ?: DEF_ZOOM_MODE
        set(v) = sp.edit().putString(KEY_ZOOM_MODE, v).apply()

    /** 自定义缩放百分比（50–200），仅在 zoomMode == "scale" 时生效 */
    var zoomScalePct: Int
        get() = sp.getInt(KEY_ZOOM_SCALE, DEF_ZOOM_SCALE)
        set(v) = sp.edit().putInt(KEY_ZOOM_SCALE, v).apply()

    /** 解码器优先策略：auto 自动 / hardware 硬解优先 / software 软解优先 */
    var decoderPriority: String
        get() = sp.getString(KEY_DECODER_PRIORITY, DEF_DECODER_PRIORITY) ?: DEF_DECODER_PRIORITY
        set(v) = sp.edit().putString(KEY_DECODER_PRIORITY, v).apply()

    /** 渲染方式：surface（省电、老盒子兼容好）/ texture（支持动画缩放、截图） */
    var renderMode: String
        get() = sp.getString(KEY_RENDER_MODE, DEF_RENDER_MODE) ?: DEF_RENDER_MODE
        set(v) = sp.edit().putString(KEY_RENDER_MODE, v).apply()

    /**
     * 全程 VLC 模式（三档）：
     *  - auto（默认）：完全 1.96 行为 —— Exo 主内核秒出画，只有 MP2 等才切 VLC；
     *  - soft：所有频道走 VLC，视频 + 音频全软解（`:avcodec-hw=none`），绕开硬解花屏；
     *  - hard：所有频道走 VLC，视频硬解、音频仍由 FFmpeg 软解。
     *
     * 代价：soft/hard 都要等 VLC 首帧 1~2 秒；soft 在弱 CPU 播高码率/4K 会掉帧。
     * 迁移：1.99 存过布尔 KEY_FORCE_SOFT_VIDEO=true 的用户，首次读取自动映射成 soft，
     *       写回新 key，避免升级后开关「无故丢失」。
     */
    var vlcMode: String
        get() {
            if (sp.contains(KEY_VLC_MODE)) {
                return when (sp.getString(KEY_VLC_MODE, DEF_VLC_MODE)) {
                    VLC_MODE_SOFT -> VLC_MODE_SOFT
                    VLC_MODE_HARD -> VLC_MODE_HARD
                    else -> VLC_MODE_AUTO
                }
            }
            // 1.99 老用户迁移：旧布尔开关为 true 视为 soft
            return if (sp.getBoolean(KEY_FORCE_SOFT_VIDEO, DEF_FORCE_SOFT_VIDEO)) {
                VLC_MODE_SOFT
            } else {
                VLC_MODE_AUTO
            }
        }
        set(v) {
            val mode = when (v) {
                VLC_MODE_SOFT -> VLC_MODE_SOFT
                VLC_MODE_HARD -> VLC_MODE_HARD
                else -> VLC_MODE_AUTO
            }
            sp.edit()
                .putString(KEY_VLC_MODE, mode)
                .putBoolean(KEY_FORCE_SOFT_VIDEO, mode == VLC_MODE_SOFT)
                .apply()
        }

    /** 派生：是否全程走 VLC（soft 或 hard 都是） */
    val forceVlc: Boolean get() = vlcMode != VLC_MODE_AUTO
    /** 派生：全程 VLC 时视频是否强制软解（只有 soft 档） */
    val forceSoftVideo: Boolean get() = vlcMode == VLC_MODE_SOFT

    /** 是否输出声音；关闭即「仅视频」（音频解码器缺失时最稳） */
    var audioEnabled: Boolean
        get() = sp.getBoolean(KEY_AUDIO_ENABLED, true)
        set(v) = sp.edit().putBoolean(KEY_AUDIO_ENABLED, v).apply()

    /**
     * 订阅源定时刷新间隔（分钟）。0=关闭，只允许 10/20/30/60 四档，
     * 其它值归到关闭，避免旧数据或手改配置导致高频网络请求。
     */
    var sourceRefreshMin: Int
        get() = when (sp.getInt(KEY_SOURCE_REFRESH_MIN, DEF_SOURCE_REFRESH_MIN)) {
            10, 20, 30, 60 -> sp.getInt(KEY_SOURCE_REFRESH_MIN, DEF_SOURCE_REFRESH_MIN)
            else -> DEF_SOURCE_REFRESH_MIN
        }
        set(v) = sp.edit().putInt(
            KEY_SOURCE_REFRESH_MIN,
            if (v in listOf(10, 20, 30, 60)) v else DEF_SOURCE_REFRESH_MIN
        ).apply()

    fun reset() {
        sp.edit()
            .putInt(KEY_STALL_WINDOW, DEF_STALL_WINDOW)
            .putInt(KEY_STALL_COUNT, DEF_STALL_COUNT)
            .putInt(KEY_STALL_COOLDOWN, DEF_STALL_COOLDOWN)
            .putInt(KEY_BUFFER_MIN, DEF_BUFFER_MIN)
            .putInt(KEY_BUFFER_MAX, DEF_BUFFER_MAX)
            .putInt(KEY_PLAY_START, DEF_PLAY_START)
            .putInt(KEY_REBUFFER, DEF_REBUFFER)
            .putInt(KEY_LIVE_DELAY, DEF_LIVE_DELAY)
            .putInt(KEY_MAX_RETRY, DEF_MAX_RETRY)
            .putBoolean(KEY_SHOW_STATS, false)
            .putBoolean(KEY_INSECURE_TLS, true)
            .putBoolean(KEY_AUTO_SWITCH, true)
            .putBoolean(KEY_AUDIO_COMPAT, true)
            .putBoolean(KEY_AUTO_CROP, true)
            .putInt(KEY_AUTO_CROP_STRENGTH, 0)
            .putString(KEY_ZOOM_MODE, DEF_ZOOM_MODE)
            .putInt(KEY_ZOOM_SCALE, DEF_ZOOM_SCALE)
            .putString(KEY_DECODER_PRIORITY, DEF_DECODER_PRIORITY)
            .putString(KEY_RENDER_MODE, DEF_RENDER_MODE)
            .putBoolean(KEY_FORCE_SOFT_VIDEO, DEF_FORCE_SOFT_VIDEO)
            .putString(KEY_VLC_MODE, DEF_VLC_MODE)
            .putBoolean(KEY_AUDIO_ENABLED, true)
            .putInt(KEY_SOURCE_REFRESH_MIN, DEF_SOURCE_REFRESH_MIN)
            .apply()
    }
}

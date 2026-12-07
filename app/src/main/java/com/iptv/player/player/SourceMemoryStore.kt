package com.iptv.player.player

import android.content.Context
import java.security.MessageDigest

/**
 * 每个频道「上次真正播成功的那条线路」的短期记忆。
 *
 * 记录的不是线路下标，而是线路 URL 的摘要：订阅源刷新、服务端重排、删源之后，
 * 只要这条地址还在列表里，起播就仍然回到它；地址不在了才退回下标，最后退回第一条。
 * 这样服务端怎么调整顺序都不影响本机的观看记忆。
 *
 * 与 [SourceHealthStore] 的分工：健康度回答「哪条更可能可用」，
 * 这里只回答「上次我看的是哪条」，两者互不替代。
 */
class SourceMemoryStore(context: Context) {

    companion object {
        private const val PREFS = "source_memory"

        /** 30 天没再看过这个频道就忽略旧记忆，避免地址与顺序早已大改后仍按旧下标起播 */
        private const val EXPIRE_MS = 30L * 24 * 60 * 60 * 1000

        /** 记录量上限：频道多时避免 SharedPreferences 无限增长 */
        private const val MAX_ENTRIES = 600

        /** 线路地址摘要：用来识别「同一条线路在列表里换了位置」 */
        fun urlHash(url: String): String {
            val md = MessageDigest.getInstance("MD5")
            val bytes = md.digest(url.toByteArray(Charsets.UTF_8))
            return bytes.take(8).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 一次记忆：线路 URL 摘要 + 当时的下标（URL 找不到时的兜底） */
    data class Memory(val urlHash: String, val index: Int)

    /** 出画后调用：记住这个频道这次真正播成功的是哪条线路 */
    fun remember(channelName: String, url: String?, index: Int) {
        if (channelName.isBlank() || url.isNullOrBlank() || index < 0) return
        val payload = "${urlHash(url)},$index,${System.currentTimeMillis()}"
        prefs.edit().putString(key(channelName), payload).apply()
        pruneIfNeeded()
    }

    /** 起播时取回上次的线路；没有记录或已过期返回 null */
    fun recall(channelName: String): Memory? {
        val raw = prefs.getString(key(channelName), null) ?: return null
        val parts = raw.split(',')
        if (parts.size != 3) return null
        val index = parts[1].toIntOrNull() ?: return null
        val ts = parts[2].toLongOrNull() ?: 0L
        if (ts <= 0L || System.currentTimeMillis() - ts > EXPIRE_MS) return null
        return Memory(parts[0], index)
    }

    /** 频道名归一化后取摘要做键：同名频道本来就合并成一个频道，不会互相串 */
    private fun key(channelName: String): String = "c_" + urlHash(channelName.trim().lowercase())

    /** 超过上限时删掉最久没更新的条目 */
    private fun pruneIfNeeded() {
        val all = prefs.all
        if (all.size <= MAX_ENTRIES) return
        val oldest = all.entries
            .mapNotNull { (k, v) ->
                val ts = (v as? String)?.split(',')?.getOrNull(2)?.toLongOrNull() ?: 0L
                k to ts
            }
            .sortedBy { it.second }
            .take(all.size - MAX_ENTRIES)
        val editor = prefs.edit()
        oldest.forEach { editor.remove(it.first) }
        editor.apply()
    }
}

package com.iptv.player.player

import android.content.Context
import com.iptv.player.data.Source
import java.security.MessageDigest

/**
 * 线路健康度：按 URL 记录起播成功/失败次数与最近时间，用于起播时优先尝试历史可用的线路。
 *
 * 设计取舍：
 * - 只记录「起播阶段」的结果，播放中卡顿不参与评分（卡顿更多是网络波动，不代表线路差）。
 * - 7 天没有更新的记录视为失效，免费源地址经常整批更换，太旧的结论没有参考价值。
 * - 评分只用于**排序**，不剔除线路：所有线路仍会被尝试，只是把明显不可用的排到后面。
 * - 记录量上限 400 条，超出时清理最久未更新的一批，避免 SharedPreferences 无限增长。
 */
class SourceHealthStore(context: Context) {

    private companion object {
        const val PREFS = "source_health"
        const val EXPIRE_MS = 7L * 24 * 60 * 60 * 1000
        const val RECENT_OK_MS = 24L * 60 * 60 * 1000
        const val MAX_ENTRIES = 400
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 本次起播成功（已出画面） */
    fun noteSuccess(url: String?) {
        if (url.isNullOrBlank()) return
        val now = System.currentTimeMillis()
        val (ok, fail, _, _) = read(url)
        write(url, ok + 1, fail, now, lastFail(url))
        pruneIfNeeded()
    }

    /** 起播阶段判定这条线路无响应（超时/错误后换线） */
    fun noteFailure(url: String?) {
        if (url.isNullOrBlank()) return
        val now = System.currentTimeMillis()
        val (ok, fail, _, _) = read(url)
        write(url, ok, fail + 1, lastOk(url), now)
        pruneIfNeeded()
    }

    /**
     * 按健康度对候选线路排序（分数越低越优先），同分保持原有顺序。
     * @param indices 需要排序的线路下标
     */
    fun sort(sources: List<Source>, indices: List<Int>): List<Int> {
        if (indices.size < 2) return indices
        val now = System.currentTimeMillis()
        return indices.sortedWith(
            compareBy<Int> { score(sources[it].url, now) }.thenBy { it }
        )
    }

    private fun score(url: String?, now: Long): Int {
        if (url.isNullOrBlank()) return 0
        val (ok, fail, lastOk, lastFail) = read(url)
        if (ok == 0 && fail == 0) return 0
        if (now - maxOf(lastOk, lastFail) > EXPIRE_MS) return 0
        var v = 0
        // 最近一次是失败 → 降权
        if (lastFail > lastOk) v += 2
        // 成功/失败次数抵消，最多计 5 次，避免历史包袱过重
        v += minOf(fail, 5) - minOf(ok, 5)
        // 24 小时内成功过 → 提权
        if (lastOk > 0 && now - lastOk <= RECENT_OK_MS) v -= 2
        return v
    }

    private fun key(url: String): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(url.toByteArray(Charsets.UTF_8))
        return "u_" + bytes.take(8).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private fun lastOk(url: String): Long = read(url).lastOk
    private fun lastFail(url: String): Long = read(url).lastFail

    private fun read(url: String): Entry {
        val raw = prefs.getString(key(url), null) ?: return Entry(0, 0, 0L, 0L)
        val parts = raw.split(',')
        if (parts.size != 4) return Entry(0, 0, 0L, 0L)
        return Entry(
            ok = parts[0].toIntOrNull() ?: 0,
            fail = parts[1].toIntOrNull() ?: 0,
            lastOk = parts[2].toLongOrNull() ?: 0L,
            lastFail = parts[3].toLongOrNull() ?: 0L
        )
    }

    private fun write(url: String, ok: Int, fail: Int, lastOk: Long, lastFail: Long) {
        prefs.edit().putString(key(url), "$ok,$fail,$lastOk,$lastFail").apply()
    }

    /** 超过上限时删掉最久未更新的条目 */
    private fun pruneIfNeeded() {
        val all = prefs.all
        if (all.size <= MAX_ENTRIES) return
        val expired = all.entries
            .mapNotNull { (k, v) ->
                val parts = (v as? String)?.split(',') ?: return@mapNotNull null
                val ts = maxOf(parts.getOrNull(2)?.toLongOrNull() ?: 0L, parts.getOrNull(3)?.toLongOrNull() ?: 0L)
                k to ts
            }
            .sortedBy { it.second }
            .take(all.size - MAX_ENTRIES)
        val editor = prefs.edit()
        expired.forEach { editor.remove(it.first) }
        editor.apply()
    }

    private data class Entry(val ok: Int, val fail: Int, val lastOk: Long, val lastFail: Long)
}

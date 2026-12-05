package com.iptv.player.ui

import android.os.Handler
import android.os.Looper

/**
 * 统一的延时调度器。
 *
 * 背景：界面里原先散落着十几个 `Handler.postDelayed(runnable, ms)` +
 * `removeCallbacks(runnable)`，各自持有自己的 Runnable 字段。同一个动作
 * （比如「几秒后收起顶部信息条」）被不同代码路径反复排期时，很容易出现
 * 「旧任务晚于新任务执行」「销毁时漏删回调」这类问题。
 *
 * 这里给每个任务一个字符串 token：再次排期同名任务会先取消旧的；
 * [clearAll] 在界面销毁时统一清理，保证已销毁界面不会被延迟回调碰到。
 */
class UiScheduler {

    private val handler = Handler(Looper.getMainLooper())
    private val pending = HashMap<String, Runnable>()

    /** 延时执行；同名任务只保留最后一次排期 */
    fun postDelayed(token: String, delayMs: Long, action: () -> Unit) {
        cancel(token)
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (pending[token] === runnable) pending.remove(token)
            action()
        }
        pending[token] = runnable
        handler.postDelayed(runnable, delayMs)
    }

    /** 立即投递到主线程；同名任务只保留最后一次 */
    fun post(token: String, action: () -> Unit) {
        cancel(token)
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (pending[token] === runnable) pending.remove(token)
            action()
        }
        pending[token] = runnable
        handler.post(runnable)
    }

    /** 取消指定任务（未排期时无副作用） */
    fun cancel(token: String) {
        pending.remove(token)?.let { handler.removeCallbacks(it) }
    }

    /** 界面销毁时统一清理 */
    fun clearAll() {
        pending.values.forEach { handler.removeCallbacks(it) }
        pending.clear()
    }
}

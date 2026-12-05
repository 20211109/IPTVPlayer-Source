package com.iptv.player

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 应用级初始化：
 *
 * 1. 全局未捕获异常落盘（filesDir/crash/last_crash.txt，保留上一份），
 *    电视盒子出问题时不方便连电脑，用户可在文件管理器里导出这个文件排障。
 * 2. 限制 Coil 台标缓存上限，频道多、台标杂时避免磁盘无限增长。
 */
class IptvApp : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        installCrashHandler()
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            // 台标是小图，内存缓存给 15%，磁盘 100MB 足够覆盖大频道表
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .build()

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            dumpCrash(thread, error)
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    /** 崩溃信息只保留最近两份，避免反复崩溃把存储写满 */
    private fun dumpCrash(thread: Thread, error: Throwable) {
        try {
            val dir = File(filesDir, "crash")
            if (!dir.exists()) dir.mkdirs()
            val last = File(dir, "last_crash.txt")
            if (last.exists()) {
                val prev = File(dir, "prev_crash.txt")
                if (prev.exists()) prev.delete()
                last.renameTo(prev)
            }
            val stack = StringWriter()
            PrintWriter(stack).use { error.printStackTrace(it) }
            last.writeText(
                "time=${System.currentTimeMillis()}\n" +
                    "thread=${thread.name}\n" +
                    stack.toString()
            )
        } catch (_: Throwable) {
            // 崩溃处理本身绝不能再抛异常
        }
    }
}

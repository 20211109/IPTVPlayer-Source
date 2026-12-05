package com.iptv.player.config

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PlaylistLoader 文本分支单元测试：不发起任何网络请求。
 */
class PlaylistLoaderTest {

    @Test
    fun `文本含 EXTM3U 时原样返回`() = runBlocking {
        val raw = "#EXTM3U\n#EXTINF:-1,频道A\nhttp://a.com/1.m3u8"
        val result = PlaylistLoader.load(raw, isUrl = false)
        assertTrue(result.isSuccess)
        assertEquals(raw, result.getOrNull())
    }

    @Test
    fun `文本含 EXTINF 也视为合法列表`() = runBlocking {
        val raw = "#EXTINF:-1,频道A\nhttp://a.com/1.m3u8"
        val result = PlaylistLoader.load(raw, isUrl = false)
        assertTrue(result.isSuccess)
    }

    @Test
    fun `普通文本被拒绝`() = runBlocking {
        val result = PlaylistLoader.load("这不是一份播放列表", isUrl = false)
        assertTrue(result.isFailure)
    }
}

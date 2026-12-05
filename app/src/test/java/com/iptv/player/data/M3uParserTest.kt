package com.iptv.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M3uParser 单元测试：覆盖真实订阅源里最容易出错的几类写法。
 * 纯 JVM 测试，不依赖 Android 框架。
 */
class M3uParserTest {

    @Test
    fun `解析 EXTINF 属性并按 URL 去重`() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cctv1" tvg-name="CCTV-1" tvg-logo="http://logo/1.png" group-title="央视",CCTV-1 综合
            http://a.com/1.m3u8
            #EXTINF:-1 tvg-id="cctv1" group-title="央视",CCTV-1 综合
            http://a.com/1.m3u8
            #EXTINF:-1 tvg-id="cctv2" group-title="央视",CCTV-2
            http://a.com/2.m3u8
        """.trimIndent()

        val channels = M3uParser.parse(text)

        assertEquals(2, channels.size)
        assertEquals("CCTV-1 综合", channels[0].name)
        assertEquals("央视", channels[0].group)
        assertEquals("cctv1", channels[0].tvgId)
        assertEquals("http://logo/1.png", channels[0].logo)
        // 同一频道下相同 URL 只保留一条线路
        assertEquals(1, channels[0].sources.size)
        assertEquals("http://a.com/2.m3u8", channels[1].sources[0].url)
    }

    @Test
    fun `没有显示名时回退 tvg-name`() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-name="CCTV-5 体育"
            http://a.com/5.m3u8
        """.trimIndent()

        val channels = M3uParser.parse(text)

        assertEquals(1, channels.size)
        assertEquals("CCTV-5 体育", channels[0].name)
    }

    @Test
    fun `EXTGRP 分组对后续频道生效`() {
        val text = """
            #EXTM3U
            #EXTGRP:卫视
            #EXTINF:-1,湖南卫视
            http://a.com/hunan.m3u8
            #EXTINF:-1,浙江卫视
            http://a.com/zhejiang.m3u8
        """.trimIndent()

        val channels = M3uParser.parse(text)

        assertEquals(2, channels.size)
        assertEquals("卫视", channels[0].group)
        assertEquals("卫视", channels[1].group)
    }

    @Test
    fun `相对地址按列表来源补全`() {
        val text = """
            #EXTM3U
            #EXTINF:-1,频道A
            ch1/index.m3u8
        """.trimIndent()

        val channels = M3uParser.parse(text, "http://host.example/live/list.m3u")

        assertEquals("http://host.example/live/ch1/index.m3u8", channels[0].sources[0].url)
    }

    @Test
    fun `合并多份列表时同名频道追加线路且去重`() {
        val a = M3uParser.parse(
            """
                #EXTM3U
                #EXTINF:-1 group-title="央视",CCTV-1
                http://a.com/1.m3u8
            """.trimIndent()
        )
        val b = M3uParser.parse(
            """
                #EXTM3U
                #EXTINF:-1 tvg-logo="http://logo/1.png",cctv-1
                http://b.com/1.m3u8
                #EXTINF:-1,cctv-1
                http://a.com/1.m3u8
            """.trimIndent()
        )

        val merged = M3uParser.merge(listOf(a, b))

        assertEquals(1, merged.size)
        assertEquals(2, merged[0].sources.size)
        assertEquals("http://logo/1.png", merged[0].logo)
        assertTrue(merged[0].sources.any { it.url == "http://b.com/1.m3u8" })
    }

    @Test
    fun `空内容返回空列表`() {
        assertTrue(M3uParser.parse("").isEmpty())
        assertTrue(M3uParser.parse("#EXTM3U").isEmpty())
    }
}

package com.example.myai

import com.example.myai.util.LoRemote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 电脑地址输入框的解析：用户只会写「IP」或「IP:端口」，得都能连上。 */
class LoRemoteAddrTest {

    @Test
    fun 各种写法都归一化() {
        assertEquals("http://192.168.1.55:8765", LoRemote.base("192.168.1.55:8765"))
        assertEquals("http://192.168.1.55:8765", LoRemote.base("192.168.1.55"))
        assertEquals("http://192.168.1.55:8765", LoRemote.base(" http://192.168.1.55:8765/ "))
        assertEquals("http://192.168.1.55:9000", LoRemote.base("192.168.1.55:9000"))
        // https 原样保留，不该被塞默认端口
        assertEquals("https://pc.local:8766", LoRemote.base("https://pc.local:8766"))
    }

    @Test
    fun 空或乱填返回空() {
        assertNull(LoRemote.base(""))
        assertNull(LoRemote.base("   "))
        assertNull(LoRemote.base("http:// "))
    }
}

package com.unscientificjszhai.justplayer.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 验证局域网媒体标识的编码往返、路径隔离与输入校验。 */
class LanMediaKeyTest {
    /** 对含保留字符和中文的文件名编码再解析，检查原名不变，且切换服务器或目录会生成不同标识。 */
    @Test
    fun reservedCharactersAndUnicode_roundTripWithoutChangingTheFilename() {
        val key = LanMediaKey("server-a", "Movies/A/B #2%3F?中文.mkv")
        assertEquals(key, LanMediaKey.parse(key.encode()))
        assertNotEquals(key.encode(), key.copy(serverId = "server-b").encode())
        assertNotEquals(key.encode(), key.copy(relativePath = "Other/B #2%3F?中文.mkv").encode())
    }

    /** 解析含用户信息、编码的父路径或查询参数的地址，确认这些地址均不能用作媒体标识。 */
    @Test
    fun credentialsAndInvalidPaths_areRejected() {
        assertNull(LanMediaKey.parse("lan://user@server/path"))
        assertNull(LanMediaKey.parse("lan://server/a/%2e%2e/movie"))
        assertNull(LanMediaKey.parse("lan://server/movie?foo"))
    }
}

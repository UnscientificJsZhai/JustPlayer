package com.unscientificjszhai.justplayer.data.lan.bridge

import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 创建有连接和读取时限的回环 HTTP 请求。
 *
 * @param url 测试会话地址。
 * @param range 可选的 Range 请求头。
 * @return 配置好超时的连接，由调用方关闭。
 */
internal fun loopbackRequest(
    url: String,
    range: String? = null,
): HttpURLConnection =
    (URI(url).toURL().openConnection() as HttpURLConnection).apply {
        connectTimeout = 5_000
        readTimeout = 10_000
        if (range != null) setRequestProperty("Range", range)
    }

/** 通过真实回环 HTTP 连接验证媒体桥的字节范围响应、短读恢复与会话撤销。 */
class LoopbackRangeMediaServerTest {
    private val sample = Random(42).nextBytes(257_123)

    private fun stream(
        seekable: Boolean = true,
        onOpen: () -> Unit = {},
    ) = object : RandomAccessRemoteStream {
        override val totalLengthBytes = sample.size.toLong()
        override val isExactSeekSupported = seekable

        override fun openAt(byteOffset: Long) = sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt()).also { onOpen() }
    }

    /** 让两个范围请求同时读取同一样片，检查各自收到 206、正确的 Content-Range 和与请求区间一致的字节。 */
    @Test fun concurrentRanges_returnIndependentBytesAndMetadata() {
        val bothReading = CyclicBarrier(2)
        LoopbackRangeMediaServer().use { bridge ->
            val url = bridge.registerSession { stream { bothReading.await(5, TimeUnit.SECONDS) } }.loopbackUrl
            val pool = Executors.newFixedThreadPool(2)
            try {
                val ranges = listOf(0 to sample.lastIndex, 102400 to 204799)
                val tasks =
                    ranges.map { (start, end) ->
                        Callable {
                            val range = if (start == 0) "bytes=0-" else "bytes=$start-$end"
                            val connection = loopbackRequest(url, range)
                            try {
                                assertEquals(206, connection.responseCode)
                                assertEquals("bytes $start-$end/${sample.size}", connection.getHeaderField("Content-Range"))
                                assertArrayEquals(sample.copyOfRange(start, end + 1), connection.inputStream.use { it.readBytes() })
                            } finally {
                                connection.disconnect()
                            }
                        }
                    }
                pool.invokeAll(tasks).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }
    }

    /** 从偏移 1000 开始读取并在交付 300 字节后模拟短读，确认桥接服务从 1300 续读，响应内容连续完整。 */
    @Test fun interruptedRange_resumesFromFirstUndeliveredByte() {
        val offsets = CopyOnWriteArrayList<Long>()
        val failures = CopyOnWriteArrayList<Exception>()
        val streamClosed = CountDownLatch(1)
        LoopbackRangeMediaServer { failures += it }.use { bridge ->
            val url =
                bridge
                    .registerSession {
                        object : RandomAccessRemoteStream {
                            override val totalLengthBytes = sample.size.toLong()
                            override val isExactSeekSupported = true

                            override fun openAt(byteOffset: Long): java.io.InputStream {
                                offsets.add(byteOffset)
                                val length = if (offsets.size == 1) 300 else sample.size - byteOffset.toInt()
                                return sample.inputStream(byteOffset.toInt(), length)
                            }

                            override fun close() = streamClosed.countDown()
                        }
                    }.loopbackUrl
            val connection = loopbackRequest(url, "bytes=1000-3000")
            try {
                assertEquals(206, connection.responseCode)
                assertArrayEquals(sample.copyOfRange(1000, 3001), connection.inputStream.use { it.readBytes() })
                assertTrue("服务端未关闭远端流", streamClosed.await(5, TimeUnit.SECONDS))
                assertEquals("可恢复的短读不应上报读取失败", emptyList<Exception>(), failures)
                assertEquals(listOf(1000L, 1300L), offsets)
            } finally {
                connection.disconnect()
            }
        }
    }

    /** 对不可定位的流请求字节范围，确认服务返回完整内容且不声明范围支持；再检查无效令牌与已撤销会话均返回 403。 */
    @Test fun invalidAndRevokedSessions_areDeniedAndNonSeekableStreamsAdvertiseNoRanges() {
        LoopbackRangeMediaServer().use { bridge ->
            val session = bridge.registerSession { stream(seekable = false) }
            val connection = loopbackRequest(session.loopbackUrl, "bytes=100-101")
            try {
                assertEquals(200, connection.responseCode)
                assertNull(connection.getHeaderField("Accept-Ranges"))
                assertArrayEquals(sample, connection.inputStream.use { it.readBytes() })
            } finally {
                connection.disconnect()
            }
            bridge.revokeSession(session.sessionToken)
            listOf(session.loopbackUrl, session.loopbackUrl.replace(session.sessionToken, "invalid")).forEach { url ->
                val denied = loopbackRequest(url)
                try {
                    assertEquals(403, denied.responseCode)
                } finally {
                    denied.disconnect()
                }
            }
        }
    }
}

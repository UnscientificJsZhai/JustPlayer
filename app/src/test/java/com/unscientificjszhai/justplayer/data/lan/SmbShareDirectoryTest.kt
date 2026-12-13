package com.unscientificjszhai.justplayer.data.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 验证 SRVSVC 响应中的磁盘共享、分页与响应错误能够正确传给浏览层。 */
class SmbShareDirectoryTest {
    /** 模拟包含中文、打印机和隐藏共享的两页结果，验证仅返回可见磁盘共享并继续读取下一页。 */
    @Test
    fun listsChineseDiskSharesAcrossPages() {
        val first = page(7, Triple("媒体库", 0, "影视"), Triple("IPC$", 3, ""), Triple("打印", 1, ""))
        val second =
            page(
                0,
                Triple("媒体库", 0, ""),
                Triple("BTDownload", 0, ""),
                Triple("系统", Int.MIN_VALUE, ""),
                Triple("隐藏$", 0, ""),
            )
        val shares =
            SmbShareDirectory.listShares(
                transact = { request ->
                    when (val id = buffer(request).getInt(12)) {
                        1 -> {
                            bindAck()
                        }

                        2 -> {
                            assertEquals(0, buffer(request).getInt(56))
                            packet(2, id, first)
                        }

                        3 -> {
                            assertEquals(7, buffer(request).getInt(56))
                            packet(2, id, second)
                        }

                        else -> {
                            error("多发出了一次共享枚举请求")
                        }
                    }
                },
                read = { error("完整响应不应继续读管道") },
            )
        assertEquals(listOf("媒体库", "BTDownload"), shares)
    }

    /** 长目录响应拆到多个 DCE/RPC 片段和 SMB 读取中时，仍能组装并解析共享名称。 */
    @Test
    fun joinsRpcFragmentsFromSeparateReads() {
        val payload = page(0, Triple("节目", 0, "共享"))
        val split = 17
        val leading = packet(2, 2, payload.copyOfRange(0, split), flags = 1)
        val trailing = packet(2, 2, payload.copyOfRange(split, payload.size), flags = 2)
        val chunks =
            ArrayDeque(
                listOf(
                    leading.copyOfRange(7, leading.size) + trailing.copyOfRange(0, 5),
                    trailing.copyOfRange(5, trailing.size),
                ),
            )
        val shares =
            SmbShareDirectory.listShares(
                transact = { request -> if (buffer(request).getInt(12) == 1) bindAck() else leading.copyOfRange(0, 7) },
                read = chunks::removeFirst,
            )
        assertEquals(listOf("节目"), shares)
    }

    /** 服务端返回空容器拒绝响应或 DCE/RPC FAULT 拒绝时传出认证相关错误，数据被截断时传出可恢复的 I/O 错误。 */
    @Test
    fun distinguishesAccessDeniedFromTruncatedReply() {
        val denied = emptyPage(status = 5)
        assertThrows(SmbShareDirectory.AccessDenied::class.java) { readSinglePage(denied) }
        val faultStatus = buffer(ByteArray(4)).putInt(5).array()
        assertThrows(SmbShareDirectory.AccessDenied::class.java) {
            SmbShareDirectory.listShares(
                transact = { request -> if (buffer(request).getInt(12) == 1) bindAck() else packet(3, 2, faultStatus) },
                read = { error("完整响应不应继续读管道") },
            )
        }
        val corrupt = emptyPage(status = 0).copyOf(13)
        val failure = assertThrows(IOException::class.java) { readSinglePage(corrupt) }
        assertFalse(failure is SmbShareDirectory.AccessDenied)
    }

    private fun emptyPage(status: Int): ByteArray {
        val body = buffer(ByteArray(32))
        body.putInt(1).putInt(1).putInt(0x00020000)
        body.putInt(0).putInt(0)
        body.putInt(0).putInt(0).putInt(status)
        return body.array().copyOf(body.position())
    }

    private fun readSinglePage(payload: ByteArray) =
        SmbShareDirectory.listShares(
            transact = { request -> if (buffer(request).getInt(12) == 1) bindAck() else packet(2, 2, payload) },
            read = { error("完整响应不应继续读管道") },
        )

    private fun page(
        resume: Int,
        vararg shares: Triple<String, Int, String>,
    ): ByteArray {
        val capacity = 128 + shares.sumOf { (name, _, remark) -> (name.length + remark.length) * 2 + 48 }
        val body = buffer(ByteArray(capacity))
        body.putInt(1).putInt(1).putInt(0x00020000)
        body.putInt(shares.size).putInt(0x00020004).putInt(shares.size)
        shares.forEach { (_, type, _) -> body.putInt(0x00020008).putInt(type).putInt(0x0002000C) }
        shares.forEach { (name, _, remark) ->
            appendWideString(body, name)
            appendWideString(body, remark)
        }
        body.position((body.position() + 3) and -4)
        body.putInt(shares.size).putInt(0x00020010).putInt(resume)
        body.putInt(if (resume == 0) 0 else 234)
        return body.array().copyOf(body.position())
    }

    private fun appendWideString(
        output: ByteBuffer,
        text: String,
    ) {
        output.position((output.position() + 3) and -4)
        val length = text.length + 1
        output.putInt(length).putInt(0).putInt(length)
        output.put(text.toByteArray(Charsets.UTF_16LE)).putShort(0)
    }

    private fun bindAck(): ByteArray {
        val ndr = "045d888aeb1cc9119fe808002b10486002000000".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val body = buffer(ByteArray(40))
        body.putShort(4280).putShort(4280).putInt(1)
        body.putShort(2).put(65).put(0) // 服务器给出的管道地址及结束符
        body
            .putInt(1)
            .putShort(0)
            .putShort(0)
            .put(ndr)
        return packet(12, 1, body.array())
    }

    private fun packet(
        type: Int,
        id: Int,
        payload: ByteArray,
        flags: Int = 3,
    ): ByteArray {
        val hasResponseHeader = type == 2 || type == 3
        val responseHeaderSize = if (hasResponseHeader) 8 else 0
        val length = 16 + responseHeaderSize + payload.size
        require(length <= UShort.MAX_VALUE.toInt()) { "DCE/RPC 片段长度越界: $length" }
        val packet = buffer(ByteArray(length))
        packet
            .put(5)
            .put(0)
            .put(type.toByte())
            .put(flags.toByte())
        packet
            .putInt(16)
            .putShort(length.toShort())
            .putShort(0)
            .putInt(id)
        if (hasResponseHeader) packet.putInt(payload.size).putInt(0)
        return packet.put(payload).array()
    }

    private fun buffer(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
}

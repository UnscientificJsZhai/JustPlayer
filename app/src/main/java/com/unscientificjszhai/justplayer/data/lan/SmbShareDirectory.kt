package com.unscientificjszhai.justplayer.data.lan

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 通过已认证 SMB 会话的 srvsvc 管道列举磁盘共享。
 *
 * 使用 [MS-SRVS] NetrShareEnum（opnum 15）的级别 1，仅请求共享名与资源类型所需的信息。
 * 管道由 SMBJ 管理，DCE/RPC 请求与响应使用小端 NDR32。
 */
internal object SmbShareDirectory {
    private const val HEADER_SIZE = 16
    private const val RESPONSE_HEADER_SIZE = 8
    private const val RPC_MAJOR_VERSION: Byte = 5
    private const val LITTLE_ENDIAN_ASCII = 0x10
    private const val BIND_BODY_SIZE = 56
    private const val BIND_ACK_ADDRESS_OFFSET = 2 * Short.SIZE_BYTES + Int.SIZE_BYTES
    private const val NDR_POINTER_ALIGNMENT = Int.SIZE_BYTES
    private const val NETR_SHARE_ENUM_OPERATION: Short = 15
    private const val ENUM_REQUEST_STUB_BYTES = 9 * Int.SIZE_BYTES
    private const val PREFERRED_PAGE_BYTES = 65_536
    private const val ENUM_MIN_RESPONSE_BYTES = 6 * Int.SIZE_BYTES
    private const val SHARE_INFO_BYTES = 3 * Int.SIZE_BYTES
    private const val FRAGMENT_SIZE = 4280
    private const val MAX_FRAGMENTS = 512
    private const val MAX_REPLY_SIZE = 1024 * 1024
    private const val MAX_PAGES = 64
    private const val MAX_SHARES = 32_768
    private const val REQUEST = 0
    private const val RESPONSE = 2
    private const val FAULT = 3
    private const val BIND = 11
    private const val BIND_ACK = 12
    private const val FIRST = 1
    private const val LAST = 2
    private const val INFO_LEVEL = 1
    private const val SHARE_TYPE_MASK = 0xFF
    private const val SHARE_SPECIAL = Int.MIN_VALUE
    private const val MORE_DATA = 234
    private const val ACCESS_DENIED = 5

    // DCE/RPC 的 UUID 使用 GUID 字节顺序，版本号紧随其后。
    private val srvsvcSyntax =
        byteArrayOf(
            0xC8.toByte(),
            0x4F,
            0x32,
            0x4B,
            0x70,
            0x16,
            0xD3.toByte(),
            0x01,
            0x12,
            0x78,
            0x5A,
            0x47,
            0xBF.toByte(),
            0x6E,
            0xE1.toByte(),
            0x88.toByte(),
            3,
            0,
            0,
            0,
        )
    private val ndrSyntax =
        byteArrayOf(
            0x04,
            0x5D,
            0x88.toByte(),
            0x8A.toByte(),
            0xEB.toByte(),
            0x1C,
            0xC9.toByte(),
            0x11,
            0x9F.toByte(),
            0xE8.toByte(),
            0x08,
            0x00,
            0x2B,
            0x10,
            0x48,
            0x60,
            2,
            0,
            0,
            0,
        )

    /** SRVSVC 拒绝当前 SMB 会话枚举共享。 */
    class AccessDenied : IOException("当前 SMB 会话无权列出共享")

    /** 单个共享条目在 NDR 中的固定部分，字符串在条目表之后编码。 */
    private class ShareFields(
        val hasName: Boolean,
        val type: Int,
        val hasRemark: Boolean,
    )

    /**
     * 请求并读取最多 [MAX_PAGES] 页共享，仅返回磁盘共享名。
     * @param transact 写入一个 DCE/RPC PDU 并返回管道的首批响应。
     * @param read 后续响应片段的读取操作。
     * @return 当前 SMB 会话可见的磁盘共享名称。
     */
    fun listShares(
        transact: (ByteArray) -> ByteArray,
        read: () -> ByteArray,
    ): List<String> {
        try {
            readBindAck(readReply(transact(bindRequest()), read, BIND_ACK, 1))
            val shares = linkedMapOf<String, String>()
            val resumeHandles = mutableSetOf(0)
            var resume = 0
            repeat(MAX_PAGES) { page ->
                val callId = page + 2
                val reply = readReply(transact(enumRequest(callId, resume)), read, RESPONSE, callId)
                val next = readPage(reply, shares) ?: return shares.values.toList()
                checked(resumeHandles.add(next))
                resume = next
            }
            throw IOException("SMB 共享枚举分页过多")
        } catch (error: BufferUnderflowException) {
            throw IOException("SMB 共享枚举响应不完整", error)
        }
    }

    private fun bindRequest(): ByteArray =
        pdu(BIND, 1, BIND_BODY_SIZE)
            .putShort(FRAGMENT_SIZE.toShort())
            .putShort(FRAGMENT_SIZE.toShort())
            .putInt(0) // Association group
            .putInt(1) // 一个表示上下文，随后保留位全为零
            .putShort(0) // Context ID
            .put(1) // 一个传输语法
            .put(0)
            .put(srvsvcSyntax)
            .put(ndrSyntax)
            .array()

    private fun enumRequest(
        callId: Int,
        resume: Int,
    ): ByteArray {
        return pdu(REQUEST, callId, RESPONSE_HEADER_SIZE + ENUM_REQUEST_STUB_BYTES)
            .putInt(ENUM_REQUEST_STUB_BYTES)
            .putShort(0)
            .putShort(NETR_SHARE_ENUM_OPERATION)
            .putInt(0) // NULL ServerName，访问已连接的服务器
            .putInt(INFO_LEVEL)
            .putInt(INFO_LEVEL) // ShareInfo 联合判别值
            .putInt(1) // 存在 SHARE_INFO_1_CONTAINER
            .putInt(0) // EntriesRead
            .putInt(0) // 空条目表
            .putInt(PREFERRED_PAGE_BYTES)
            .putInt(2) // 存在 ResumeHandle
            .putInt(resume)
            .array()
    }

    private fun pdu(
        type: Int,
        callId: Int,
        bodySize: Int,
    ): ByteBuffer =
        littleEndian(ByteArray(HEADER_SIZE + bodySize))
            .put(RPC_MAJOR_VERSION)
            .put(0)
            .put(type.toByte())
            .put((FIRST or LAST).toByte())
            .putInt(LITTLE_ENDIAN_ASCII)
            .putShort((HEADER_SIZE + bodySize).toShort())
            .putShort(0) // 身份认证已由 SMB 会话提供
            .putInt(callId)

    private fun readReply(
        firstBytes: ByteArray,
        read: () -> ByteArray,
        expectedType: Int,
        callId: Int,
    ): ByteBuffer {
        var pending = firstBytes
        val payload = ByteArrayOutputStream()
        repeat(MAX_FRAGMENTS) { fragment ->
            while (pending.size < HEADER_SIZE) pending = readMore(pending, read)
            val header = littleEndian(pending)
            checked(header.get() == RPC_MAJOR_VERSION && header.get().toInt() == 0)
            val type = header.get().toInt()
            val flags = header.get().toInt()
            checked((flags and FIRST != 0) == (fragment == 0))
            checked(header.int == LITTLE_ENDIAN_ASCII)
            val length = header.short.toUShort().toInt()
            checked(length >= HEADER_SIZE && header.short.toInt() == 0 && header.int == callId)
            while (pending.size < length) pending = readMore(pending, read)
            val body = littleEndian(pending).apply { position(HEADER_SIZE) }
            if (type == FAULT && length >= HEADER_SIZE + RESPONSE_HEADER_SIZE + Int.SIZE_BYTES) {
                val status = body.getInt(HEADER_SIZE + RESPONSE_HEADER_SIZE)
                if (status == ACCESS_DENIED) throw AccessDenied()
            }
            checked(type == expectedType)
            if (type == RESPONSE) {
                checked(length >= HEADER_SIZE + RESPONSE_HEADER_SIZE)
                checked(body.getShort(HEADER_SIZE + Int.SIZE_BYTES).toInt() == 0)
                body.position(HEADER_SIZE + RESPONSE_HEADER_SIZE)
            }
            checked(payload.size() <= MAX_REPLY_SIZE - (length - body.position()))
            payload.write(pending, body.position(), length - body.position())
            if (flags and LAST != 0) {
                checked(pending.size == length)
                return littleEndian(payload.toByteArray())
            }
            pending = pending.copyOfRange(length, pending.size)
        }
        throw IOException("SMB 共享枚举响应片段过多")
    }

    private fun readMore(
        pending: ByteArray,
        read: () -> ByteArray,
    ): ByteArray {
        val next = read()
        checked(next.isNotEmpty() && pending.size <= MAX_REPLY_SIZE - next.size)
        return pending + next
    }

    private fun readBindAck(reply: ByteBuffer) {
        checked(reply.remaining() >= BIND_ACK_ADDRESS_OFFSET + Short.SIZE_BYTES)
        reply.position(BIND_ACK_ADDRESS_OFFSET)
        val addressLength = reply.short.toUShort().toInt()
        skip(reply, addressLength)
        align(reply)
        checked(reply.get().toInt() == 1)
        skip(reply, NDR_POINTER_ALIGNMENT - Byte.SIZE_BYTES)
        checked(reply.short.toInt() == 0)
        skip(reply, 2)
        val syntax = ByteArray(ndrSyntax.size).also(reply::get)
        checked(syntax.contentEquals(ndrSyntax))
    }

    private fun readPage(
        reply: ByteBuffer,
        shares: MutableMap<String, String>,
    ): Int? {
        checked(reply.remaining() >= ENUM_MIN_RESPONSE_BYTES)
        val status = reply.getInt(reply.limit() - Int.SIZE_BYTES)
        if (status == ACCESS_DENIED) throw AccessDenied()
        checked(status == 0 || status == MORE_DATA)
        checked(reply.int == INFO_LEVEL && reply.int == INFO_LEVEL)
        if (reply.int != 0) readShares(reply, shares)
        align(reply)
        reply.int // TotalEntries
        val resume = if (reply.int != 0) reply.int else 0
        checked(reply.int == status && !reply.hasRemaining())
        if (status == 0) return null
        checked(resume != 0)
        return resume
    }

    private fun readShares(
        reply: ByteBuffer,
        shares: MutableMap<String, String>,
    ) {
        val entries = reply.int
        if (reply.int == 0) {
            checked(entries == 0)
            return
        }
        val arraySize = reply.int
        checked(entries == arraySize && arraySize in 0..MAX_SHARES && arraySize <= reply.remaining() / SHARE_INFO_BYTES)
        val fields = List(arraySize) { ShareFields(reply.int != 0, reply.int, reply.int != 0) }
        fields.forEach { share ->
            val name = if (share.hasName) readString(reply) else null
            if (share.hasRemark) readString(reply)
            if (name != null && isVisibleDiskShare(name, share.type)) {
                shares.putIfAbsent(name.lowercase(), name)
                checked(shares.size <= MAX_SHARES)
            }
        }
    }

    private fun isVisibleDiskShare(
        name: String,
        type: Int,
    ): Boolean =
        type and (SHARE_TYPE_MASK or SHARE_SPECIAL) == 0 &&
            !name.endsWith('$') &&
            childPath("", name) != null

    private fun readString(reply: ByteBuffer): String {
        align(reply)
        val capacity = reply.int
        val offset = reply.int
        val length = reply.int
        checked(capacity > 0 && offset == 0 && length in 1..capacity && length <= reply.remaining() / 2)
        val chars = ByteArray(length * 2).also(reply::get)
        checked(chars[chars.lastIndex] == 0.toByte() && chars[chars.lastIndex - 1] == 0.toByte())
        return String(chars, 0, chars.size - 2, Charsets.UTF_16LE)
    }

    private fun align(reply: ByteBuffer) = skip(reply, (-reply.position()) and (NDR_POINTER_ALIGNMENT - 1))

    private fun skip(
        reply: ByteBuffer,
        bytes: Int,
    ) {
        checked(bytes <= reply.remaining())
        reply.position(reply.position() + bytes)
    }

    private fun littleEndian(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun checked(valid: Boolean) {
        if (!valid) throw IOException("SMB 共享枚举响应无效")
    }
}

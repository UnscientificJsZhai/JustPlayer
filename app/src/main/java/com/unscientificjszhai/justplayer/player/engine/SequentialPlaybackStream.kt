package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * 为可重新打开、长度已知的顺序文件提供解复用器所需的字节区间。
 * 每次只从远端读取到所需位置，关闭会话后停止仍在顺读的请求。
 *
 * @param source 不支持协议级偏移读取的远端媒体。
 * @param totalLengthBytes 协议声明或顺序读取确认的文件总长。
 * @param completeFile 探测文件头时已读完的小文件，其他情况为空。
 */
internal class SequentialPlaybackStream(
    private val source: RandomAccessRemoteStream,
    override val totalLengthBytes: Long,
    private val completeFile: ByteArray?,
) : RandomAccessRemoteStream by source {
    @Volatile private var closed = false
    override val isExactSeekSupported: Boolean = true

    override fun openAt(byteOffset: Long): InputStream {
        require(byteOffset in 0..totalLengthBytes)
        if (closed) throw IOException("播放会话已结束")
        if (completeFile != null) return completeFile.inputStream(byteOffset.toInt(), completeFile.size - byteOffset.toInt())
        val input = source.openAt(0)
        var ready = false
        try {
            if (byteOffset > 0) {
                val buffer = ByteArray(64 * 1024)
                var remaining = byteOffset
                while (remaining > 0) {
                    if (closed) throw IOException("播放会话已结束")
                    val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (count <= 0) throw EOFException("共享文件在定位前结束")
                    remaining -= count
                }
            }
            ready = true
            return input
        } finally {
            if (!ready) input.close()
        }
    }

    override fun close() {
        closed = true
        source.close()
    }
}

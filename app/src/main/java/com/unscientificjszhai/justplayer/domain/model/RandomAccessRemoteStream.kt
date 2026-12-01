package com.unscientificjszhai.justplayer.domain.model

import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream

/** 描述远程文件的长度、精确定位能力和按偏移读取的入口。 */
interface RandomAccessRemoteStream : Closeable {
    val totalLengthBytes: Long
    val isExactSeekSupported: Boolean

    /**
     * 从指定字节偏移打开独立数据流，调用方负责关闭。
     *
     * @param byteOffset 相对文件起点的字节偏移，不支持随机读取时须为零。
     * @return 从请求位置开始读取的输入流。
     */
    fun openAt(byteOffset: Long): InputStream

    /**
     * 读取索引所需的一小段数据；支持区间请求的协议可同时指定结束偏移。
     *
     * @param byteOffset 首字节的绝对偏移。
     * @param count 必须完整返回的字节数。
     * @return 精确区间内的字节，提前结束时抛出读取错误。
     */
    fun readRange(
        byteOffset: Long,
        count: Int,
    ): ByteArray = ByteArray(count).also { bytes -> openAt(byteOffset).use { DataInputStream(it).readFully(bytes) } }

    /**
     * 在同一短时元数据查询内复用连续的协议请求，读取器仅在回调期间有效。
     *
     * @param block 接收按绝对位置读取指定字节数的函数。
     * @return 调用方生成的索引或字幕结果。
     */
    fun <T> withRangeReader(block: ((Long, Int) -> ByteArray) -> T): T = block(::readRange)

    /** 释放远程文件句柄持有的共享资源，默认无需额外清理。 */
    override fun close() = Unit
}

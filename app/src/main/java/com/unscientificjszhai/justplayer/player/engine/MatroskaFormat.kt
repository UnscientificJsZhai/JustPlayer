package com.unscientificjszhai.justplayer.player.engine

/** 保存 RFC 9559 的 Matroska 元素标识以及两种读取器共用的 EBML 整数编码约定。 */
internal object MatroskaFormat {
    const val EBML = 0x1a45dfa3
    const val SEGMENT = 0x18538067
    const val SEEK_HEAD = 0x114d9b74
    const val SEEK = 0x4dbb
    const val SEEK_ID = 0x53ab
    const val SEEK_POSITION = 0x53ac
    const val INFO = 0x1549a966
    const val TIMESTAMP_SCALE = 0x2ad7b1
    const val TRACKS = 0x1654ae6b
    const val TRACK_ENTRY = 0xae
    const val TRACK_NUMBER = 0xd7
    const val TRACK_TYPE = 0x83
    const val VIDEO = 0xe0
    const val COLOUR = 0x55b0
    const val PRIMARIES = 0x55bb
    const val TRANSFER = 0x55ba
    const val CONTENT_ENCODINGS = 0x6d80
    const val TRACK_TIMESTAMP_SCALE = 0x23314f
    const val TRACK_OFFSET = 0x537f
    const val CODEC_DELAY = 0x56aa
    const val CODEC_DECODE_ALL = 0xaa
    const val SEEK_PRE_ROLL = 0x56bb
    const val CODEC_ID = 0x86
    const val CODEC_PRIVATE = 0x63a2
    const val ATTACHMENTS = 0x1941a469
    const val ATTACHED_FILE = 0x61a7
    const val FILE_NAME = 0x466e
    const val FILE_MIME_TYPE = 0x4660
    const val FILE_DATA = 0x465c
    const val CLUSTER = 0x1f43b675
    const val TIMESTAMP = 0xe7
    const val BLOCK_GROUP = 0xa0
    const val SIMPLE_BLOCK = 0xa3
    const val BLOCK = 0xa1
    const val BLOCK_ADDITIONS = 0x75a1
    const val CODEC_STATE = 0xa4
    const val DISCARD_PADDING = 0x75a2
    const val SLICES = 0x8e
    const val REFERENCE_BLOCK = 0xfb
    const val BLOCK_DURATION = 0x9b
    const val CUES = 0x1c53bb6b
    const val CUE_POINT = 0xbb
    const val CUE_TIME = 0xb3
    const val CUE_TRACK_POSITIONS = 0xb7
    const val CUE_TRACK = 0xf7
    const val CUE_CLUSTER_POSITION = 0xf1
    const val CUE_RELATIVE_POSITION = 0xf0
    const val CUE_DURATION = 0xb2
    const val VOID = 0xec
    const val CRC = 0xbf

    const val VINT_DATA_BITS_PER_BYTE = Byte.SIZE_BITS - 1
    const val MAX_ID_WIDTH = Int.SIZE_BYTES
    const val MAX_SIZE_WIDTH = Long.SIZE_BYTES

    /**
     * 根据首字节的高位标记读取 EBML 变长整数的编码宽度。
     *
     * @param firstByte 取值为 0 至 255 的首字节。
     * @param maxWidth 当前字段允许的最大字节数。
     * @return 含标记位在内的编码字节数，无有效标记时抛出异常。
     */
    fun vintWidth(
        firstByte: Int,
        maxWidth: Int,
    ): Int {
        val width = Integer.numberOfLeadingZeros(firstByte) - (Int.SIZE_BITS - Byte.SIZE_BITS) + 1
        require(width in 1..maxWidth) { "无效的 EBML 变长整数宽度 $width" }
        return width
    }

    /**
     * 计算指定宽度下保留给未知长度的全一载荷。
     *
     * @param width 变长整数的编码字节数。
     * @return 去除宽度标记位后的未知长度标记。
     */
    fun unknownSize(width: Int): Long = (1L shl (VINT_DATA_BITS_PER_BYTE * width)) - 1
}

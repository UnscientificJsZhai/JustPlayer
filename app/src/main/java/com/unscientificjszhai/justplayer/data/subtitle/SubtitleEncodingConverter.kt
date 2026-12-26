package com.unscientificjszhai.justplayer.data.subtitle

import com.unscientificjszhai.justplayer.domain.model.MAX_EXTERNAL_SUBTITLE_BYTES
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale

/** 兼容同包调用方的字幕格式异常别名。 */
internal typealias InvalidSubtitleFormat = com.unscientificjszhai.justplayer.domain.model.InvalidSubtitleFormat

private const val STREAM_CHUNK_BYTES = 64 * 1024
private const val BOM_PROBE_BYTES = 4
private const val UTF8_BOM_LENGTH = 3
private const val UTF16_BOM_LENGTH = 2
private const val MAX_LINE_PREFIX_CHARS = 256
private const val CACHE_MAX_TOTAL_BYTES = 1024L * 1024L * 1024L
private const val CACHE_MIN_RETAIN_FILES = 4
private const val STALE_TEMP_AGE_MS = 10L * 60L * 1000L
private const val BYTE_MASK = 0xFF
private const val BOM_EF = 0xEF
private const val BOM_BB = 0xBB
private const val BOM_BF = 0xBF
private const val BOM_FE = 0xFE
private const val BOM_FF = 0xFF

/** 识别字幕编码并以恒定内存流式校验和转码 SRT、WebVTT、ASS 或 SSA 字幕文件。 */
internal object SubtitleEncodingConverter {
    private val supportedExtensions = setOf("srt", "vtt", "ass", "ssa")
    private val timestampRegex = Regex("""^\s*(?:\d+:)?\d{2}:\d{2}[.,]\d{3}\s+-->\s+(?:\d+:)?\d{2}:\d{2}[.,]\d{3}""")
    private val dialogueRegex = Regex("""^\s*Dialogue\s*:""", RegexOption.IGNORE_CASE)
    private val pinLock = Any()
    private val pinnedCacheCounts = HashMap<String, Int>()

    /**
     * 增加指定字幕缓存文件的活跃引用计数，防止在会话仍持有该轨道期间被配额修剪误删。
     *
     * @param file 需要受保护的 UTF-8 字幕缓存文件。
     */
    fun pinCacheFile(file: File) {
        val key = normalizedCacheKey(file)
        synchronized(pinLock) {
            pinnedCacheCounts[key] = (pinnedCacheCounts[key] ?: 0) + 1
        }
    }

    /**
     * 释放指定字幕缓存文件的一次活跃引用计数；计数归零后允许后续配额修剪回收。
     *
     * @param file 不再被对应轨道持有的字幕缓存文件。
     */
    fun unpinCacheFile(file: File) {
        val key = normalizedCacheKey(file)
        synchronized(pinLock) {
            val current = pinnedCacheCounts[key] ?: return
            if (current <= 1) {
                pinnedCacheCounts.remove(key)
            } else {
                pinnedCacheCounts[key] = current - 1
            }
        }
    }

    /**
     * 查询指定字幕缓存文件当前是否仍被任意活跃外挂轨道引用保护。
     *
     * @param file 待检查的字幕缓存文件。
     * @return 活跃引用计数大于 0 时返回真。
     */
    fun isCacheFilePinned(file: File): Boolean {
        val key = normalizedCacheKey(file)
        synchronized(pinLock) {
            return (pinnedCacheCounts[key] ?: 0) > 0
        }
    }

    /**
     * 按字节序标记、UTF-8 和后备编码解码，并校验文本是否符合扩展名对应的字幕格式。
     *
     * @param bytes 从字幕文件读取的原始字节。
     * @param extension 用于校验字幕结构的文件扩展名。
     * @param fallbackEncoding 无字节序标记且 UTF-8 解码失败时使用的首选字符集，设为 UTF-8 时回退到 GB18030。
     * @return 解码并通过格式检查的字幕文本。
     */
    fun decode(
        bytes: ByteArray,
        extension: String,
        fallbackEncoding: String,
    ): String {
        val normalizedExt = normalizeSupportedExtension(extension)
        val output = StringBuilder(bytes.size.coerceAtMost(STREAM_CHUNK_BYTES))
        runWithCharsetFallback(
            streamOpener = { ByteArrayInputStream(bytes) },
            fallbackEncoding = fallbackEncoding,
            onBeforeRetry = { output.setLength(0) },
        ) { input, probe, charset ->
            decodeStreamToConsumer(
                input = input,
                probe = probe,
                charset = charset,
                extension = normalizedExt,
                maxInputBytes = MAX_EXTERNAL_SUBTITLE_BYTES,
                checkCancelled = {},
            ) { chars, length ->
                output.appendRange(chars, 0, length)
            }
        }
        return output.toString()
    }

    /**
     * 以恒定约 256 KiB 内存缓冲区将任意编码字幕流式转码为无 BOM 的 UTF-8 缓存文件，
     * 同步完成全文件控制字符与格式特征校验、输入体积上限拦截与 SHA-256 去重落盘。
     *
     * @param streamOpener 按需打开字幕原始字节流的工厂；UTF-8 解码失败回退时可能被再次调用。
     * @param extension 用于结构校验与缓存命名的文件扩展名。
     * @param fallbackEncoding 无 BOM 且 UTF-8 失败时使用的回退字符集；设为 `UTF-8` 时回退 `GB18030`。
     * @param cacheDir 存放转码后 UTF-8 字幕文件的缓存目录。
     * @param maxInputBytes 允许读取的原始字节上限，超过后立即抛出 [SubtitleTooLarge]。
     * @param checkCancelled 周期性协作取消检查回调。
     * @param maxCacheTotalBytes 缓存目录修剪配额上限，默认 1 GiB。
     * @return 校验通过且以内容 SHA-256 命名的 UTF-8 缓存文件。
     */
    @Suppress("LongParameterList") // 对外提供带默认值的流式转码与缓存配额可选参数。
    fun transcodeToUtf8File(
        streamOpener: () -> InputStream,
        extension: String,
        fallbackEncoding: String,
        cacheDir: File,
        maxInputBytes: Long = MAX_EXTERNAL_SUBTITLE_BYTES,
        checkCancelled: () -> Unit = {},
        maxCacheTotalBytes: Long = CACHE_MAX_TOTAL_BYTES,
    ): File {
        val normalizedExt = normalizeSupportedExtension(extension)
        if (!cacheDir.isDirectory && !cacheDir.mkdirs()) throw IOException("无法打开字幕缓存")
        var activeTemp: File? = null
        try {
            val (tempFile, sha256Hex) =
                runWithCharsetFallback(
                    streamOpener = streamOpener,
                    fallbackEncoding = fallbackEncoding,
                    onBeforeRetry = {
                        activeTemp?.delete()
                        activeTemp = null
                    },
                ) { input, probe, charset ->
                    val tmp = File.createTempFile("subtitle-", ".tmp", cacheDir)
                    activeTemp = tmp
                    val digest =
                        transcodeSinglePassToFile(
                            input = input,
                            probe = probe,
                            charset = charset,
                            extension = normalizedExt,
                            targetTemp = tmp,
                            maxInputBytes = maxInputBytes,
                            checkCancelled = checkCancelled,
                        )
                    tmp to digest
                }
            val target = File(cacheDir, "$sha256Hex.$normalizedExt")
            if (target.exists()) {
                tempFile.delete()
                target.setLastModified(System.currentTimeMillis())
            } else if (!tempFile.renameTo(target) && !target.exists()) {
                throw IOException("无法写入字幕缓存")
            }
            activeTemp = null
            pruneCacheDir(cacheDir, keepFile = target, maxCacheTotalBytes = maxCacheTotalBytes)
            return target
        } finally {
            activeTemp?.delete()
        }
    }

    private fun normalizeSupportedExtension(extension: String): String {
        val lower = extension.lowercase(Locale.ROOT)
        if (lower !in supportedExtensions) throw InvalidSubtitleFormat()
        return lower
    }

    private fun resolveFallbackCharset(fallbackEncoding: String): Charset {
        val charset = Charset.forName(fallbackEncoding)
        return if (charset == Charsets.UTF_8) Charset.forName("GB18030") else charset
    }

    private fun <T> runWithCharsetFallback(
        streamOpener: () -> InputStream,
        fallbackEncoding: String,
        onBeforeRetry: () -> Unit,
        block: (InputStream, BomProbeResult, Charset) -> T,
    ): T {
        val firstAttempt =
            streamOpener().use { stream ->
                val probe = probeBom(stream)
                if (probe.lockedCharset != null) {
                    return block(stream, probe, probe.lockedCharset)
                }
                try {
                    Result.success(block(stream, probe, Charsets.UTF_8))
                } catch (error: CharacterCodingException) {
                    Result.failure(error)
                }
            }
        firstAttempt.getOrNull()?.let { return it }
        onBeforeRetry()
        val fallbackCharset = resolveFallbackCharset(fallbackEncoding)
        return streamOpener().use { stream ->
            val probe = probeBom(stream)
            block(stream, probe, fallbackCharset)
        }
    }

    private fun probeBom(input: InputStream): BomProbeResult {
        val buf = ByteArray(BOM_PROBE_BYTES)
        var len = 0
        while (len < BOM_PROBE_BYTES) {
            val read = input.read(buf, len, BOM_PROBE_BYTES - len)
            if (read < 0) break
            len += read
        }
        fun matches(vararg expected: Int): Boolean =
            len >= expected.size && expected.indices.all { (buf[it].toInt() and BYTE_MASK) == expected[it] }

        return when {
            matches(BOM_FF, BOM_FE, 0x00, 0x00) || matches(0x00, 0x00, BOM_FE, BOM_FF) -> {
                throw CharacterCodingException()
            }

            matches(BOM_EF, BOM_BB, BOM_BF) -> {
                BomProbeResult(buf, len, UTF8_BOM_LENGTH, Charsets.UTF_8)
            }

            matches(BOM_FF, BOM_FE) -> {
                BomProbeResult(buf, len, UTF16_BOM_LENGTH, Charsets.UTF_16LE)
            }

            matches(BOM_FE, BOM_FF) -> {
                BomProbeResult(buf, len, UTF16_BOM_LENGTH, Charsets.UTF_16BE)
            }

            else -> {
                BomProbeResult(buf, len, 0, null)
            }
        }
    }

    @Suppress("LongParameterList") // 单遍流式转码落盘需串联输入源、字符集、目标文件与取消检查。
    private fun transcodeSinglePassToFile(
        input: InputStream,
        probe: BomProbeResult,
        charset: Charset,
        extension: String,
        targetTemp: File,
        maxInputBytes: Long,
        checkCancelled: () -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val encoder =
            Charsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        val outBuf = ByteBuffer.allocate(STREAM_CHUNK_BYTES)
        val pendingChars = CharBuffer.allocate(STREAM_CHUNK_BYTES + 2)

        FileOutputStream(targetTemp).use { fos ->
            fun drainEncoded() {
                outBuf.flip()
                if (outBuf.hasRemaining()) {
                    val count = outBuf.remaining()
                    fos.write(outBuf.array(), 0, count)
                    digest.update(outBuf.array(), 0, count)
                }
                outBuf.clear()
            }

            fun encodePending(endOfInput: Boolean) {
                pendingChars.flip()
                var finished = false
                while (!finished) {
                    val res = encoder.encode(pendingChars, outBuf, endOfInput)
                    drainEncoded()
                    if (res.isError) res.throwException()
                    finished = res.isUnderflow
                }
                pendingChars.compact()
            }

            decodeStreamToConsumer(
                input = input,
                probe = probe,
                charset = charset,
                extension = extension,
                maxInputBytes = maxInputBytes,
                checkCancelled = checkCancelled,
            ) { chars, length ->
                var offset = 0
                while (offset < length) {
                    val step = minOf(length - offset, pendingChars.remaining())
                    pendingChars.put(chars, offset, step)
                    offset += step
                    encodePending(endOfInput = false)
                }
            }

            encodePending(endOfInput = true)
            var flushed = false
            while (!flushed) {
                val res = encoder.flush(outBuf)
                drainEncoded()
                if (res.isError) res.throwException()
                flushed = res.isUnderflow
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("LongParameterList") // 流式解码循环需统一维护字节上限、格式校验与字符消费回调。
    private fun decodeStreamToConsumer(
        input: InputStream,
        probe: BomProbeResult,
        charset: Charset,
        extension: String,
        maxInputBytes: Long,
        checkCancelled: () -> Unit,
        onChars: (CharArray, Int) -> Unit,
    ) {
        val validator = StreamingFormatValidator(extension, timestampRegex, dialogueRegex)
        val decoder =
            charset
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        val inBuf = ByteBuffer.allocate(STREAM_CHUNK_BYTES)
        val charBuf = CharBuffer.allocate(STREAM_CHUNK_BYTES)

        var totalReadBytes = probe.length.toLong()
        if (totalReadBytes > maxInputBytes) throw SubtitleTooLarge()
        val initialRemaining = probe.length - probe.bomLength
        if (initialRemaining > 0) {
            inBuf.put(probe.bytes, probe.bomLength, initialRemaining)
        }

        fun consumeDecodedChars() {
            charBuf.flip()
            val len = charBuf.remaining()
            if (len > 0) {
                validator.consume(charBuf.array(), len)
                onChars(charBuf.array(), len)
            }
            charBuf.clear()
        }

        fun decodeAvailable(endOfInput: Boolean) {
            inBuf.flip()
            var finished = false
            while (!finished) {
                val res = decoder.decode(inBuf, charBuf, endOfInput)
                consumeDecodedChars()
                if (res.isError) res.throwException()
                finished = res.isUnderflow
            }
            inBuf.compact()
        }

        var reachedEof = false
        while (!reachedEof) {
            checkCancelled()
            val read = input.read(inBuf.array(), inBuf.position(), inBuf.remaining())
            if (read < 0) {
                reachedEof = true
            } else if (read > 0) {
                totalReadBytes += read.toLong()
                if (totalReadBytes > maxInputBytes) throw SubtitleTooLarge()
                inBuf.position(inBuf.position() + read)
                decodeAvailable(endOfInput = false)
            }
        }
        decodeAvailable(endOfInput = true)
        var flushed = false
        while (!flushed) {
            val res = decoder.flush(charBuf)
            consumeDecodedChars()
            if (res.isError) res.throwException()
            flushed = res.isUnderflow
        }
        validator.finish()
    }

    private fun pruneCacheDir(
        cacheDir: File,
        keepFile: File,
        maxCacheTotalBytes: Long,
    ) {
        val entries = cacheDir.listFiles() ?: return
        val now = System.currentTimeMillis()
        val cachedFiles = mutableListOf<File>()
        for (file in entries) {
            if (!file.isFile) continue
            if (file.name.endsWith(".tmp")) {
                if (now - file.lastModified() > STALE_TEMP_AGE_MS) {
                    file.delete()
                }
            } else {
                cachedFiles += file
            }
        }
        val keepKey = normalizedCacheKey(keepFile)
        cachedFiles.sortByDescending { it.lastModified() }
        var retainedCount = 0
        var retainedBytes = 0L
        for (file in cachedFiles) {
            val fileKey = normalizedCacheKey(file)
            val isTarget = fileKey == keepKey
            val size = file.length().coerceAtLeast(0L)
            val isPinned = isCacheFilePinned(file)
            val mustKeep = isTarget || isPinned || retainedCount < CACHE_MIN_RETAIN_FILES || retainedBytes + size <= maxCacheTotalBytes
            if (mustKeep) {
                retainedCount++
                retainedBytes += size
            } else {
                deleteIfUnpinned(file, fileKey)
            }
        }
    }

    private fun deleteIfUnpinned(
        file: File,
        fileKey: String,
    ) {
        synchronized(pinLock) {
            if ((pinnedCacheCounts[fileKey] ?: 0) == 0) {
                file.delete()
            }
        }
    }

    private fun normalizedCacheKey(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    /**
     * 记录流起始 4 字节 BOM 探测结果。
     *
     * @property bytes 已从输入流预读的起始字节缓冲。
     * @property length 缓冲中实际有效字节数。
     * @property bomLength 需要跳过的 BOM 字节长度。
     * @property lockedCharset 若命中 BOM 则锁定对应的字符集，否则为空。
     */
    private class BomProbeResult(
        val bytes: ByteArray,
        val length: Int,
        val bomLength: Int,
        val lockedCharset: Charset?,
    )

    /**
     * 在流式解码过程中以 O(1) 内存校验控制字符及 SRT/WebVTT/ASS/SSA 基本文件结构。
     *
     * @param extension 已小写规范化的字幕扩展名。
     * @param timestampRegex SRT/WebVTT 时间轴行匹配正则。
     * @param dialogueRegex ASS/SSA 对白行匹配正则。
     */
    private class StreamingFormatValidator(
        private val extension: String,
        private val timestampRegex: Regex,
        private val dialogueRegex: Regex,
    ) {
        private val linePrefix = StringBuilder(MAX_LINE_PREFIX_CHARS)
        private var isFirstLine = true
        private var seenNonEmptyLine = false
        private var hasTimestamp = false
        private var vttHeaderValid = false
        private var hasEventsSection = false
        private var hasDialogueLine = false

        fun consume(
            chars: CharArray,
            length: Int,
        ) {
            for (i in 0 until length) {
                val c = chars[i]
                if (c.isISOControl() && c != '\r' && c != '\n' && c != '\t') {
                    throw InvalidSubtitleFormat()
                }
                if (c == '\r' || c == '\n') {
                    finishLine()
                } else if (linePrefix.length < MAX_LINE_PREFIX_CHARS) {
                    linePrefix.append(c)
                }
            }
        }

        fun finish() {
            finishLine()
            val valid =
                when (extension) {
                    "srt" -> hasTimestamp
                    "vtt" -> vttHeaderValid && hasTimestamp
                    "ass", "ssa" -> hasEventsSection && hasDialogueLine
                    else -> false
                }
            if (!valid) throw InvalidSubtitleFormat()
        }

        private fun finishLine() {
            if (linePrefix.isEmpty()) return
            var line = linePrefix.toString()
            linePrefix.setLength(0)
            if (isFirstLine) {
                isFirstLine = false
                if (line.isNotEmpty() && line[0] == '\uFEFF') {
                    line = line.substring(1)
                }
            }
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return
            when (extension) {
                "srt" -> {
                    if (!hasTimestamp && timestampRegex.containsMatchIn(line)) hasTimestamp = true
                }

                "vtt" -> {
                    if (!seenNonEmptyLine) {
                        seenNonEmptyLine = true
                        vttHeaderValid = trimmed.startsWith("WEBVTT")
                    }
                    if (!hasTimestamp && timestampRegex.containsMatchIn(line)) hasTimestamp = true
                }

                "ass", "ssa" -> {
                    if (!hasEventsSection && trimmed.equals("[Events]", ignoreCase = true)) {
                        hasEventsSection = true
                    } else if (!hasDialogueLine && dialogueRegex.containsMatchIn(line)) {
                        hasDialogueLine = true
                    }
                }
            }
        }
    }
}

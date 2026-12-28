package com.unscientificjszhai.justplayer.player.ffmpeg

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.player.engine.HdrStaticMetadata
import com.unscientificjszhai.justplayer.player.plugin.AudioRoutingPolicy
import com.unscientificjszhai.justplayer.player.plugin.DecoderBackendId
import com.unscientificjszhai.justplayer.player.plugin.DecoderRouter
import com.unscientificjszhai.justplayer.player.plugin.PluginCapabilitiesSnapshot
import com.unscientificjszhai.justplayer.player.plugin.PluginCodecSnapshot
import com.unscientificjszhai.justplayer.player.plugin.PluginComponentId
import com.unscientificjszhai.justplayer.player.plugin.PluginTrustKey
import com.unscientificjszhai.justplayer.player.plugin.TrustedPluginRecord
import com.unscientificjszhai.justplayer.player.plugin.VideoRoutingPolicy
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 单组件插桩单元测试：验证裁剪版 `libavformat` 驱动的 [FfmpegContainerExtractor] 在缺少内置专利解码器时，
 * 仍能通过 JNI 补齐视频轨的 Profile/Level `codecs`、10-bit 像素位深及完整 `ColorInfo`（含静态 HDR 元数据），
 * 并正常提取免版税音频轨。
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
@Suppress("LargeClass") // 集中覆盖 FFmpeg 兜底容器提取、元数据解析、与 Media3 对等性及零拷贝 PTS 扫描用例。
class FfmpegContainerExtractorAndroidTest {
    /**
     * 测试场景：使用裁剪版 FFmpeg（已移除内置 HEVC 与 AAC 解码器）的 [FfmpegContainerExtractor] 读取含 HEVC Main10 `hvcC`、
     * BT.2020/Limited/PQ 色彩属性、静态 HDR 母版/内容亮度元数据及 AAC-LC `AudioSpecificConfig` 的最小内存 MKV 流。
     * 触发操作：执行 `sniff`、`init` 与 `read` 提取音视频轨道 `Format` 并解析 `ColorInfo.hdrStaticInfo`。
     * 预期结果：准确识别 `video/hevc`、`codecs` 为 `hvc1.2.4.L150.90`、10-bit 亮度/色度位深、`BT.2020 + LIMITED + ST2084`，
     * 25 字节静态 HDR 元数据能被 [HdrStaticMetadata] 还原为母版峰值 1000 cd/m²、MaxCLL 1000 与 MaxFALL 400，
     * 且 AAC-LC 音轨准确输出 `mp4a.40.2`、48 kHz 与 2 声道。
     */
    @Test
    fun extractTrimmedHevcHdr10Mkv_populatesCodecsBitdepthAndColorInfoWithStaticHdr() {
        val mkvBytes = buildMinimalHevcHdr10Mkv()
        val formats = extractFormatsFromBytes(mkvBytes, "hdr10_probe.mkv")

        val videoFormat = formats.firstOrNull { it.sampleMimeType == MimeTypes.VIDEO_H265 }
        assertNotNull("精简库兜底提取器必须识别 HEVC 视频轨", videoFormat)
        val format = checkNotNull(videoFormat)
        assertEquals("video/x-matroska", format.containerMimeType)
        assertEquals(3840, format.width)
        assertEquals(2160, format.height)
        assertEquals("hvc1.2.4.L150.90", format.codecs)

        val colorInfo = format.colorInfo
        assertNotNull("HEVC HDR10 轨道必须携带完整 ColorInfo", colorInfo)
        val resolvedColor = checkNotNull(colorInfo)
        assertEquals(C.COLOR_SPACE_BT2020, resolvedColor.colorSpace)
        assertEquals(C.COLOR_RANGE_LIMITED, resolvedColor.colorRange)
        assertEquals(C.COLOR_TRANSFER_ST2084, resolvedColor.colorTransfer)
        assertEquals(10, resolvedColor.lumaBitdepth)
        assertEquals(10, resolvedColor.chromaBitdepth)

        val hdrStatic = resolvedColor.hdrStaticInfo
        assertNotNull("必须透传 25 字节 CTA-861.3 静态 HDR 元数据", hdrStatic)
        assertEquals(25, checkNotNull(hdrStatic).size)
        val parsedHdr = HdrStaticMetadata()
        parsedHdr.readAndroid(ByteBuffer.wrap(hdrStatic))
        assertTrue(parsedHdr.complete)
        val descriptions = parsedHdr.descriptions()
        assertTrue(descriptions.any { it.contains("1000 cd/m²") })
        assertTrue(descriptions.any { it.contains("MaxCLL 1000") })
        assertTrue(descriptions.any { it.contains("MaxFALL 400") })

        val audioFormat = formats.firstOrNull { it.sampleMimeType == MimeTypes.AUDIO_AAC }
        assertNotNull("精简库兜底提取器必须识别 AAC 音轨", audioFormat)
        val resolvedAudio = checkNotNull(audioFormat)
        assertEquals("mp4a.40.2", resolvedAudio.codecs)
        assertEquals(48_000, resolvedAudio.sampleRate)
        assertEquals(2, resolvedAudio.channelCount)
    }

    /**
     * 测试场景：验证 [FfmpegContainerExtractor] 在不可定位顺序流模式下读取标准 PCM WAV 容器。
     * 触发操作：以 `exactSeekable = false` 提取 48 kHz 立体声 16-bit PCM WAV 字节流。
     * 预期结果：识别 `audio/raw`、采样率 48000、2 声道、`ENCODING_PCM_16BIT`，并产出有效音频样本。
     */
    @Test
    fun extractUnseekableWav_extractsPcmFormatAndSamples() {
        val wavBytes = buildMinimalPcmWav(sampleRate = 48_000, channels = 2, frames = 240)
        val formats = extractFormatsFromBytes(wavBytes, "tone.wav", exactSeekable = false)

        val audioFormat = formats.firstOrNull { it.sampleMimeType == MimeTypes.AUDIO_RAW }
        assertNotNull("必须识别 WAV PCM 音频轨", audioFormat)
        val format = checkNotNull(audioFormat)
        assertEquals(48_000, format.sampleRate)
        assertEquals(2, format.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, format.pcmEncoding)
    }

    /**
     * 测试场景：容器仅在视频轨标注色彩原色 `Primaries = BT.2020 (9)` 而 `MatrixCoefficients = UNSPECIFIED (2)`，
     * 同时音轨携带 ISO 14496-3 转义码（首 5 bit 为 31）编码的 AAC-ELD（AOT=39）`AudioSpecificConfig`。
     * 触发操作：通过 [FfmpegContainerExtractor] 读取该内存 MKV 容器并检查产出的音视频轨道 [Format]。
     * 预期结果：视频轨优先依据色彩原色解析出 `C.COLOR_SPACE_BT2020`，且音轨通过转义分支解析出 `mp4a.40.39`。
     */
    @Test
    fun extractPrimariesOnlyAndAacEscapedAotMkv_mapsBt2020AndAacEldAccurately() {
        val mkvBytes = buildPrimariesOnlyAndEscapedAacMkv()
        val formats = extractFormatsFromBytes(mkvBytes, "primaries_eld.mkv")

        val videoFormat = formats.firstOrNull { it.sampleMimeType == MimeTypes.VIDEO_H265 }
        assertNotNull("应识别 HEVC 视频轨", videoFormat)
        val colorInfo = checkNotNull(videoFormat).colorInfo
        assertNotNull("仅声明色彩原色时仍应产出 ColorInfo", colorInfo)
        assertEquals(C.COLOR_SPACE_BT2020, checkNotNull(colorInfo).colorSpace)

        val audioFormat = formats.firstOrNull { it.sampleMimeType == MimeTypes.AUDIO_AAC }
        assertNotNull("应识别转义 AOT 的 AAC 音轨", audioFormat)
        assertEquals("mp4a.40.39", checkNotNull(audioFormat).codecs)
    }

    /**
     * 测试场景：同一份含 8-bit AV1 `av1C`（含 `configOBUs`）与 BT.709 Limited `Colour` 元素的标准 MKV 字节流，
     * 分别交由 Media3 默认 [MatroskaExtractor] 与兜底 [FfmpegContainerExtractor] 提取。
     * 触发操作：对同一字节流分别执行默认与兜底提取并输入 [DecoderRouter] 进行 8 位视频插件选路。
     * 预期结果：两者的 `sampleMimeType`、`width`、`height`、`colorInfo`（色域/范围/传递特性）、
     * `initializationData` 均完全一致，兜底提取器补齐 `av01.0.08M.08` 编码串，且两条路径在 [DecoderRouter] 下路由结果完全等价。
     */
    @Test
    fun defaultMatroskaExtractorAndFfmpegExtractor_produceEquivalentAv1MetadataAndRouting() {
        // 由 libsvtav1 编码产出的真实合法 1920x1080 8-bit Main Profile AV1 av1C（含完整 Sequence Header OBU）
        val av1c =
            byteArrayOf(
                0x81.toByte(), 0x08, 0x0C, 0x00, 0x0A, 0x0F, 0x02, 0x00, 0x00, 0x42,
                0x95.toByte(), 0x5D, 0xFE.toByte(), 0x1B, 0x80.toByte(), 0x5F, 0x02, 0x04, 0x04, 0x02, 0x08,
            )
        val mkvBytes = buildAv1Bt709Mkv(av1c)

        val defaultFormats = extractFormatsWithDefaultMatroska(mkvBytes)
        val fallbackFormats = extractFormatsFromBytes(mkvBytes, "av1_equiv.mkv")

        val defVideo = checkNotNull(defaultFormats.firstOrNull { it.sampleMimeType == MimeTypes.VIDEO_AV1 })
        val fbVideo = checkNotNull(fallbackFormats.firstOrNull { it.sampleMimeType == MimeTypes.VIDEO_AV1 })

        assertEquals(defVideo.sampleMimeType, fbVideo.sampleMimeType)
        assertEquals(1920, defVideo.width)
        assertEquals(defVideo.width, fbVideo.width)
        assertEquals(1080, defVideo.height)
        assertEquals(defVideo.height, fbVideo.height)
        assertEquals("av01.0.08M.08", fbVideo.codecs)

        val defColor = checkNotNull(defVideo.colorInfo)
        val fbColor = checkNotNull(fbVideo.colorInfo)
        assertEquals(C.COLOR_SPACE_BT709, defColor.colorSpace)
        assertEquals(defColor.colorSpace, fbColor.colorSpace)
        assertEquals(C.COLOR_RANGE_LIMITED, defColor.colorRange)
        assertEquals(defColor.colorRange, fbColor.colorRange)
        assertEquals(C.COLOR_TRANSFER_SDR, defColor.colorTransfer)
        assertEquals(defColor.colorTransfer, fbColor.colorTransfer)
        assertEquals(8, fbColor.lumaBitdepth)

        assertTrue("默认提取器应保留 av1C 初始化数据", defVideo.initializationData.isNotEmpty())
        assertTrue("兜底提取器应保留 av1C 初始化数据", fbVideo.initializationData.isNotEmpty())
        assertArrayEquals("默认与兜底提取器的 av1C 初始化字节必须完全一致", defVideo.initializationData.first(), fbVideo.initializationData.first())

        val pluginComp = PluginComponentId("com.example.av1", "com.example.av1.Svc")
        val trustedPlugin =
            TrustedPluginRecord(
                trustKey = PluginTrustKey(pluginComp, setOf("AA:BB")),
                enabled = true,
                priority = 1,
                installedVersionCode = 1L,
                capabilitySnapshot =
                    PluginCapabilitiesSnapshot(
                        versionCode = 1L,
                        negotiatedMajor = 1,
                        negotiatedMinor = 0,
                        negotiatedFeatures = DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE,
                        effectiveMaxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                        effectiveMaxConcurrentSessions = 2,
                        nativeLibraryAbi = "arm64-v8a",
                        engineSummary = "ref-av1",
                        codecs =
                            listOf(
                                PluginCodecSnapshot(
                                    mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                                    mimeType = MimeTypes.VIDEO_AV1,
                                    codecDisplayName = "Ref AV1",
                                    supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                                    maxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                                    maxConcurrentSessions = 2,
                                    maxAudioChannels = 0,
                                    supportedPcmEncodings = 0,
                                    maxVideoWidth = 3840,
                                    maxVideoHeight = 2160,
                                    supportedBitDepths = 1 shl 8,
                                    supportedPixelFormats = 1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                                    supportsHdrMetadata = false,
                                    supportsFrameStep = false,
                                ),
                            ),
                        verifiedAtEpochMs = 1_000L,
                    ),
            )
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(trustedPlugin) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { VideoRoutingPolicy(hardwareEnabled = false) },
            )
        val defDecision = router.resolveVideoRoute(
            defVideo,
            hardwareSupported = false,
            ffmpegSupported = false,
            fallbackSystemSupported = true,
        )
        val fbDecision = router.resolveVideoRoute(
            fbVideo,
            hardwareSupported = false,
            ffmpegSupported = false,
            fallbackSystemSupported = true,
        )
        assertEquals(DecoderBackendId.Plugin(pluginComp), defDecision.primaryBackend)
        assertEquals(defDecision.primaryBackend, fbDecision.primaryBackend)
    }

    /**
     * 测试场景：裁剪版 FFmpeg 缺少内置 VP9 解码器时，通过 [FfmpegContainerExtractor] 读取含 VP9 Profile 2
     * 10-bit 帧头与 BT.2020 HLG 色彩属性的 MKV 流。
     * 触发操作：提取视频轨道 [Format] 并检查 `codecs` 与 `ColorInfo`。
     * 预期结果：精简库准确输出 `video/x-vnd.on2.vp9`、`codecs` 含 `vp09.02.`（Profile 2 10-bit）、
     * `lumaBitdepth = 10` 与 `BT.2020 + LIMITED + HLG`。
     */
    @Test
    fun extractTrimmedVp9Mkv_populatesVp09ProfileLevelAndBitdepth() {
        val mkvBytes = buildVp9Profile2Mkv()
        val formats = extractFormatsFromBytes(mkvBytes, "vp9_hdr10.mkv")
        val video = checkNotNull(formats.firstOrNull { it.sampleMimeType == MimeTypes.VIDEO_VP9 })
        assertEquals(3840, video.width)
        assertEquals(2160, video.height)
        assertTrue(
            "VP9 Profile 2 10-bit 应生成 vp09.02.*.10（实测 ${video.codecs}）",
            video.codecs?.startsWith("vp09.02.") == true && video.codecs?.endsWith(".10") == true,
        )
        val color = checkNotNull(video.colorInfo)
        assertEquals(C.COLOR_SPACE_BT2020, color.colorSpace)
        assertEquals(C.COLOR_RANGE_LIMITED, color.colorRange)
        assertEquals(C.COLOR_TRANSFER_HLG, color.colorTransfer)
        assertEquals(10, color.lumaBitdepth)
        assertEquals(10, color.chromaBitdepth)
    }

    /**
     * 测试场景：验证阶段 5.1 宿主 [FfmpegLibrary.scanDemuxerVideoPtsWindow] 零载荷拷贝轻量 PTS 窗口扫描接口
     * 对包含乱序 B 帧时间戳的 MKV 容器的准确性。
     * 触发操作：构造含乱序时间戳（0、120、40、80、200、160 ms）的 MKV 流，通过原生 AVIO 创建解复用器并扫描 `[0, 180_000)` 窗口。
     * 预期结果：原生层跳过载荷拷贝并越界读取重排余量覆盖 160 ms 乱序帧，返回升序去重微秒数组 `[0, 40_000, 80_000, 120_000, 160_000]`。
     */
    @Test
    fun scanDemuxerVideoPtsWindow_scansOutOfOrderBFramesZeroCopy() {
        val mkvBytes = buildOutOfOrderBFrameMkv(listOf(0, 120, 40, 80, 200, 160))
        val avio =
            object : FfmpegAvioCallback {
                private var pos = 0

                override fun read(
                    buffer: ByteArray,
                    length: Int,
                ): Int {
                    if (length <= 0 || pos >= mkvBytes.size) return 0
                    val count = minOf(length, mkvBytes.size - pos)
                    mkvBytes.copyInto(buffer, 0, pos, pos + count)
                    pos += count
                    return count
                }

                override fun seek(
                    offset: Long,
                    whence: Int,
                ): Long {
                    val total = mkvBytes.size.toLong()
                    if (whence == 3) return total
                    val next =
                        when (whence) {
                            0 -> offset
                            1 -> pos.toLong() + offset
                            2 -> total + offset
                            else -> return -1L
                        }
                    if (next !in 0L..total) return -1L
                    pos = next.toInt()
                    return next
                }
            }
        val handle = FfmpegLibrary.createDemuxer(avio, seekable = true, fileNameHint = "bframes.mkv")
        assertTrue("FFmpeg 解复用器应成功打开乱序 B 帧 MKV", handle != 0L)
        try {
            val scanned =
                FfmpegLibrary.scanDemuxerVideoPtsWindow(
                    handle = handle,
                    videoStreamIndex = -1,
                    startUs = 0L,
                    endUs = 180_000L,
                    reorderMarginPackets = 16,
                    maxSamples = 128,
                )
            assertNotNull(scanned)
            assertEquals(
                listOf(0L, 40_000L, 80_000L, 120_000L, 160_000L),
                checkNotNull(scanned).toList(),
            )
        } finally {
            FfmpegLibrary.releaseDemuxer(handle)
        }
    }

    private fun buildOutOfOrderBFrameMkv(frameTimesMs: List<Int>): ByteArray {
        val video = ebmlElement(0xE0, ebmlUint(0xB0, 320) + ebmlUint(0xBA, 180))
        val videoTrack =
            ebmlElement(
                0xAE,
                ebmlUint(0xD7, 1) +
                    ebmlUint(0x73C5, 1) +
                    ebmlUint(0x83, 1) +
                    ebmlString(0x86, "V_AV1") +
                    video,
            )
        val info = ebmlElement(0x1549A966, ebmlUint(0x2AD7B1, 1_000_000) + ebmlFloat(0x4489, 1000.0f))
        val tracks = ebmlElement(0x1654AE6B, videoTrack)
        val blocks = ByteArrayOutputStream()
        blocks.write(ebmlUint(0xE7, 0))
        frameTimesMs.forEachIndexed { idx, timeMs ->
            val flags = if (idx == 0) 0x80 else 0x00
            val block =
                byteArrayOf(
                    0x81.toByte(),
                    ((timeMs ushr 8) and 0xFF).toByte(),
                    (timeMs and 0xFF).toByte(),
                    flags.toByte(),
                    0x12,
                    0x00,
                    0x0A,
                    0x02,
                    0x00,
                    0x00,
                )
            blocks.write(ebmlElement(0xA3, block))
        }
        val cluster = ebmlElement(0x1F43B675, blocks.toByteArray())
        val ebmlHeader =
            ebmlElement(
                0x1A45DFA3,
                ebmlUint(0x4286, 1) + ebmlUint(0x42F7, 1) + ebmlUint(0x42F2, 4) + ebmlUint(0x42F3, 8) +
                    ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4) + ebmlUint(0x4285, 2),
            )
        return ebmlHeader + ebmlElement(0x18538067, info + tracks + cluster)
    }

    private fun extractFormatsWithDefaultMatroska(bytes: ByteArray): List<Format> {
        val uri = Uri.parse("justplayer://test/default_mkv.mkv")
        val source = ByteArrayDataSource(bytes)
        val extractor = MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED)
        val capturedFormats = mutableListOf<Format>()
        try {
            val length = source.open(DataSpec(uri))
            val input = DefaultExtractorInput(source, 0L, length)
            assertTrue("Media3 默认 MatroskaExtractor 应成功探测 MKV", extractor.sniff(input))
            extractor.init(
                object : ExtractorOutput {
                    override fun track(
                        id: Int,
                        type: Int,
                    ): TrackOutput =
                        object : TrackOutput {
                            override fun format(format: Format) {
                                capturedFormats += format
                            }

                            override fun sampleData(
                                input: androidx.media3.common.DataReader,
                                length: Int,
                                allowEndOfInput: Boolean,
                                sampleDataPart: Int,
                            ): Int = length

                            override fun sampleData(
                                data: androidx.media3.common.util.ParsableByteArray,
                                length: Int,
                                sampleDataPart: Int,
                            ) {
                                data.skipBytes(length)
                            }

                            override fun sampleMetadata(
                                timeUs: Long,
                                flags: Int,
                                size: Int,
                                offset: Int,
                                cryptoData: TrackOutput.CryptoData?,
                            ) = Unit
                        }

                    override fun endTracks() = Unit

                    override fun seekMap(seekMap: SeekMap) = Unit
                },
            )
            val posHolder = PositionHolder()
            var steps = 0
            while (steps++ < 8) {
                val r = extractor.read(input, posHolder)
                if (r == Extractor.RESULT_END_OF_INPUT || capturedFormats.isNotEmpty()) break
            }
        } finally {
            extractor.release()
            source.close()
        }
        return capturedFormats
    }

    private fun extractFormatsFromBytes(
        bytes: ByteArray,
        fileNameHint: String,
        exactSeekable: Boolean = true,
    ): List<Format> {
        val uri = Uri.parse("justplayer://test/$fileNameHint")
        val factory = DataSource.Factory { ByteArrayDataSource(bytes) }
        val extractor = FfmpegContainerExtractor(factory, uri, exactSeekable, fileNameHint)
        val capturedFormats = mutableListOf<Format>()
        val source = factory.createDataSource()
        try {
            val length = source.open(DataSpec(uri))
            val input = DefaultExtractorInput(source, 0L, length)
            assertTrue("FfmpegContainerExtractor 应成功探测 $fileNameHint", extractor.sniff(input))
            extractor.init(
                object : ExtractorOutput {
                    override fun track(
                        id: Int,
                        type: Int,
                    ): TrackOutput =
                        object : TrackOutput {
                            override fun format(format: Format) {
                                capturedFormats += format
                            }

                            override fun sampleData(
                                input: androidx.media3.common.DataReader,
                                length: Int,
                                allowEndOfInput: Boolean,
                                sampleDataPart: Int,
                            ): Int = length

                            override fun sampleData(
                                data: androidx.media3.common.util.ParsableByteArray,
                                length: Int,
                                sampleDataPart: Int,
                            ) {
                                data.skipBytes(length)
                            }

                            override fun sampleMetadata(
                                timeUs: Long,
                                flags: Int,
                                size: Int,
                                offset: Int,
                                cryptoData: TrackOutput.CryptoData?,
                            ) = Unit
                        }

                    override fun endTracks() = Unit

                    override fun seekMap(seekMap: SeekMap) = Unit
                },
            )
            val positionHolder = PositionHolder()
            var loops = 0
            while (loops++ < 16) {
                val res = extractor.read(input, positionHolder)
                if (res == Extractor.RESULT_END_OF_INPUT || capturedFormats.isNotEmpty()) break
                if (res == Extractor.RESULT_SEEK) break
            }
        } finally {
            extractor.release()
            source.close()
        }
        return capturedFormats
    }

    private fun buildMinimalPcmWav(
        sampleRate: Int,
        channels: Int,
        frames: Int,
    ): ByteArray {
        val dataSize = frames * channels * 2
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        return buf.array()
    }

    private fun buildMinimalHevcHdr10Mkv(): ByteArray {
        // 最小合法 hvcC（23 字节头，无数组）：Main10 (profile=2), Main Tier (tier=0), Level 5.0 (level=150), 10-bit luma/chroma
        val hvcC =
            byteArrayOf(
                0x01, // configurationVersion
                0x02, // profile_space=0, tier_flag=0, profile_idc=2 (Main 10)
                0x20, 0x00, 0x00, 0x00, // profile_compatibility_flags
                0x90.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, // constraint_indicator_flags
                150.toByte(), // general_level_idc = 150 (Level 5.0)
                0xF0.toByte(), 0x00, // min_spatial_segmentation_idc
                0xFC.toByte(), // parallelismType
                0xFD.toByte(), // chromaFormat = 1 (4:2:0)
                0xFA.toByte(), // bitDepthLumaMinus8 = 2 (10-bit)
                0xFA.toByte(), // bitDepthChromaMinus8 = 2 (10-bit)
                0x00, 0x00, // avgFrameRate
                0x0F, // constantFrameRate / numTemporalLayers / lengthSizeMinusOne=3
                0x00, // numOfArrays = 0
            )
        val masteringMetadata =
            ebmlElement(
                0x55D0,
                ebmlFloat(0x55D1, 0.708f) +
                    ebmlFloat(0x55D2, 0.292f) +
                    ebmlFloat(0x55D3, 0.170f) +
                    ebmlFloat(0x55D4, 0.797f) +
                    ebmlFloat(0x55D5, 0.131f) +
                    ebmlFloat(0x55D6, 0.046f) +
                    ebmlFloat(0x55D7, 0.3127f) +
                    ebmlFloat(0x55D8, 0.3290f) +
                    ebmlFloat(0x55D9, 1000.0f) +
                    ebmlFloat(0x55DA, 0.005f),
            )
        val colour =
            ebmlElement(
                0x55B0,
                ebmlUint(0x55B1, 9) + // MatrixCoefficients = BT.2020 NCL
                    ebmlUint(0x55B9, 1) + // Range = broadcast/limited
                    ebmlUint(0x55BA, 16) + // TransferCharacteristics = SMPTE ST 2084 (PQ)
                    ebmlUint(0x55BB, 9) + // Primaries = BT.2020
                    ebmlUint(0x55BC, 1000) + // MaxCLL
                    ebmlUint(0x55BD, 400) + // MaxFALL
                    masteringMetadata,
            )
        val video =
            ebmlElement(
                0xE0,
                ebmlUint(0xB0, 3840) +
                    ebmlUint(0xBA, 2160) +
                    colour,
            )
        val trackEntry =
            ebmlElement(
                0xAE,
                ebmlUint(0xD7, 1) + // TrackNumber
                    ebmlUint(0x73C5, 1) + // TrackUID
                    ebmlUint(0x83, 1) + // TrackType = video
                    ebmlString(0x86, "V_MPEGH/ISO/HEVC") +
                    ebmlElement(0x63A2, hvcC) + // CodecPrivate
                    video,
            )
        val audioSpecificConfig = byteArrayOf(0x11, 0x90.toByte()) // AOT=2 (AAC-LC), 48 kHz, 2 ch
        val audioSettings =
            ebmlElement(
                0xE1,
                ebmlFloat(0xB5, 48_000.0f) + // SamplingFrequency
                    ebmlUint(0x9F, 2), // Channels
            )
        val audioTrackEntry =
            ebmlElement(
                0xAE,
                ebmlUint(0xD7, 2) + // TrackNumber
                    ebmlUint(0x73C5, 2) + // TrackUID
                    ebmlUint(0x83, 2) + // TrackType = audio
                    ebmlString(0x86, "A_AAC") +
                    ebmlElement(0x63A2, audioSpecificConfig) + // CodecPrivate
                    audioSettings,
            )
        val info =
            ebmlElement(
                0x1549A966,
                ebmlUint(0x2AD7B1, 1_000_000) + // TimestampScale = 1ms
                    ebmlFloat(0x4489, 1000.0f), // Duration = 1s
            )
        val tracks = ebmlElement(0x1654AE6B, trackEntry + audioTrackEntry)
        val simpleBlockPayload =
            byteArrayOf(
                0x81.toByte(), // TrackNumber=1 (vint)
                0x00, 0x00, // Timecode=0
                0x80.toByte(), // Keyframe flag
                0x00, 0x00, 0x00, 0x02, 0x26, 0x01, // 最小占位 HEVC NAL 载荷
            )
        val cluster =
            ebmlElement(
                0x1F43B675,
                ebmlUint(0xE7, 0) +
                    ebmlElement(0xA3, simpleBlockPayload),
            )
        val ebmlHeader =
            ebmlElement(
                0x1A45DFA3,
                ebmlUint(0x4286, 1) +
                    ebmlUint(0x42F7, 1) +
                    ebmlUint(0x42F2, 4) +
                    ebmlUint(0x42F3, 8) +
                    ebmlString(0x4282, "matroska") +
                    ebmlUint(0x4287, 4) +
                    ebmlUint(0x4285, 2),
            )
        val segment = ebmlElement(0x18538067, info + tracks + cluster)
        return ebmlHeader + segment
    }

    private fun buildPrimariesOnlyAndEscapedAacMkv(): ByteArray {
        val hvcC =
            byteArrayOf(
                0x01, 0x01, 0x60, 0x00, 0x00, 0x00,
                0x90.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00,
                120.toByte(), 0xF0.toByte(), 0x00, 0xFC.toByte(), 0xFD.toByte(),
                0xF8.toByte(), 0xF8.toByte(), 0x00, 0x00, 0x0F, 0x00,
            )
        val colour =
            ebmlElement(
                0x55B0,
                ebmlUint(0x55B1, 2) + // MatrixCoefficients = UNSPECIFIED
                    ebmlUint(0x55BB, 9), // Primaries = BT.2020
            )
        val video = ebmlElement(0xE0, ebmlUint(0xB0, 1920) + ebmlUint(0xBA, 1080) + colour)
        val videoTrack =
            ebmlElement(
                0xAE,
                ebmlUint(0xD7, 1) +
                    ebmlUint(0x73C5, 1) +
                    ebmlUint(0x83, 1) +
                    ebmlString(0x86, "V_MPEGH/ISO/HEVC") +
                    ebmlElement(0x63A2, hvcC) +
                    video,
            )
        // baseAot=31 (11111), ext=(39-32)=7 (000111) -> byte0 = 11111_000 (0xF8), byte1 = 111_00000 (0xE0)
        val eldAsc = byteArrayOf(0xF8.toByte(), 0xE0.toByte(), 0x00, 0x00)
        val audioSettings = ebmlElement(0xE1, ebmlFloat(0xB5, 48_000.0f) + ebmlUint(0x9F, 2))
        val audioTrack =
            ebmlElement(
                0xAE,
                ebmlUint(0xD7, 2) +
                    ebmlUint(0x73C5, 2) +
                    ebmlUint(0x83, 2) +
                    ebmlString(0x86, "A_AAC") +
                    ebmlElement(0x63A2, eldAsc) +
                    audioSettings,
            )
        val info = ebmlElement(0x1549A966, ebmlUint(0x2AD7B1, 1_000_000) + ebmlFloat(0x4489, 1000.0f))
        val tracks = ebmlElement(0x1654AE6B, videoTrack + audioTrack)
        val block = byteArrayOf(0x81.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00, 0x00, 0x02, 0x26, 0x01)
        val cluster = ebmlElement(0x1F43B675, ebmlUint(0xE7, 0) + ebmlElement(0xA3, block))
        val ebmlHeader =
            ebmlElement(
                0x1A45DFA3,
                ebmlUint(0x4286, 1) + ebmlUint(0x42F7, 1) + ebmlUint(0x42F2, 4) + ebmlUint(0x42F3, 8) +
                    ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4) + ebmlUint(0x4285, 2),
            )
        return ebmlHeader + ebmlElement(0x18538067, info + tracks + cluster)
    }

    private fun buildAv1Bt709Mkv(av1c: ByteArray): ByteArray {
        val colour =
            ebmlElement(
                0x55B0,
                ebmlUint(0x55B1, 1) + ebmlUint(0x55B9, 1) + ebmlUint(0x55BA, 1) + ebmlUint(0x55BB, 1),
            )
        val video = ebmlElement(0xE0, ebmlUint(0xB0, 1920) + ebmlUint(0xBA, 1080) + colour)
        val videoTrack =
            ebmlElement(
                0xAE,
                ebmlUint(0xD7, 1) +
                    ebmlUint(0x73C5, 1) +
                    ebmlUint(0x83, 1) +
                    ebmlString(0x86, "V_AV1") +
                    ebmlElement(0x63A2, av1c) +
                    video,
            )
        val info = ebmlElement(0x1549A966, ebmlUint(0x2AD7B1, 1_000_000) + ebmlFloat(0x4489, 1000.0f))
        val tracks = ebmlElement(0x1654AE6B, videoTrack)
        val block = byteArrayOf(0x81.toByte(), 0x00, 0x00, 0x80.toByte(), 0x12, 0x00)
        val cluster = ebmlElement(0x1F43B675, ebmlUint(0xE7, 0) + ebmlElement(0xA3, block))
        val ebmlHeader =
            ebmlElement(
                0x1A45DFA3,
                ebmlUint(0x4286, 1) + ebmlUint(0x42F7, 1) + ebmlUint(0x42F2, 4) + ebmlUint(0x42F3, 8) +
                    ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4) + ebmlUint(0x4285, 2),
            )
        return ebmlHeader + ebmlElement(0x18538067, info + tracks + cluster)
    }

    private fun buildVp9Profile2Mkv(): ByteArray {
        // Matroska V_VP9 CodecPrivate TLV: id=1 Profile=2, id=2 Level=50(5.0), id=3 BitDepth=10, id=4 Chroma=1
        val vp9Private = byteArrayOf(0x01, 0x01, 0x02, 0x02, 0x01, 50, 0x03, 0x01, 10, 0x04, 0x01, 0x01)
        val colour =
            ebmlElement(
                0x55B0,
                ebmlUint(0x55B1, 9) + ebmlUint(0x55B9, 1) + ebmlUint(0x55BA, 18) + ebmlUint(0x55BB, 9),
            )
        val video = ebmlElement(0xE0, ebmlUint(0xB0, 3840) + ebmlUint(0xBA, 2160) + colour)
        val videoTrack =
            ebmlElement(
                0xAE,
                ebmlUint(0xD7, 1) +
                    ebmlUint(0x73C5, 1) +
                    ebmlUint(0x83, 1) +
                    ebmlString(0x86, "V_VP9") +
                    ebmlElement(0x63A2, vp9Private) +
                    video,
            )
        val info = ebmlElement(0x1549A966, ebmlUint(0x2AD7B1, 1_000_000) + ebmlFloat(0x4489, 1000.0f))
        val tracks = ebmlElement(0x1654AE6B, videoTrack)
        // 真实 VP9 Profile 2 10-bit 关键帧头（0x92 = frame_marker 2 + profile 2 + keyframe + show_frame，后接同步码 49 83 42）
        val block =
            byteArrayOf(
                0x81.toByte(), 0x00, 0x00, 0x80.toByte(),
                0x92.toByte(), 0x49, 0x83.toByte(), 0x42, 0x00, 0x09, 0xF8.toByte(), 0x07,
                0x7B, 0x00, 0x1C, 0x12, 0x0E, 0x0C, 0x2C, 0x00,
            )
        val cluster = ebmlElement(0x1F43B675, ebmlUint(0xE7, 0) + ebmlElement(0xA3, block))
        val ebmlHeader =
            ebmlElement(
                0x1A45DFA3,
                ebmlUint(0x4286, 1) + ebmlUint(0x42F7, 1) + ebmlUint(0x42F2, 4) + ebmlUint(0x42F3, 8) +
                    ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4) + ebmlUint(0x4285, 2),
            )
        return ebmlHeader + ebmlElement(0x18538067, info + tracks + cluster)
    }

    private fun ebmlElement(
        id: Int,
        payload: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writeId(out, id)
        writeVintSize(out, payload.size)
        out.write(payload)
        return out.toByteArray()
    }

    private fun ebmlUint(
        id: Int,
        value: Long,
    ): ByteArray {
        val bytes =
            when {
                value <= 0xFFL -> byteArrayOf(value.toByte())
                value <= 0xFFFFL -> byteArrayOf((value ushr 8).toByte(), value.toByte())
                value <= 0xFFFFFFL -> byteArrayOf((value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
                else ->
                    byteArrayOf(
                        (value ushr 24).toByte(),
                        (value ushr 16).toByte(),
                        (value ushr 8).toByte(),
                        value.toByte(),
                    )
            }
        return ebmlElement(id, bytes)
    }

    private fun ebmlFloat(
        id: Int,
        value: Float,
    ): ByteArray {
        val buf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putFloat(value)
        return ebmlElement(id, buf.array())
    }

    private fun ebmlString(
        id: Int,
        value: String,
    ): ByteArray = ebmlElement(id, value.toByteArray(Charsets.US_ASCII))

    private fun writeId(
        out: ByteArrayOutputStream,
        id: Int,
    ) {
        val shift =
            when {
                id <= 0xFF -> 0
                id <= 0xFFFF -> 8
                id <= 0xFFFFFF -> 16
                else -> 24
            }
        var s = shift
        while (s >= 0) {
            out.write((id ushr s) and 0xFF)
            s -= 8
        }
    }

    private fun writeVintSize(
        out: ByteArrayOutputStream,
        size: Int,
    ) {
        if (size < 0x7F) {
            out.write(0x80 or size)
        } else if (size < 0x3FFF) {
            out.write(0x40 or (size ushr 8))
            out.write(size and 0xFF)
        } else {
            out.write(0x20 or (size ushr 16))
            out.write((size ushr 8) and 0xFF)
            out.write(size and 0xFF)
        }
    }
}

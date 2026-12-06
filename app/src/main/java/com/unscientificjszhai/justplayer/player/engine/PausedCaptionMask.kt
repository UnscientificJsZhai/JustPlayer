package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceControl
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCUtil
import java.io.File
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val MIN_VISIBLE_ALPHA = 3
private const val CAPTION_BACKING_LAYER = -2
private const val IMAGE_DURATION_MARGIN_SECONDS = 3L
private const val MICROS_PER_SECOND = 1_000_000L
private const val MICROS_PER_MILLISECOND = 1_000L
private const val PREFERRED_SUBTITLE_PRIORITY = 4
private const val LOSSLESS_PNG_QUALITY = 100

/** 使用 VLC 的字幕解码、样式及附件，在一黑一白的静止画面上还原原始字幕透明度。 */
internal object PausedCaptionMask {
    /**
     * 原生字幕采样表面的尺寸和父层。
     *
     * @property parent 容纳不可见采样表面的原生视频层。
     * @property width 采样表面宽度，单位像素。
     * @property height 采样表面高度，单位像素。
     */
    data class Target(
        val parent: SurfaceControl,
        val width: Int,
        val height: Int,
    )

    /**
     * 一次原生字幕采样的来源、轨道和时钟。
     *
     * @property uri 外挂字幕地址或含内置字幕轨的原容器地址。
     * @property trackId 原来源中的轨道标识，空值选择临时单轨字幕的首轨。
     * @property embedded 是否从原容器读取字幕。
     * @property timeUs 计入用户字幕延迟后的渲染时间，单位微秒。
     * @property expectCue 已知此时有有效对白，等待绘出非底色像素或耗尽轮询。
     */
    data class Request(
        val uri: Uri,
        val trackId: String?,
        val embedded: Boolean,
        val timeUs: Long,
        val expectCue: Boolean = false,
    )

    /**
     * 从相同时间、选择及视频比例下的黑白两次原生合成结果还原字幕图层。
     *
     * @param context 存放临时图像的应用上下文。
     * @param vlc 当前媒体的 VLC 实例，包含用户选择的字体、字号与描边设置。
     * @param instanceOptions 当前原生实例的渲染与字幕样式选项。
     * @param target 采样表面的父层和渲染尺寸。
     * @param request 要采样的来源、轨道和时间。
     * @return 带透明度的原生字幕图；未能渲染或没有字幕时为空。
     */
    suspend fun capture(
        context: Context,
        vlc: LibVLC,
        instanceOptions: List<String>,
        target: Target,
        request: Request,
    ): Bitmap? =
        coroutineScope {
            val width = target.width
            val height = target.height
            val expectCue = request.expectCue
            if (request.timeUs < 0 || width <= 0 || height <= 0) return@coroutineScope null

            // 两个 GLES 输出独立建立缓冲队列。若一路未提交图像，仅重新创建该路及它的输入。
            suspend fun read(
                color: Int,
                requireCue: Boolean = expectCue,
            ): IntArray? {
                val pass = request.copy(expectCue = requireCue)
                return readBackground(context, vlc, instanceOptions, target, pass, color)
                    ?: readBackground(context, vlc, instanceOptions, target, pass, color)
            }

            val initialPair =
                coroutineScope {
                    val light = async { read(Color.WHITE, expectCue) }
                    val dark = read(Color.BLACK, expectCue)
                    light.await() to dark
                }
            var white = initialPair.first ?: return@coroutineScope null
            var black = initialPair.second ?: return@coroutineScope null

            suspend fun hasDrawnPixels(
                pixels: IntArray,
                background: Int,
            ): Boolean = withContext(Dispatchers.Default) { pixels.any { it != background } }

            val whiteHasPixels = hasDrawnPixels(white, Color.WHITE)
            val blackHasPixels = hasDrawnPixels(black, Color.BLACK)
            if (whiteHasPixels != blackHasPixels) {
                if (!whiteHasPixels) {
                    read(Color.WHITE, requireCue = true)?.let {
                        white = it
                    }
                } else {
                    read(Color.BLACK, requireCue = true)?.let {
                        black = it
                    }
                }
            } else if (expectCue && !whiteHasPixels) {
                val retryPair =
                    coroutineScope {
                        val light = async { read(Color.WHITE, requireCue = true) }
                        val dark = read(Color.BLACK, requireCue = true)
                        light.await() to dark
                    }
                val retryWhite = retryPair.first
                val retryBlack = retryPair.second
                if (retryWhite != null && retryBlack != null) {
                    white = retryWhite
                    black = retryBlack
                }
            }

            withContext(Dispatchers.Default) { mergeSamples(black, white, target) }
        }

    private suspend fun readBackground(
        context: Context,
        vlc: LibVLC,
        instanceOptions: List<String>,
        target: Target,
        request: Request,
        color: Int,
    ): IntArray? {
        val uri = request.uri
        val embedded = request.embedded
        val width = target.width
        val height = target.height
        // 两个原生读取器各持一份独立授权和读取位置；fd:// 由 VLC 直接复制描述符。
        var local: ParcelFileDescriptor? = null
        try {
            if (uri.scheme == "content") {
                withContext(Dispatchers.IO) { local = context.contentResolver.openFileDescriptor(uri, "r") }
                if (local == null) return null
            }
            val source = local?.let { "fd://${it.fd}".toUri() } ?: uri
            var photo: File? = null
            try {
                if (!embedded) {
                    withContext(Dispatchers.IO) {
                        File.createTempFile("paused-subtitle-", ".png", context.cacheDir).also {
                            photo = it
                            writeBackground(it, width, height, color)
                        }
                    }
                }
                // adjust 只改变视频，在 VLC 合成字幕之前把输入变为已知底色。
                // VLC 在每个播放器安装独立的滤镜链，避免更改正在播放的主实例。
                val sampler =
                    if (embedded) {
                        val brightness = if (color == Color.WHITE) 2 else 0
                        val options = ArrayList(instanceOptions.filterNot { it.startsWith("--vout=") })
                        options.add("--vout=gles2,android_display")
                        options.add("--video-filter=adjust{contrast=0,saturation=0,brightness=$brightness}")
                        LibVLC(context, options)
                    } else {
                        null
                    }
                return sample(
                    target = target,
                    vlc = sampler ?: vlc,
                    ownedSampler = sampler,
                    request = request.copy(uri = source),
                    photo = photo,
                    background = color,
                )
            } finally {
                photo?.let { withContext(NonCancellable + Dispatchers.IO) { it.delete() } }
            }
        } finally {
            local?.close()
        }
    }

    private fun mergeSamples(
        black: IntArray,
        white: IntArray,
        target: Target,
    ): Bitmap? {
        val opaque = UByte.MAX_VALUE.toInt()
        var visible = false
        for (i in black.indices) {
            val dark = black[i]
            val bright = white[i]
            val delta =
                Color.red(bright) - Color.red(dark) + Color.green(bright) - Color.green(dark) +
                    Color.blue(bright) - Color.blue(dark)
            val alpha = (opaque - (delta / 3.0).roundToInt()).coerceIn(0, opaque)
            if (alpha <= MIN_VISIBLE_ALPHA) {
                black[i] = 0
            } else {
                visible = true
                black[i] =
                    Color.argb(
                        alpha,
                        (Color.red(dark) * opaque / alpha).coerceAtMost(opaque),
                        (Color.green(dark) * opaque / alpha).coerceAtMost(opaque),
                        (Color.blue(dark) * opaque / alpha).coerceAtMost(opaque),
                    )
            }
        }
        return if (visible) Bitmap.createBitmap(black, target.width, target.height, Bitmap.Config.ARGB_8888) else null
    }

    private fun writeBackground(
        photo: File,
        width: Int,
        height: Int,
        background: Int,
    ) {
        val thumbWidth = if (width > height) 256 else (256.0 * width / height).roundToInt().coerceAtLeast(1)
        val thumbHeight = if (height > width) 256 else (256.0 * height / width).roundToInt().coerceAtLeast(1)
        val tile = createBitmap(thumbWidth, thumbHeight)
        try {
            tile.eraseColor(background)
            photo.outputStream().use { tile.compress(Bitmap.CompressFormat.PNG, LOSSLESS_PNG_QUALITY, it) }
        } finally {
            tile.recycle()
        }
    }

    private suspend fun sample(
        target: Target,
        vlc: LibVLC,
        ownedSampler: LibVLC?,
        request: Request,
        photo: File?,
        background: Int,
    ): IntArray? {
        val (parent, width, height) = target
        val uri = request.uri
        val timeUs = request.timeUs
        val trackId = request.trackId
        val backing =
            SurfaceControl
                .Builder()
                .setName(
                    "JustPlayer 字幕渲染",
                ).setParent(parent)
                .setBufferSize(width, height)
                .setFormat(PixelFormat.RGBX_8888)
                .build()
        SurfaceControl.Transaction().use { it.setLayer(backing, CAPTION_BACKING_LAYER).setVisibility(backing, true).apply() }
        val surface = Surface(backing)
        val session = MediaPlayer(vlc)
        try {
            val mrl = VLCUtil.encodeVLCUri(uri)
            val embedded = photo == null
            val prefix = vlcSourcePrefix(mrl) + "/"
            val id = if (embedded) trackId else trackId?.let { prefix + it.substringAfter('/') }

            fun selected(): Boolean {
                val actual = session.getSelectedTrack(IMedia.Track.Type.Text)?.id ?: return false
                return if (id == null) actual.startsWith(prefix) else actual == id
            }
            // 容器从目标前短暂预滚；原生播放器时钟以 start-time 为零点。
            val startUs = if (embedded) (timeUs - 750_000L).coerceAtLeast(0) else timeUs
            val media = Media(vlc, photo?.let(Uri::fromFile) ?: uri)
            try {
                if (embedded) {
                    media.setHWDecoderEnabled(false, false)
                    media.addOption(":video-track=0")
                    media.addOption(":network-caching=0")
                } else {
                    media.addOption(":image-duration=${timeUs / MICROS_PER_SECOND + IMAGE_DURATION_MARGIN_SECONDS}")
                    media.addOption(":image-fps=1000/1")
                    media.addOption(":start-paused")
                    media.addSlave(IMedia.Slave(IMedia.Slave.Type.Subtitle, PREFERRED_SUBTITLE_PRIORITY, mrl))
                }
                media.addOption(":clock-master=input")
                media.addOption(":start-time=${startUs / MICROS_PER_SECOND.toDouble()}")
                media.addOption(":no-audio")
                media.addOption(":no-sub-autodetect-file")
                if (id != null) media.addOption(":sub-track-id=$id")
                session.media = media
            } finally {
                media.release()
            }
            session.vlcVout.setVideoSurface(surface, null)
            session.vlcVout.attachViews()
            session.vlcVout.setWindowSize(width, height)
            session.play()
            return withTimeoutOrNull(5.seconds) {
                if (embedded) {
                    // 在主输入上完成解码与字幕预滚后冻结，不在暂停时对容器再次 seek。
                    while (session.time * MICROS_PER_MILLISECOND < timeUs - startUs || !selected()) {
                        delay(4.milliseconds)
                    }
                    session.pause()
                }
                while (session.playerState != IMedia.State.Paused || !selected()) {
                    delay(20.milliseconds)
                }
                // 两个输出就绪的时刻可能不同。轨道就绪后都精确定位到同一帧的时间原点。
                if (!embedded) session.setTime(0, false)
                // 首次 Paused 与选轨会早于 GLES 对同一暂停时间的字幕合成。等待原生渲染队列提交后读回。
                delay(350.milliseconds)
                readPixels(surface, target, background, embedded, request.expectCue) {
                    session.setTime(0L, false)
                }
            }
        } finally {
            NativeReleaseQuarantine.stopAndRetireOffscreen(session, ownedSampler) {
                surface.release()
                SurfaceControl.Transaction().use { it.reparent(backing, null).apply() }
                backing.release()
            }
        }
    }

    private suspend fun readPixels(
        surface: Surface,
        target: Target,
        background: Int,
        embedded: Boolean,
        expectCue: Boolean,
        seekStillFrame: () -> Unit,
    ): IntArray? {
        val width = target.width
        val height = target.height
        val bmp = createBitmap(width, height)
        var pendingCopy: CompletableDeferred<Int>? = null
        return try {
            val handler = Handler(Looper.getMainLooper())
            var code = PixelCopy.ERROR_SOURCE_NO_DATA
            var uniformCount = 0
            val pixels = IntArray(width * height)
            // 外挂字幕 slave 会在视频已暂停并提交底色后才送达 SPU。保持目标时钟不动，
            // 给 VLC 多次暂停重绘的机会；内置轨随原容器完成了预滚。
            val attempts = if (embedded) 14 else 22
            val emptyLimit = if (expectCue) attempts else 6
            repeat(attempts) { pass ->
                val copy = CompletableDeferred<Int>()
                PixelCopy.request(surface, bmp, { copy.complete(it) }, handler)
                pendingCopy = copy
                code = copy.await()
                pendingCopy = null
                if (code == PixelCopy.SUCCESS) {
                    val hasCaption =
                        withContext(Dispatchers.Default) {
                            bmp.getPixels(pixels, 0, width, 0, 0, width, height)
                            pixels.any { it != background }
                        }
                    if (!hasCaption) uniformCount++
                    if (hasCaption || uniformCount >= emptyLimit || pass == attempts - 1) {
                        return pixels
                    }
                    if (!embedded && pass == 2) {
                        seekStillFrame()
                    }
                } else if (!embedded && pass == 2 && code == PixelCopy.ERROR_SOURCE_NO_DATA) {
                    // start-time 是此媒体的时间原点。要求再呈现原点，不推进字幕。
                    seekStillFrame()
                }
                delay(80.milliseconds)
            }
            RedactingLogger.w("FrameStep", "暂停字幕缓冲读取失败，PixelCopy=$code")
            null
        } finally {
            // PixelCopy 没有取消入口。超时后仍需等原生回调交还位图再回收。
            pendingCopy?.let { copy -> withContext(NonCancellable) { copy.await() } }
            bmp.recycle()
        }
    }
}

package com.unscientificjszhai.justplayer.player.ffmpeg

import android.content.Context
import android.graphics.Bitmap
import android.graphics.fonts.SystemFonts
import android.system.ErrnoException
import android.system.Os
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import java.io.File
import java.io.IOException

private const val TAG = "LibassBridge"

/**
 * 描述供原生 `libass` 引擎使用的精选系统字体目录及默认回退字体配置。
 *
 * @property fontsDir 仅含核心西文与中日韩系统字体符号链接的缓存目录路径，不可用时为空。
 * @property defaultFontPath 缺省字体文件绝对路径，优先指向覆盖 CJK 字形的系统无衬线字体。
 * @property defaultFamily 默认字体族名称。
 */
internal data class LibassSystemFontConfig(
    val fontsDir: String?,
    val defaultFontPath: String?,
    val defaultFamily: String,
)

/**
 * 封装原生 `libass` 字幕渲染引擎的 JNI 桥接与系统字体回退目录初始化。
 *
 * 复用 [FfmpegLibrary] 的动态库加载结果，在纯 JVM 单元测试环境下安全降级为不可用状态。
 */
@Suppress("TooManyFunctions") // 原生 libass JNI 桥接集中声明会话、字体、轨道与逐帧渲染方法。
object LibassBridge {
    /** 画面与上一次渲染结果一致，调用方可跳过 Surface 锁画布提交。 */
    const val RENDER_UNCHANGED = 0

    /** 当前时刻无可见字幕图像，调用方应清空或隐藏字幕层。 */
    const val RENDER_EMPTY = 1

    /** 当前时刻已在目标位图上完成预乘 RGBA 合成，并写入有效像素边界。 */
    const val RENDER_DRAWN = 2

    private val systemFontLock = Any()

    @Volatile
    private var cachedSystemFonts: LibassSystemFontConfig? = null

    /**
     * 判断当前进程是否已成功加载原生 `libass` 渲染引擎。
     *
     * @return 原生动态库与 JNI 桥接均可用时返回真。
     */
    fun isAvailable(): Boolean = FfmpegLibrary.isAvailable()

    /**
     * 读取当前打包的 `libass` 库版本号整型值（十六进制格式 `0xMMmmpp00`）。
     *
     * @return `ass_library_version()` 返回值；原生库不可用时返回 `0`。
     */
    fun version(): Int = if (isAvailable()) nativeGetVersion() else 0

    /**
     * 为原生 `libass` 准备系统字体符号链接目录与默认 CJK 回退字体路径（进程内懒加载一次）。
     *
     * 避免扫描整个 `/system/fonts` 中数百个表情与冷门脚本字体造成的初始化卡顿，
     * 仅对核心西文 Sans/Serif/Mono 及中日韩字体建立符号链接，并优先将 CJK 无衬线字体设为默认回退字体。
     *
     * @param context 应用上下文，用于在缓存目录下创建符号链接目录；为空时仅尝试直接扫描 `/system/fonts`。
     * @return 解析得到的系统字体配置。
     */
    internal fun prepareSystemFonts(context: Context?): LibassSystemFontConfig {
        cachedSystemFonts?.let { return it }
        synchronized(systemFontLock) {
            cachedSystemFonts?.let { return it }
            return buildSystemFontConfig(context).also { cachedSystemFonts = it }
        }
    }

    /**
     * 创建一个独立的原生 `libass` 渲染会话，默认开启脚本内 `[Fonts]` 自动提取。
     *
     * @param systemFonts 系统字体目录与默认回退字体配置。
     * @return 原生会话句柄；原生库不可用或创建失败时返回 `0L`。
     */
    internal fun createSession(systemFonts: LibassSystemFontConfig): Long {
        if (!isAvailable()) return 0L
        return nativeCreateSession(
            fontsDir = systemFonts.fontsDir,
            defaultFontPath = systemFonts.defaultFontPath,
            defaultFamily = systemFonts.defaultFamily,
        )
    }

    /**
     * 释放原生 `libass` 会话及其占用的轨道、字体与渲染器资源。
     *
     * @param handle 原生会话句柄。
     */
    internal fun releaseSession(handle: Long) {
        if (handle != 0L && isAvailable()) {
            nativeReleaseSession(handle)
        }
    }

    /**
     * 清空会话中通过 [addFont] 注入的全部内存字体，并刷新字体选择器缓存。
     *
     * @param handle 原生会话句柄。
     */
    internal fun clearFonts(handle: Long) {
        if (handle != 0L && isAvailable()) {
            nativeClearFonts(handle)
        }
    }

    /**
     * 向 `libass` 会话注册一份内存字体附件（通常来自 MKV `Attachments`）。
     *
     * 批量调用后应调用 [refreshFonts] 立即重建字体选择器缓存。
     *
     * @param handle 原生会话句柄。
     * @param name 字体文件名或标识名称。
     * @param data 原始字体二进制字节（TTF/OTF/TTC/WOFF）。
     */
    internal fun addFont(
        handle: Long,
        name: String,
        data: ByteArray,
    ) {
        if (handle != 0L && data.isNotEmpty() && isAvailable()) {
            nativeAddFont(handle, name, data)
        }
    }

    /**
     * 在批量注入内封字体后刷新 `libass` 字体选择器，使新字体立即生效。
     *
     * @param handle 原生会话句柄。
     */
    internal fun refreshFonts(handle: Long) {
        if (handle != 0L && isAvailable()) {
            nativeRefreshFonts(handle)
        }
    }

    /**
     * 将完整 UTF-8 ASS/SSA 脚本文本加载到会话当前轨道。
     *
     * @param handle 原生会话句柄。
     * @param scriptUtf8 完整脚本字节数组。
     * @return 加载成功时返回真。
     */
    internal fun loadScript(
        handle: Long,
        scriptUtf8: ByteArray,
    ): Boolean = handle != 0L && scriptUtf8.isNotEmpty() && isAvailable() && nativeLoadScript(handle, scriptUtf8)

    /**
     * 使用容器头 `CodecPrivate` 初始化一条流式 ASS/SSA 轨道。
     *
     * @param handle 原生会话句柄。
     * @param codecPrivateUtf8 脚本头 UTF-8 字节数组。
     * @return 初始化成功时返回真。
     */
    internal fun initStreamTrack(
        handle: Long,
        codecPrivateUtf8: ByteArray,
    ): Boolean = handle != 0L && isAvailable() && nativeInitStreamTrack(handle, codecPrivateUtf8)

    /**
     * 向流式轨道推送一条 Matroska 原始 9 字段 ASS 对白块（`ReadOrder,Layer,Style,...`）。
     *
     * @param handle 原生会话句柄。
     * @param chunkUtf8 原始对白块 UTF-8 字节数组。
     * @param startMs 对白开始时间，单位毫秒。
     * @param durationMs 对白持续时间，单位毫秒。
     */
    internal fun processChunk(
        handle: Long,
        chunkUtf8: ByteArray,
        startMs: Long,
        durationMs: Long,
    ) {
        if (handle != 0L && chunkUtf8.isNotEmpty() && isAvailable()) {
            nativeProcessChunk(handle, chunkUtf8, startMs, durationMs)
        }
    }

    /**
     * 批量向流式轨道推送多条打包好的 9 字段 Matroska ASS 对白块，减少高频 JNI 跨界与锁竞争。
     *
     * @param handle 原生会话句柄。
     * @param utf8Bytes 所有对白块紧凑拼接后的 UTF-8 字节数组。
     * @param offsetsAndLengths 成对记录每条对白块 `[offset, length]` 的数组。
     * @param startAndDurationsMs 成对记录每条对白块 `[startMs, durationMs]` 的数组。
     * @param count 本批有效对白块条数。
     */
    internal fun processChunksBatch(
        handle: Long,
        utf8Bytes: ByteArray,
        offsetsAndLengths: IntArray,
        startAndDurationsMs: LongArray,
        count: Int,
    ) {
        if (handle != 0L && count > 0 && isAvailable()) {
            nativeProcessChunksBatch(handle, utf8Bytes, offsetsAndLengths, startAndDurationsMs, count)
        }
    }

    /**
     * 向流式轨道推送一条完整的 `Dialogue:` 行文本。
     *
     * @param handle 原生会话句柄。
     * @param lineUtf8 完整对白行 UTF-8 字节数组。
     */
    internal fun processDialogue(
        handle: Long,
        lineUtf8: ByteArray,
    ) {
        if (handle != 0L && lineUtf8.isNotEmpty() && isAvailable()) {
            nativeProcessDialogue(handle, lineUtf8)
        }
    }

    /**
     * 原地修剪结束时间早于 [deadlineMs] 的已过期事件并清理对应 `read_order_bitmap` 位，
     * 同时保留所有尚未过期的事件（含跨全片常驻特效及其塑形缓存）。
     *
     * @param handle 原生会话句柄。
     * @param deadlineMs 过期修剪截止时刻，单位毫秒。
     */
    internal fun pruneEvents(
        handle: Long,
        deadlineMs: Long,
    ) {
        if (handle != 0L && isAvailable()) {
            nativePruneEvents(handle, deadlineMs)
        }
    }

    /**
     * 清空流式轨道中已推送的对白事件，保留脚本头、样式表与已加载字体（用于 Seek 重置）。
     *
     * @param handle 原生会话句柄。
     */
    internal fun flushEvents(handle: Long) {
        if (handle != 0L && isAvailable()) {
            nativeFlushEvents(handle)
        }
    }

    /**
     * 在指定时刻渲染当前轨道至预乘 `ARGB_8888` [bitmap]，并按调用方指定的目标位图脏区参数执行精准擦除。
     *
     * @param handle 原生会话句柄。
     * @param timeMs 媒体采样时刻，单位毫秒。
     * @param frameWidth 目标渲染画布宽度，单位像素。
     * @param frameHeight 目标渲染画布高度，单位像素。
     * @param storageWidth 视频原始存储显示宽度，用于单边 `PlayRes` 与宽高比推导。
     * @param storageHeight 视频原始存储显示高度。
     * @param forceRedraw 是否忽略 `libass` 帧未变更优化强制重绘。
     * @param bitmap 尺寸为 `[frameWidth] × [frameHeight]` 的 `ARGB_8888` 可变位图。
     * @param outBounds 长度为 4 的输出数组，渲染成功时依次写入 `[minX, minY, maxX, maxY]`。
     * @param clearTop 绘制前需要清零的目标位图起始行（含），默认 `0`。
     * @param clearBottom 绘制前需要清零的目标位图结束行（不含），默认 `0`（不擦除）。
     * @param fullClearBitmap 为真时整图清零后再合成，默认 `false`。
     * @return [RENDER_UNCHANGED]、[RENDER_EMPTY] 或 [RENDER_DRAWN]。
     */
    @Suppress("LongParameterList") // 对应单次渲染帧所需的全部尺寸、时间、脏区擦除与输出缓冲。
    internal fun renderFrame(
        handle: Long,
        timeMs: Long,
        frameWidth: Int,
        frameHeight: Int,
        storageWidth: Int,
        storageHeight: Int,
        forceRedraw: Boolean,
        bitmap: Bitmap,
        outBounds: IntArray,
        clearTop: Int = 0,
        clearBottom: Int = 0,
        fullClearBitmap: Boolean = false,
    ): Int {
        if (handle == 0L || !isAvailable()) return RENDER_EMPTY
        return nativeRenderFrame(
            handle = handle,
            timeMs = timeMs,
            frameW = frameWidth,
            frameH = frameHeight,
            storageW = storageWidth,
            storageH = storageHeight,
            forceRedraw = forceRedraw,
            clearTop = clearTop,
            clearBottom = clearBottom,
            fullClearBitmap = fullClearBitmap,
            bitmap = bitmap,
            outBounds = outBounds,
        )
    }

    private fun buildSystemFontConfig(context: Context?): LibassSystemFontConfig {
        val candidates = collectCuratedSystemFonts()
        val defaultFont = pickDefaultFallbackFont(candidates)
        val fontsDir = context?.let { linkSystemFontsDirectory(it, candidates) }
        return LibassSystemFontConfig(
            fontsDir = fontsDir?.absolutePath,
            defaultFontPath = defaultFont?.absolutePath,
            defaultFamily = "sans-serif",
        )
    }

    private fun collectCuratedSystemFonts(): List<File> {
        val discovered = linkedMapOf<String, File>()
        runCatching {
            for (font in SystemFonts.getAvailableFonts()) {
                val file = font.file ?: continue
                if (file.isFile && isCuratedSystemFontFile(file.name)) {
                    discovered.putIfAbsent(file.absolutePath, file)
                }
            }
        }
        val fallbackDir = File("/system/fonts")
        if (fallbackDir.isDirectory) {
            fallbackDir.listFiles()?.forEach { file ->
                if (file.isFile && isCuratedSystemFontFile(file.name)) {
                    discovered.putIfAbsent(file.absolutePath, file)
                }
            }
        }
        return discovered.values.toList()
    }

    private fun linkSystemFontsDirectory(
        context: Context,
        fonts: List<File>,
    ): File? {
        if (fonts.isEmpty()) return null
        val dir = File(context.cacheDir, "libass-system-fonts")
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val expectedNames = fonts.mapTo(mutableSetOf()) { it.name }
        dir.listFiles()?.forEach { existing ->
            if (existing.name !in expectedNames) {
                existing.delete()
            }
        }
        var linkedAny = false
        for (font in fonts) {
            val targetLink = File(dir, font.name)
            if (targetLink.exists()) {
                linkedAny = true
                continue
            }
            val created =
                try {
                    Os.symlink(font.absolutePath, targetLink.absolutePath)
                    true
                } catch (error: ErrnoException) {
                    RedactingLogger.w(TAG, "创建系统字体符号链接失败（${font.name}）：${error.errno}")
                    false
                } catch (error: IOException) {
                    RedactingLogger.w(TAG, "创建系统字体符号链接失败（${font.name}）：${error.javaClass.simpleName}")
                    false
                } catch (error: SecurityException) {
                    RedactingLogger.w(TAG, "创建系统字体符号链接失败（${font.name}）：${error.javaClass.simpleName}")
                    false
                }
            if (created) linkedAny = true
        }
        return dir.takeIf { linkedAny }
    }

    private external fun nativeGetVersion(): Int

    private external fun nativeCreateSession(
        fontsDir: String?,
        defaultFontPath: String?,
        defaultFamily: String?,
    ): Long

    private external fun nativeReleaseSession(handle: Long)

    private external fun nativeClearFonts(handle: Long)

    private external fun nativeAddFont(
        handle: Long,
        name: String,
        data: ByteArray,
    )

    private external fun nativeRefreshFonts(handle: Long)

    private external fun nativeLoadScript(
        handle: Long,
        scriptUtf8: ByteArray,
    ): Boolean

    private external fun nativeInitStreamTrack(
        handle: Long,
        codecPrivateUtf8: ByteArray,
    ): Boolean

    private external fun nativeProcessChunk(
        handle: Long,
        chunkUtf8: ByteArray,
        startMs: Long,
        durationMs: Long,
    )

    private external fun nativeProcessChunksBatch(
        handle: Long,
        utf8Bytes: ByteArray,
        offsetsAndLengths: IntArray,
        startAndDurationsMs: LongArray,
        count: Int,
    )

    private external fun nativeProcessDialogue(
        handle: Long,
        lineUtf8: ByteArray,
    )

    private external fun nativePruneEvents(
        handle: Long,
        deadlineMs: Long,
    )

    private external fun nativeFlushEvents(handle: Long)

    @Suppress("LongParameterList") // 与 JNI 原生渲染函数签名一一对应。
    private external fun nativeRenderFrame(
        handle: Long,
        timeMs: Long,
        frameW: Int,
        frameH: Int,
        storageW: Int,
        storageH: Int,
        forceRedraw: Boolean,
        clearTop: Int,
        clearBottom: Int,
        fullClearBitmap: Boolean,
        bitmap: Bitmap,
        outBounds: IntArray,
    ): Int
}

package com.unscientificjszhai.justplayer.player.engine

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 隔离已停止的 LibVLC 播放器及其实例，仅通过主线程异步解绑并暂存回调宿主，
 * 避免后台线程调用原生查询或同步等锁造成死锁，同时安全承接延迟到达的 SurfaceFlinger 完成回调。
 */
internal object NativeReleaseQuarantine {
    private const val MAX_QUARANTINED = 4
    private const val HARD_CAP_QUARANTINED = 6
    private const val MIN_QUARANTINE_MS = 5_000L
    private const val DETACH_DELAY_MS = 500L
    private const val RELEASE_AFTER_DETACH_MS = 250L
    private const val OFFSCREEN_DETACH_DELAY_MS = 350L
    private const val OFFSCREEN_RELEASE_DELAY_MS = 1_000L

    /**
     * 记录已停止并在隔离队列等待最终释放的播放器会话及关联实例。
     *
     * @property session 已停止的主播放器会话，暂存以承接跨窗口切换延迟派发的 SurfaceFlinger 完成回调。
     * @property vlc 与该会话成对创建的 `LibVLC` 实例，将在同一会话最终出队时一并释放。
     * @property retiredAtMs 该会话完成停止并排入隔离队列时的单调时钟毫秒数。
     */
    private data class QuarantinedSession(
        val session: MediaPlayer?,
        val vlc: LibVLC?,
        val retiredAtMs: Long,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val retireExecutor =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "JustPlayer-VlcRetire").apply { isDaemon = true }
        }
    private val offscreenRetireExecutor =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "JustPlayer-VlcOffscreenRetire").apply { isDaemon = true }
        }
    private val quarantined = ArrayDeque<QuarantinedSession>()

    /**
     * 立即停止主播放器并移除事件监听，在隔离队列中无阻塞地异步解绑视图并保留旧会话，
     * 待隔离队列达到上限且最早条目超过最小保留窗口后再真正释放其原生对象。
     *
     * @param session 需要退役的主播放器会话，为空时仅托管待退役的 `vlc`。
     * @param vlc 与该会话成对的 `LibVLC` 实例。
     */
    fun stopAndQuarantine(
        session: MediaPlayer?,
        vlc: LibVLC? = null,
    ) {
        if (session == null && vlc == null) return
        session?.setEventListener(null)
        runCatching { session?.stop() }
        val retiredAtMs = SystemClock.elapsedRealtime()
        retireExecutor.schedule(
            {
                if (session != null) {
                    mainHandler.post {
                        runCatching {
                            if (session.vlcVout.areViewsAttached()) {
                                session.vlcVout.detachViews()
                            }
                        }
                    }
                }
                quarantined.addLast(QuarantinedSession(session, vlc, retiredAtMs))
                evictExpiredLocked(SystemClock.elapsedRealtime())
            },
            DETACH_DELAY_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /**
     * 停止离屏暂停字幕采样播放器，延迟投递到主线程解绑并销毁离屏表面后再释放原生实例。
     *
     * @param session 离屏字幕采样使用的播放器会话。
     * @param vlc 为内封字幕采样创建的临时 `LibVLC` 实例，共用主实例时传空。
     * @param onDetached 视图解绑后用于释放离屏 `Surface` 与 `SurfaceControl` 的清理回调。
     */
    fun stopAndRetireOffscreen(
        session: MediaPlayer,
        vlc: LibVLC?,
        onDetached: () -> Unit,
    ) {
        session.setEventListener(null)
        runCatching { session.stop() }
        offscreenRetireExecutor.schedule(
            {
                mainHandler.post {
                    try {
                        runCatching {
                            if (session.vlcVout.areViewsAttached()) {
                                session.vlcVout.detachViews()
                            }
                        }
                    } finally {
                        runCatching { onDetached() }
                    }
                }
                offscreenRetireExecutor.schedule(
                    {
                        runCatching { session.release() }
                        runCatching { vlc?.release() }
                    },
                    OFFSCREEN_RELEASE_DELAY_MS,
                    TimeUnit.MILLISECONDS,
                )
            },
            OFFSCREEN_DETACH_DELAY_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun evictExpiredLocked(now: Long) {
        while (
            quarantined.size > MAX_QUARANTINED &&
            (
                now - quarantined.first().retiredAtMs >= MIN_QUARANTINE_MS ||
                    quarantined.size > HARD_CAP_QUARANTINED
            )
        ) {
            val oldest = quarantined.removeFirst()
            val oldSession = oldest.session
            val oldVlc = oldest.vlc
            if (oldSession != null) {
                mainHandler.post {
                    runCatching {
                        if (oldSession.vlcVout.areViewsAttached()) {
                            oldSession.vlcVout.detachViews()
                        }
                    }
                }
            }
            retireExecutor.schedule(
                {
                    runCatching { oldSession?.release() }
                    runCatching { oldVlc?.release() }
                },
                RELEASE_AFTER_DETACH_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }
}

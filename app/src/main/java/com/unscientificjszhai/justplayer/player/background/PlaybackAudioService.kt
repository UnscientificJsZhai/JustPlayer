package com.unscientificjszhai.justplayer.player.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.R
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 供后台服务和系统媒体控件操作当前音频会话。 */
interface AudioSessionActions {
    val mediaTitle: String
    val isPlaying: Boolean

    /** 恢复媒体会话中的音频播放。 */
    fun playAudio()

    /** 暂停媒体会话中的音频播放。 */
    fun pauseAudio()

    /** 结束当前音频播放会话。 */
    fun closeAudio()
}

/**
 * 在播放页面与前台音频服务之间保存当前会话的控制对象。
 *
 * @param context 用于启动或停止服务的应用上下文。
 */
@Singleton
class BackgroundAudioSession
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
    ) {
        var actions: AudioSessionActions? = null
            private set

        var onPlayerState: (() -> Unit)? = null

        /**
         * 仅在变更来自当前会话时通知服务刷新播放状态。
         *
         * @param owner 报告状态变化的会话控制对象。
         */
        fun changed(owner: AudioSessionActions) {
            if (actions === owner) onPlayerState?.invoke()
        }

        /**
         * 登记会话并请求启动音频前台服务；启动受限时清除登记。
         *
         * @param owner 供服务控制播放的会话。
         * @return 系统接受启动服务的请求时为真。
         */
        fun start(owner: AudioSessionActions): Boolean {
            actions = owner
            return try {
                ContextCompat.startForegroundService(context, Intent(context, PlaybackAudioService::class.java))
                true
            } catch (_: IllegalStateException) {
                actions = null
                false
            } catch (_: SecurityException) {
                actions = null
                false
            }
        }

        /**
         * 当请求方仍持有当前会话时，解除登记并停止服务。
         *
         * @param owner 请求终止后台播放的会话控制对象。
         */
        fun stop(owner: AudioSessionActions) {
            if (actions === owner) {
                actions = null
                context.stopService(Intent(context, PlaybackAudioService::class.java))
            }
        }
    }

/** 以媒体播放前台服务发布通知和系统媒体会话，并转发播放控制。 */
@AndroidEntryPoint
class PlaybackAudioService : Service() {
    @Inject lateinit var audio: BackgroundAudioSession
    private lateinit var session: MediaSession

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.background_audio), NotificationManager.IMPORTANCE_LOW),
        )
        val updatePlayback = ::update
        audio.onPlayerState = updatePlayback
        session =
            MediaSession(this, "JustPlayer").apply {
                setCallback(
                    object : MediaSession.Callback() {
                        override fun onPlay() {
                            audio.actions?.playAudio()
                            updatePlayback()
                        }

                        override fun onPause() {
                            audio.actions?.pauseAudio()
                            updatePlayback()
                        }

                        override fun onStop() {
                            audio.actions?.closeAudio()
                            stopSelf()
                        }
                    },
                )
                isActive = true
            }
    }

    /**
     * 处理媒体通知按钮发来的指令；收到停止指令或会话已失效时结束服务。
     *
     * @param intent 携带播放、暂停或停止操作的服务请求。
     * @param flags 系统传入的启动标志。
     * @param startId 系统分配给本次启动请求的编号。
     * @return START_NOT_STICKY，系统回收服务后无需自动重建。
     */
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val actions = audio.actions
        when (intent?.action) {
            PAUSE -> actions?.pauseAudio()
            PLAY -> actions?.playAudio()
            STOP -> actions?.closeAudio()
        }
        update()
        if (actions == null || intent?.action == STOP) stopSelf()
        return START_NOT_STICKY
    }

    private fun update() {
        val actions = audio.actions
        val title = actions?.mediaTitle.orEmpty()
        val playing = actions?.isPlaying == true
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title).build())
        session.setPlaybackState(
            PlaybackState
                .Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (playing) 1f else 0f)
                .build(),
        )
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_RESUME_EXISTING, true)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val notification =
            Notification
                .Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_video)
                .setContentTitle(title)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(playing)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1))
                .addAction(
                    action(
                        if (playing) PAUSE else PLAY,
                        if (playing) R.string.pause_video else R.string.play_video,
                        if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    ),
                ).addAction(action(STOP, R.string.finish_video, android.R.drawable.ic_menu_close_clear_cancel))
                .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun action(
        name: String,
        label: Int,
        icon: Int,
    ): Notification.Action {
        val command =
            PendingIntent.getService(
                this,
                0,
                Intent(this, PlaybackAudioService::class.java).setAction(name),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification.Action
            .Builder(
                android.graphics.drawable.Icon
                    .createWithResource(this, icon),
                getString(label),
                command,
            ).build()
    }

    override fun onDestroy() {
        audio.onPlayerState = null
        session.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 定义音频通知渠道、通知编号和服务识别的播放指令。 */
    companion object {
        private const val CHANNEL = "audio_playback"
        private const val NOTIFICATION_ID = 41
        private const val PAUSE = "pause"
        private const val PLAY = "play"
        private const val STOP = "stop"
    }
}

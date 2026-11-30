package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

/**
 * 监听设备存储状态变化，结束收集时注销监听。
 *
 * @return 提示媒体库需要重扫的事件流。
 */
internal fun Context.storageChanges(): Flow<Unit> =
    callbackFlow {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(
                    selfChange: Boolean,
                    uri: Uri?,
                ) {
                    trySend(Unit)
                }
            }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    trySend(Unit)
                }
            }
        val volumes =
            IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
                addDataScheme("file")
            }
        ContextCompat.registerReceiver(this@storageChanges, receiver, volumes, ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
        } catch (_: SecurityException) {
            // 此时仍可浏览 SAF。授权结果或回前台会触发重新注册。
        }
        trySend(Unit)
        awaitClose {
            contentResolver.unregisterContentObserver(observer)
            unregisterReceiver(receiver)
        }
    }.conflate()

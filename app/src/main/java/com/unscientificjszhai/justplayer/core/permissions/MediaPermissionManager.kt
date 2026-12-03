package com.unscientificjszhai.justplayer.core.permissions

import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** 系统视频库对应用可见的授权范围。 */
enum class MediaPermissionState { FULL, PARTIAL, DENIED }

/**
 * 按当前 Android 版本查询媒体授权并构造运行时权限请求。
 *
 * @param context 用于查询运行时权限的应用上下文。
 */
class MediaPermissionManager
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
    ) {
        /**
         * 检查设备上已授予的媒体权限。
         *
         * @return 当前视频库的完整、部分或拒绝授权状态。
         */
        fun currentState(): MediaPermissionState =
            stateFor(Build.VERSION.SDK_INT) { permission -> context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED }

        /**
         * 按设备版本选择需要一起申请的视频权限。
         *
         * @return 可传给系统权限请求入口的权限名称数组。
         */
        fun requestedPermissions(): Array<String> = permissionsFor(Build.VERSION.SDK_INT)

        /** 封装各 Android 版本的视频访问权限映射。 */
        companion object {
            /**
             * 为指定系统版本选择媒体读取和部分授权相关权限。
             *
             * @param sdk Android API 级别。
             * @return 该版本需要申请的权限名称。
             */
            @SuppressLint("InlinedApi") // sdk 由调用方传入，分支与权限常量的引入版本一致。
            internal fun permissionsFor(sdk: Int): Array<String> =
                when {
                    sdk >= 34 -> arrayOf(READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED)
                    sdk >= 33 -> arrayOf(READ_MEDIA_VIDEO)
                    else -> arrayOf(READ_EXTERNAL_STORAGE)
                }

            /**
             * 根据系统版本和实际授权结果判断可访问范围。
             *
             * @param sdk Android API 级别。
             * @param granted 按权限名称检查是否已授予的函数。
             * @return 根据该版本权限模型得出的媒体访问状态。
             */
            internal fun stateFor(
                sdk: Int,
                granted: (String) -> Boolean,
            ): MediaPermissionState {
                val requested = permissionsFor(sdk)
                return when {
                    granted(requested.first()) -> MediaPermissionState.FULL
                    requested.size > 1 && granted(requested.last()) -> MediaPermissionState.PARTIAL
                    else -> MediaPermissionState.DENIED
                }
            }
        }
    }

package com.unscientificjszhai.justplayer.core.permissions

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** 区分局域网权限已授予、尚未请求以及被拒绝或撤销。 */
enum class LanPermissionState { GRANTED, NOT_REQUESTED, DENIED_OR_REVOKED }

/**
 * 结合系统版本、当前授权与请求历史判断局域网访问权限。
 *
 * @param context 用于查询权限及保存请求历史的应用上下文。
 */
class LanPermissionManager
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
    ) : LanAccessChecker {
        private val history = context.getSharedPreferences("permission_history", Context.MODE_PRIVATE)

        /**
         * 读取当前系统的局域网访问权限状态。
         *
         * @return 可用于请求授权或显示设置引导的权限状态。
         */
        override fun currentState(): LanPermissionState =
            when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN || context.checkSelfPermission(
                    PERMISSION,
                ) == PackageManager.PERMISSION_GRANTED -> LanPermissionState.GRANTED

                history.getBoolean("requested_lan", false) -> LanPermissionState.DENIED_OR_REVOKED

                else -> LanPermissionState.NOT_REQUESTED
            }

        /** 记录应用已经向系统请求过局域网访问权限。 */
        override fun markRequested() {
            history.edit { putBoolean("requested_lan", true) }
        }

        /** 定义系统局域网运行时权限的名称。 */
        companion object {
            const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        }
    }

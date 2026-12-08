package com.unscientificjszhai.justplayer.core.permissions

import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** 本地文件与系统视频库对应用可见的授权范围（由高到低依次为所有文件、所有媒体、部分媒体、拒绝）。 */
enum class MediaPermissionState {
    /** 拥有完整本地文件访问权限（Android 11+ 所有文件访问权限，或 Android 10 旧版外部存储权限），可直接扫描目录并读取同目录外挂字幕。 */
    ALL_FILES,

    /** 仅拥有系统媒体库的全部视频访问权限（Android 13+ 视频权限或 Android 11～12L 分区存储读取权限），无法直接遍历同目录下的非媒体字幕文件。 */
    ALL_MEDIA,

    /** Android 14+ 仅拥有用户选定部分视频的访问权限，无法遍历全部视频或同目录外挂字幕。 */
    PARTIAL_MEDIA,

    /** 未授予任何全局文件或系统媒体库权限（手动添加的 SAF 授权目录与局域网共享仍可正常使用）。 */
    DENIED,
}

/**
 * 依次尝试打开当前应用的「所有文件访问权限」设置页与全局「所有文件访问权限」列表页。
 *
 * @param packageName 当前应用包名，用于构造 `package:` URI。
 * @param launch 实际执行 Intent 启动的回调。
 * @return 成功拉起任一系统设置页面时返回真；系统版本低于 Android 11 或设备不支持该页面时返回假。
 */
fun launchAllFilesAccessSettings(
    packageName: String,
    launch: (Intent) -> Unit,
): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
    val appIntent =
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.fromParts("package", packageName, null),
        )
    if (runCatching { launch(appIntent) }.isSuccess) return true
    val listIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
    return runCatching { launch(listIntent) }.isSuccess
}

/** 抽象存储与媒体权限查询及历史记录能力，便于在视图模型中独立测试。 */
interface MediaPermissionGateway {
    /**
     * 判断当前设备是否通过系统特殊权限页授予「所有文件访问权限」（Android 11+）。
     *
     * @return API 30 及以上返回真；Android 10（API 29）通过运行时存储权限直接获得所有文件访问权，返回假。
     */
    fun supportsSpecialAllFilesAccess(): Boolean

    /**
     * 检查设备上已授予的文件或视频访问层级。
     *
     * @return 当前所处的所有文件、所有媒体、部分媒体或未授权状态。
     */
    fun currentState(): MediaPermissionState

    /**
     * 判断当前应用是否持有可直接遍历所有本地文件（含同目录外挂字幕）的权限。
     *
     * @return 当前状态为 [MediaPermissionState.ALL_FILES] 时返回真。
     */
    fun hasAllFilesAccess(): Boolean = currentState() == MediaPermissionState.ALL_FILES

    /**
     * 判断当前应用是否持有在本地共享存储中执行文件与目录写操作的权限。
     *
     * @return Android 11+ 已授予所有文件访问权限，或 Android 10 已授予外部存储写权限时为真。
     */
    fun hasWriteFilesAccess(): Boolean = hasAllFilesAccess()

    /**
     * 判断当前设备是否使用旧版外部存储写入权限（Android 10）而非所有文件访问权限页面。
     *
     * @return 系统版本低于 Android 11 时返回真。
     */
    fun usesLegacyWritePermission(): Boolean = false

    /**
     * 按设备版本选择运行时需要申请的存储空间权限（API 29～32）或媒体视频权限（API 33+）。
     *
     * @return 可传给系统运行时权限请求入口的权限名称数组。
     */
    fun requestedPermissions(): Array<String>

    /**
     * 查询此前是否已经向用户展示过「所有文件访问权限」优先引导。
     *
     * @return 曾展示或发起过所有文件权限引导时返回真。
     */
    fun hasRequestedAllFilesBefore(): Boolean = false

    /** 记录应用已向用户发起过「所有文件访问权限」优先引导。 */
    fun markAllFilesRequested() {}

    /**
     * 查询此前是否已经向系统发起过运行时媒体或存储权限弹窗请求。
     *
     * @return 曾发起过运行时权限申请时返回真。
     */
    fun hasRequestedBefore(): Boolean

    /** 记录应用已经向系统发起过运行时媒体或存储权限申请。 */
    fun markRequested()

    /**
     * 判断当前是否允许通过系统弹窗请求运行时媒体/存储权限（或调整部分授权范围）。
     *
     * @param activity 用于查询 `shouldShowRequestPermissionRationale` 的宿主 Activity，未传入时按请求历史估算。
     * @return 允许弹出系统运行时权限窗口时返回真；已被拒绝且不再询问（或无需运行时弹窗）时返回假。
     */
    fun canRequestDialog(activity: Activity?): Boolean
}

/**
 * 按当前 Android 版本查询文件与媒体权限、记录请求历史并判断是否允许弹出系统授权窗口。
 *
 * @param context 用于查询运行时权限及读写请求历史的应用上下文。
 */
class MediaPermissionManager
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
    ) : MediaPermissionGateway {
        private val history = context.getSharedPreferences(HISTORY_PREFS, Context.MODE_PRIVATE)

        /**
         * 判断当前设备是否通过系统特殊权限页授予「所有文件访问权限」（Android 11+）。
         *
         * @return API 30 及以上返回真；Android 10 返回假。
         */
        override fun supportsSpecialAllFilesAccess(): Boolean = supportsSpecialAllFilesAccessFor(Build.VERSION.SDK_INT)

        /**
         * 检查设备上已授予的文件或视频访问层级。
         *
         * @return 当前所处的所有文件、所有媒体、部分媒体或未授权状态。
         */
        override fun currentState(): MediaPermissionState =
            stateFor(
                sdk = Build.VERSION.SDK_INT,
                allFilesAccess = isAllFilesManagerGranted(),
            ) { permission ->
                context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            }

        /**
         * 判断当前应用是否持有可直接遍历所有本地文件（含同目录外挂字幕）的权限。
         *
         * @return 当前状态为 [MediaPermissionState.ALL_FILES] 时返回真。
         */
        override fun hasAllFilesAccess(): Boolean = currentState() == MediaPermissionState.ALL_FILES

        /**
         * 判断当前应用是否持有在本地共享存储中执行文件与目录写操作的权限。
         *
         * @return Android 11+ 已授予所有文件访问权限，或 Android 10 已授予外部存储写权限时为真。
         */
        override fun hasWriteFilesAccess(): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                context.checkSelfPermission(WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }

        /**
         * 判断当前设备是否使用旧版外部存储写入权限（Android 10）而非所有文件访问权限页面。
         *
         * @return 系统版本低于 Android 11 时返回真。
         */
        override fun usesLegacyWritePermission(): Boolean = usesLegacyWritePermissionFor(Build.VERSION.SDK_INT)

        private fun isAllFilesManagerGranted(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

        /**
         * 按设备版本选择运行时需要申请的存储空间权限或媒体视频权限。
         *
         * @return 可传给系统权限请求入口的权限名称数组。
         */
        override fun requestedPermissions(): Array<String> = permissionsFor(Build.VERSION.SDK_INT)

        /**
         * 查询此前是否已经向用户展示过「所有文件访问权限」优先引导。
         *
         * @return 曾展示或发起过所有文件权限引导时返回真。
         */
        override fun hasRequestedAllFilesBefore(): Boolean = history.getBoolean(KEY_REQUESTED_ALL_FILES, false)

        /** 记录应用已向用户发起过「所有文件访问权限」优先引导。 */
        override fun markAllFilesRequested() {
            history.edit { putBoolean(KEY_REQUESTED_ALL_FILES, true) }
        }

        /**
         * 查询此前是否已经向系统发起过运行时媒体或存储权限弹窗请求。
         *
         * @return 曾发起过运行时权限申请时返回真。
         */
        override fun hasRequestedBefore(): Boolean = history.getBoolean(KEY_REQUESTED_MEDIA, false)

        /** 记录应用已经向系统发起过运行时媒体或存储权限申请。 */
        override fun markRequested() {
            history.edit { putBoolean(KEY_REQUESTED_MEDIA, true) }
        }

        /**
         * 判断当前是否允许通过系统弹窗请求运行时权限，或已被系统限制必须跳转设置。
         *
         * @param activity 用于查询 `shouldShowRequestPermissionRationale` 的宿主 Activity，未传入时按请求历史估算。
         * @return 允许弹出系统运行时权限窗口时返回真；已被拒绝且不再询问或已具备全部媒体权限时返回假。
         */
        override fun canRequestDialog(activity: Activity?): Boolean =
            when (currentState()) {
                MediaPermissionState.PARTIAL_MEDIA -> {
                    true
                }

                MediaPermissionState.ALL_FILES, MediaPermissionState.ALL_MEDIA -> {
                    false
                }

                MediaPermissionState.DENIED -> {
                    if (activity == null) {
                        !hasRequestedBefore()
                    } else {
                        val primary = requestedPermissions().first()
                        val rationale = ActivityCompat.shouldShowRequestPermissionRationale(activity, primary)
                        canRequestDialogFor(hasRequestedBefore(), rationale)
                    }
                }
            }

        /** 封装各 Android 版本的文件与媒体权限映射及弹窗可行性判定。 */
        companion object {
            private const val HISTORY_PREFS = "permission_history"
            private const val KEY_REQUESTED_ALL_FILES = "requested_all_files"
            private const val KEY_REQUESTED_MEDIA = "requested_media"

            /**
             * 判断指定系统版本是否通过特殊应用权限页授予「所有文件访问权限」。
             *
             * @param sdk Android API 级别。
             * @return API 30 及以上返回真；Android 10 返回假。
             */
            internal fun supportsSpecialAllFilesAccessFor(sdk: Int): Boolean = sdk >= Build.VERSION_CODES.R

            /**
             * 判断指定系统版本是否使用旧版外部存储写入运行时权限（Android 10）。
             *
             * @param sdk Android API 级别。
             * @return API 低于 30 时返回真。
             */
            internal fun usesLegacyWritePermissionFor(sdk: Int): Boolean = sdk < Build.VERSION_CODES.R

            /**
             * 根据是否曾请求过以及系统是否展示权限说明，判断是否还能弹出系统权限框。
             *
             * @param hasRequestedBefore 是否曾发起过运行时权限请求。
             * @param shouldShowRationale 系统 `shouldShowRequestPermissionRationale` 返回值。
             * @return 首次请求或系统允许继续展示说明时返回真，永久拒绝必须进设置时返回假。
             */
            internal fun canRequestDialogFor(
                hasRequestedBefore: Boolean,
                shouldShowRationale: Boolean,
            ): Boolean = !hasRequestedBefore || shouldShowRationale

            /**
             * 为指定系统版本选择运行时存储或媒体读取相关权限。
             *
             * @param sdk Android API 级别。
             * @return 该版本需要申请的运行时权限名称数组。
             */
            @SuppressLint("InlinedApi") // sdk 由调用方传入，分支与权限常量的引入版本一致。
            internal fun permissionsFor(sdk: Int): Array<String> =
                when {
                    sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED)
                    sdk >= Build.VERSION_CODES.TIRAMISU -> arrayOf(READ_MEDIA_VIDEO)
                    else -> arrayOf(READ_EXTERNAL_STORAGE)
                }

            /**
             * 根据系统版本和实际授权结果判断可访问范围。
             *
             * @param sdk Android API 级别。
             * @param allFilesAccess 是否已获得 Android 11+ 所有文件访问权限。
             * @param granted 按权限名称检查是否已授予的函数。
             * @return 根据该版本权限模型得出的四级文件与媒体访问状态。
             */
            internal fun stateFor(
                sdk: Int,
                allFilesAccess: Boolean = false,
                granted: (String) -> Boolean,
            ): MediaPermissionState {
                if (sdk < Build.VERSION_CODES.R) {
                    return if (granted(READ_EXTERNAL_STORAGE)) MediaPermissionState.ALL_FILES else MediaPermissionState.DENIED
                }
                if (allFilesAccess) return MediaPermissionState.ALL_FILES
                val requested = permissionsFor(sdk)
                return when {
                    granted(requested.first()) -> MediaPermissionState.ALL_MEDIA
                    requested.size > 1 && granted(requested.last()) -> MediaPermissionState.PARTIAL_MEDIA
                    else -> MediaPermissionState.DENIED
                }
            }
        }
    }

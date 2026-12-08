package com.unscientificjszhai.justplayer.core.permissions

import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证按系统版本区分存储与媒体权限、部分授权状态及系统弹窗可行性判定。 */
class MediaPermissionManagerTest {
    /** 在 API 29、32、33 上检查各自需要的完整读取权限及高低版本归属，确认低版本仅请求存储空间权限、高版本仅请求媒体权限。 */
    @Test
    fun preAndroid14Permissions_doNotGrantPartialAccess() {
        for (sdk in listOf(29, 32, 33)) {
            val full = if (sdk >= 33) READ_MEDIA_VIDEO else READ_EXTERNAL_STORAGE
            assertArrayEquals(arrayOf(full), MediaPermissionManager.permissionsFor(sdk))
            assertEquals(sdk < 33, MediaPermissionManager.usesLegacyStoragePermissionFor(sdk))
            assertEquals(MediaPermissionState.FULL, MediaPermissionManager.stateFor(sdk) { it == full })
            assertEquals(MediaPermissionState.DENIED, MediaPermissionManager.stateFor(sdk) { it == READ_MEDIA_VISUAL_USER_SELECTED })
        }
    }

    /** 在 API 35 依次授予部分视频与完整视频权限再撤销，确认访问状态随实际授权变化且不再使用旧存储空间分支。 */
    @Test
    fun permissionChanges_reflectCurrentSelectedVideoScope() {
        val granted = mutableSetOf<String>()

        fun state() = MediaPermissionManager.stateFor(35, granted = granted::contains)
        assertFalse(MediaPermissionManager.usesLegacyStoragePermissionFor(35))
        assertArrayEquals(arrayOf(READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED), MediaPermissionManager.permissionsFor(35))
        assertEquals(MediaPermissionState.DENIED, state())
        granted += READ_MEDIA_VISUAL_USER_SELECTED
        assertEquals(MediaPermissionState.PARTIAL, state())
        granted += READ_MEDIA_VIDEO
        assertEquals(MediaPermissionState.FULL, state())
        granted.clear()
        assertEquals(MediaPermissionState.DENIED, state())
    }

    /** 检查首次未请求、拒绝一次可显示说明以及不再询问不可弹窗三种状态，确认不再询问时返回假以免跳转设置。 */
    @Test
    fun canRequestDialogFor_distinguishesPromptableAndSettingsRequiredStates() {
        assertTrue(MediaPermissionManager.canRequestDialogFor(hasRequestedBefore = false, shouldShowRationale = false))
        assertTrue(MediaPermissionManager.canRequestDialogFor(hasRequestedBefore = true, shouldShowRationale = true))
        assertFalse(MediaPermissionManager.canRequestDialogFor(hasRequestedBefore = true, shouldShowRationale = false))
    }

    /** 在 Android 11+ 上仅持有所有文件访问权限而未授予媒体权限时，确认权限状态仍判定为完整可用。 */
    @Test
    fun allFilesAccess_grantsFullStateWithoutMediaPermissions() {
        for (sdk in listOf(30, 33, 35)) {
            assertEquals(
                MediaPermissionState.FULL,
                MediaPermissionManager.stateFor(sdk = sdk, allFilesAccess = true) { false },
            )
        }
    }

    /** 验证仅 Android 10 使用旧版写入权限分支，Android 11 及以上统一使用所有文件访问权限引导。 */
    @Test
    fun usesLegacyWritePermissionFor_distinguishesApi29AndApi30Plus() {
        assertTrue(MediaPermissionManager.usesLegacyWritePermissionFor(29))
        assertFalse(MediaPermissionManager.usesLegacyWritePermissionFor(30))
        assertFalse(MediaPermissionManager.usesLegacyWritePermissionFor(35))
    }
}

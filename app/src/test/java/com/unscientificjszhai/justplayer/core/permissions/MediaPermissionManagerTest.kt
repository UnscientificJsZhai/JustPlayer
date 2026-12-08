package com.unscientificjszhai.justplayer.core.permissions

import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证各 Android 版本的四级文件与媒体权限判定、版本能力映射及弹窗可行性检查。 */
class MediaPermissionManagerTest {
    /** 在 API 29（Android 10）验证旧版外部存储权限直接映射为所有文件访问，不使用特殊权限页且不存在部分或仅媒体层级。 */
    @Test
    fun android10LegacyStorage_grantsAllFilesDirectly() {
        assertFalse(MediaPermissionManager.supportsSpecialAllFilesAccessFor(29))
        assertArrayEquals(arrayOf(READ_EXTERNAL_STORAGE), MediaPermissionManager.permissionsFor(29))
        assertEquals(MediaPermissionState.ALL_FILES, MediaPermissionManager.stateFor(29) { it == READ_EXTERNAL_STORAGE })
        assertEquals(MediaPermissionState.DENIED, MediaPermissionManager.stateFor(29) { it == READ_MEDIA_VIDEO })
        assertEquals(MediaPermissionState.DENIED, MediaPermissionManager.stateFor(29) { it == READ_MEDIA_VISUAL_USER_SELECTED })
    }

    /** 在 API 30～32（Android 11～12L）验证所有文件权限为最高级，仅授予 READ_EXTERNAL_STORAGE 时降级为所有媒体而非所有文件。 */
    @Test
    fun android11To12L_separatesAllFilesAndScopedMediaStorage() {
        for (sdk in listOf(30, 31, 32)) {
            assertTrue(MediaPermissionManager.supportsSpecialAllFilesAccessFor(sdk))
            assertArrayEquals(arrayOf(READ_EXTERNAL_STORAGE), MediaPermissionManager.permissionsFor(sdk))
            assertEquals(MediaPermissionState.ALL_FILES, MediaPermissionManager.stateFor(sdk, allFilesAccess = true) { false })
            assertEquals(MediaPermissionState.ALL_MEDIA, MediaPermissionManager.stateFor(sdk) { it == READ_EXTERNAL_STORAGE })
            assertEquals(MediaPermissionState.DENIED, MediaPermissionManager.stateFor(sdk) { it == READ_MEDIA_VISUAL_USER_SELECTED })
        }
    }

    /** 在 API 33（Android 13）验证所有文件权限为最高级，仅授予 READ_MEDIA_VIDEO 时为所有媒体且无部分媒体层级。 */
    @Test
    fun android13_separatesAllFilesAndVideoMedia() {
        assertTrue(MediaPermissionManager.supportsSpecialAllFilesAccessFor(33))
        assertArrayEquals(arrayOf(READ_MEDIA_VIDEO), MediaPermissionManager.permissionsFor(33))
        assertEquals(MediaPermissionState.ALL_FILES, MediaPermissionManager.stateFor(33, allFilesAccess = true) { false })
        assertEquals(MediaPermissionState.ALL_MEDIA, MediaPermissionManager.stateFor(33) { it == READ_MEDIA_VIDEO })
        assertEquals(MediaPermissionState.DENIED, MediaPermissionManager.stateFor(33) { it == READ_MEDIA_VISUAL_USER_SELECTED })
    }

    /** 在 API 34～37 完整验证「所有文件 -> 所有媒体 -> 部分媒体 -> 未授权」的四级降级与恢复变化。 */
    @Test
    fun android14AndAbove_supportsFullFourTierDegradationChain() {
        for (sdk in listOf(34, 35, 37)) {
            var allFiles = true
            val granted = mutableSetOf(READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED)

            fun state() = MediaPermissionManager.stateFor(sdk, allFilesAccess = allFiles, granted = granted::contains)

            assertTrue(MediaPermissionManager.supportsSpecialAllFilesAccessFor(sdk))
            assertArrayEquals(arrayOf(READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED), MediaPermissionManager.permissionsFor(sdk))
            assertEquals(MediaPermissionState.ALL_FILES, state())

            allFiles = false
            assertEquals(MediaPermissionState.ALL_MEDIA, state())

            granted -= READ_MEDIA_VIDEO
            assertEquals(MediaPermissionState.PARTIAL_MEDIA, state())

            granted.clear()
            assertEquals(MediaPermissionState.DENIED, state())

            allFiles = true
            assertEquals(MediaPermissionState.ALL_FILES, state())
        }
    }

    /** 检查首次未请求、拒绝一次可显示说明以及不再询问不可弹窗三种状态，确认不再询问时返回假以免重复弹窗。 */
    @Test
    fun canRequestDialogFor_distinguishesPromptableAndSettingsRequiredStates() {
        assertTrue(MediaPermissionManager.canRequestDialogFor(hasRequestedBefore = false, shouldShowRationale = false))
        assertTrue(MediaPermissionManager.canRequestDialogFor(hasRequestedBefore = true, shouldShowRationale = true))
        assertFalse(MediaPermissionManager.canRequestDialogFor(hasRequestedBefore = true, shouldShowRationale = false))
    }

    /** 在 Android 11+ 上仅持有所有文件访问权限而未授予媒体权限时，确认权限状态仍判定为所有文件可用。 */
    @Test
    fun allFilesAccess_grantsAllFilesStateWithoutMediaPermissions() {
        for (sdk in listOf(30, 33, 35)) {
            assertEquals(
                MediaPermissionState.ALL_FILES,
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

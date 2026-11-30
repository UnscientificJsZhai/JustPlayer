package com.unscientificjszhai.justplayer.core.permissions

import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** 验证系统版本和当前授权范围如何决定视频库的访问状态。 */
class MediaPermissionManagerTest {
    /** 在 API 29、32、33 上检查各自需要的完整读取权限，并确认仅授予媒体选择权限时访问仍被拒绝。 */
    @Test
    fun preAndroid14Permissions_doNotGrantPartialAccess() {
        for (sdk in listOf(29, 32, 33)) {
            val full = if (sdk >= 33) READ_MEDIA_VIDEO else READ_EXTERNAL_STORAGE
            assertArrayEquals(arrayOf(full), MediaPermissionManager.permissionsFor(sdk))
            assertEquals(MediaPermissionState.FULL, MediaPermissionManager.stateFor(sdk) { it == full })
            assertEquals(MediaPermissionState.DENIED, MediaPermissionManager.stateFor(sdk) { it == READ_MEDIA_VISUAL_USER_SELECTED })
        }
    }

    /** 在 API 35 依次授予部分视频、完整视频权限再撤销，确认访问状态随实际授权变化。 */
    @Test
    fun permissionChanges_reflectCurrentSelectedVideoScope() {
        val granted = mutableSetOf<String>()

        fun state() = MediaPermissionManager.stateFor(35, granted::contains)
        assertArrayEquals(arrayOf(READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED), MediaPermissionManager.permissionsFor(35))
        assertEquals(MediaPermissionState.DENIED, state())
        granted += READ_MEDIA_VISUAL_USER_SELECTED
        assertEquals(MediaPermissionState.PARTIAL, state())
        granted += READ_MEDIA_VIDEO
        assertEquals(MediaPermissionState.FULL, state())
        granted.clear()
        assertEquals(MediaPermissionState.DENIED, state())
    }
}

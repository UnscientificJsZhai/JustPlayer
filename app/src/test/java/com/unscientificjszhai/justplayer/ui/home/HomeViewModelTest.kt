package com.unscientificjszhai.justplayer.ui.home

import android.app.Activity
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionGateway
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 验证首页视图模型在启动时自动尝试弹窗请求权限及不可弹窗时不主动跳转设置的策略。 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    /** 将主协程调度器替换为即时测试调度器以便同步收集状态与一次性副作用。 */
    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    /** 测试结束后恢复默认主协程调度器。 */
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** 处于未授权且系统允许弹窗状态时，首次进入首页自动发出一次权限申请，同会话再次刷新不再重复申请。 */
    @Test
    fun startupEnsureLoaded_requestsPermissionOnceWhenDeniedAndDialogAllowed() =
        runTest {
            val permissions =
                FakePermissions(state = MediaPermissionState.DENIED, requested = listOf("android.permission.READ_MEDIA_VIDEO"))
            val library = FakeLibrary()
            val model = HomeViewModel(library, permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertEquals(listOf(HomeEffect.RequestPermission(listOf("android.permission.READ_MEDIA_VIDEO"))), effects)
            assertTrue(permissions.hasRequestedBefore())
            assertEquals(1, library.refreshCount)

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertEquals(1, effects.size)
            assertEquals(2, library.refreshCount)
            collector.cancel()
        }

    /** 处于未授权但系统限制无法弹窗时，首次进入首页不请求权限也不主动打开系统设置，并更新底部提醒状态。 */
    @Test
    fun startupEnsureLoaded_doesNotOpenSettingsWhenDialogBlocked() =
        runTest {
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    legacyStorage = true,
                    requestedBefore = true,
                )
            val model = HomeViewModel(FakeLibrary(), permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = false))

            assertTrue(effects.isEmpty())
            assertFalse(model.uiState.value.canRequestDialog)
            assertTrue(model.uiState.value.usesLegacyStoragePermission)
            collector.cancel()
        }

    /** 处于部分授权状态时，启动仅刷新本地索引，不主动打扰用户弹出授权窗口。 */
    @Test
    fun startupEnsureLoaded_skipsAutoPromptWhenPartiallyGranted() =
        runTest {
            val permissions = FakePermissions(state = MediaPermissionState.PARTIAL)
            val library = FakeLibrary()
            val model = HomeViewModel(library, permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))

            assertTrue(effects.isEmpty())
            assertEquals(1, library.refreshCount)
            collector.cancel()
        }

    private class FakePermissions(
        private var state: MediaPermissionState,
        private val legacyStorage: Boolean = false,
        private val requested: List<String> = emptyList(),
        private var requestedBefore: Boolean = false,
    ) : MediaPermissionGateway {
        override fun usesLegacyStoragePermission(): Boolean = legacyStorage

        override fun currentState(): MediaPermissionState = state

        override fun requestedPermissions(): Array<String> = requested.toTypedArray()

        override fun hasRequestedBefore(): Boolean = requestedBefore

        override fun markRequested() {
            requestedBefore = true
        }

        override fun canRequestDialog(activity: Activity?): Boolean = !requestedBefore
    }

    private class FakeLibrary : LocalMediaRepository {
        var refreshCount = 0
        override val library = MutableStateFlow(LocalLibrary())

        override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

        override fun refresh() {
            refreshCount += 1
        }
    }

    private class FakeThumbnails : LocalThumbnailRepository {
        override suspend fun load(
            mediaKey: String,
            playbackUri: String,
            lastModified: Long,
            sizeBytes: Long,
        ) = null
    }
}

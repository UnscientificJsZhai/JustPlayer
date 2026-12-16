package com.unscientificjszhai.justplayer.data.playback

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PerMediaMemory
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 在内存 Room 数据库上验证 [WatchProgressRepository] 的进度隔离、签名变更重置、过期写入防护与活跃进度过滤。 */
@RunWith(AndroidJUnit4::class)
class WatchProgressRepositoryTest {
    private lateinit var database: JustPlayerDatabase
    private lateinit var repository: WatchProgressRepository

    private val videoA = MediaSource.LanVideo("server-a", "A/movie.mkv", "movie.mkv", ContentSignature(400L, 123L))
    private val videoB = MediaSource.LanVideo("server-a", "B/movie.mkv", "movie.mkv", ContentSignature(400L, 123L))

    /** 为每个测试创建独立的内存 Room 数据库和进度仓库。 */
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).allowMainThreadQueries().build()
        repository = WatchProgressRepository(database)
    }

    /** 关闭当前测试使用的内存数据库。 */
    @After
    fun tearDown() {
        database.close()
    }

    /** 保存播放位置和字幕偏好后再次打开同一文件，确认返回续播位置与逐媒体记忆。 */
    @Test
    fun open_savedInProgressMedia_returnsAutoResumeAndSavedMemory() =
        runTest {
            val session = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            repository.save(session, positionMs = 3_200L, durationMs = 4_400L)
            repository.remember(session) { it.copy(explicitSubtitleChoice = "off") }

            val reopened = repository.open(videoA, ResumePolicy.DIRECT_RESUME)

            assertEquals(ResumeDecision.AutoResume(3_200L), reopened.decision)
            assertEquals("off", reopened.memory.explicitSubtitleChoice)
        }

    /** 同名视频位于不同路径时打开第二个视频，确认各自进度相互隔离且新文件从头开始。 */
    @Test
    fun open_sameFileNameAtDifferentPath_startsFromZero() =
        runTest {
            val session = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            repository.save(session, positionMs = 3_200L, durationMs = 4_400L)

            val other = repository.open(videoB, ResumePolicy.DIRECT_RESUME)

            assertEquals(ResumeDecision.StartFromZero, other.decision)
        }

    /** 同路径文件大小发生变化后重新打开，确认旧进度与单文件记忆均被重置。 */
    @Test
    fun open_replacedFileSignature_resetsProgressAndClearsMemory() =
        runTest {
            val original = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            repository.save(original, positionMs = 3_200L, durationMs = 4_400L)
            repository.remember(original) { it.copy(explicitSubtitleChoice = "off") }
            val replaced = videoA.copy(signature = ContentSignature(800L, 123L))

            val reopened = repository.open(replaced, ResumePolicy.DIRECT_RESUME)

            assertEquals(ResumeDecision.StartFromZero, reopened.decision)
            assertEquals(PerMediaMemory(), reopened.memory)
        }

    /** 先以毫秒级时间保存进度再以同一秒粗粒度时间戳打开，确认保留原进度而非误判为新文件。 */
    @Test
    fun open_coarseTimestampInSameSecond_retainsSavedProgress() =
        runTest {
            val precise = videoB.copy(signature = ContentSignature(777L, 40_123L))
            val session = repository.open(precise, ResumePolicy.DIRECT_RESUME)
            repository.save(session, positionMs = 150L, durationMs = 700L)
            val coarse = videoB.copy(signature = ContentSignature(-1L, 40_000L))

            val reopened = repository.open(coarse, ResumePolicy.DIRECT_RESUME)

            assertEquals(ResumeDecision.AutoResume(150L), reopened.decision)
        }

    /** 重新打开同一媒体并产生新会话后，旧会话发起的保存写入应被忽略。 */
    @Test
    fun save_staleSessionRecord_doesNotOverwriteNewerSession() =
        runTest {
            val stale = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            val current = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            repository.save(current, positionMs = 1_500L, durationMs = 4_000L)

            repository.save(stale, positionMs = 3_900L, durationMs = 4_000L)

            val reopened = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            assertEquals(ResumeDecision.AutoResume(1_500L), reopened.decision)
        }

    /** 标记播放完成后再次以同一会话写入非零位置，确认续播位置已清零且后续写入无效。 */
    @Test
    fun save_completedFlagTrue_resetsResumePositionAndBlocksFurtherSaves() =
        runTest {
            val session = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            repository.save(session, positionMs = 1_700L, durationMs = 4_000L)
            repository.save(session, positionMs = 4_000L, durationMs = 4_000L, completed = true)

            repository.save(session, positionMs = 3_900L, durationMs = 4_000L)

            val reopened = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            assertEquals(ResumeDecision.StartFromZero, reopened.decision)
        }

    /** 清空全部观看进度后再次打开媒体，确认播放位置归零而单文件字幕偏好被保留。 */
    @Test
    fun clearProgress_inProgressMedia_resetsPositionWhileKeepingPerMediaMemory() =
        runTest {
            val session = repository.open(videoB, ResumePolicy.DIRECT_RESUME)
            repository.save(session, positionMs = 280L, durationMs = 700L)
            repository.remember(session) { it.copy(explicitSubtitleChoice = "OFF") }

            repository.clearProgress()

            val reopened = repository.open(videoB, ResumePolicy.DIRECT_RESUME)
            assertEquals(ResumeDecision.StartFromZero, reopened.decision)
            assertEquals("OFF", reopened.memory.explicitSubtitleChoice)
        }

    /** 数据库同时存在零进度、观看中途和已播完三条记录时，活跃进度流仅返回观看中途的条目。 */
    @Test
    fun activeProgress_mixedZeroInProgressAndCompleted_emitsOnlyInProgressMap() =
        runTest {
            val completedVideo = MediaSource.LanVideo("server-a", "C/movie.mkv", "movie.mkv", ContentSignature(600L, 200L))
            repository.open(videoB, ResumePolicy.DIRECT_RESUME)
            val inProgressSession = repository.open(videoA, ResumePolicy.DIRECT_RESUME)
            repository.save(inProgressSession, positionMs = 1_500L, durationMs = 6_000L)
            val completedSession = repository.open(completedVideo, ResumePolicy.DIRECT_RESUME)
            repository.save(completedSession, positionMs = 6_000L, durationMs = 6_000L, completed = true)

            val active = repository.activeProgress.first()

            val expected = StoredWatchProgress(1_500L, 6_000L, videoA.signature, completed = false)
            assertEquals(mapOf(videoA.mediaKey to expected), active)
        }
}

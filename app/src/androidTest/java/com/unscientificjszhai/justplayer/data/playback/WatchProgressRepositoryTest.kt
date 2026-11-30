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
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** 验证媒体进度与单文件偏好按来源独立保存，并检查更换文件、播完和清除后的状态。 */
@RunWith(AndroidJUnit4::class)
class WatchProgressRepositoryTest {
    /** 为同名文件保存进度与关闭字幕偏好，检查不同路径或服务器互相隔离，替换文件会清零，过期写入与播完后的写入不会恢复旧进度。 */
    @Test
    fun sameNamesStayIndependent_andStaleWritesCannotUndoReplacementOrNaturalCompletion() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
            try {
                val repo = WatchProgressRepository(db)
                val a = MediaSource.LanVideo("server-a", "A/movie.mkv", "movie.mkv", ContentSignature(400, 123))
                val b = a.copy(relativePath = "B/movie.mkv")
                val policy = ResumePolicy.DIRECT_RESUME
                val first = repo.open(a, policy)
                repo.save(first, 3200, 4400)
                repo.remember(first) { it.copy(explicitSubtitleChoice = "off") }
                assertEquals(ResumeDecision.StartFromZero, repo.open(b, policy).decision)
                assertEquals(ResumeDecision.StartFromZero, repo.open(a.copy(serverId = "server-b"), policy).decision)
                val reopened = repo.open(a, policy)
                assertEquals(ResumeDecision.AutoResume(3200), reopened.decision)
                assertEquals("off", reopened.memory.explicitSubtitleChoice)
                val replaced = a.copy(signature = ContentSignature(800, 123))
                val replacement = repo.open(replaced, policy)
                assertEquals(ResumeDecision.StartFromZero, replacement.decision)
                assertEquals(PerMediaMemory(), replacement.memory)
                repo.save(reopened, 4310, 4410)
                repo.save(replacement, 1700, 4000)
                repo.save(replacement, 4000, 4000, completed = true)
                repo.save(replacement, 3900, 4000)
                assertEquals(ResumeDecision.StartFromZero, repo.open(replaced, policy).decision)
                val other = repo.open(b, policy)
                repo.save(other, 280, 700)
                repo.remember(other) { it.copy(explicitSubtitleChoice = "OFF") }
                repo.clearProgress()
                val cleared = repo.open(b, policy)
                assertEquals(ResumeDecision.StartFromZero, cleared.decision)
                assertEquals("OFF", cleared.memory.explicitSubtitleChoice)
                val changed = b.copy(signature = ContentSignature(777, 123))
                assertEquals(PerMediaMemory(), repo.open(changed, policy).memory)
                val precise = b.copy(signature = ContentSignature(777, 40123))
                val fine = repo.open(precise, policy)
                repo.save(fine, 150, 700)
                val coarse = b.copy(signature = ContentSignature(-1, 40000))
                val reindexed = repo.open(coarse, policy)
                assertEquals(ResumeDecision.AutoResume(150), reindexed.decision)
                repo.save(reindexed, 200, 700)
                val sameSecond = b.copy(signature = ContentSignature(777, 40456))
                assertEquals(ResumeDecision.StartFromZero, repo.open(sameSecond, policy).decision)
            } finally {
                db.close()
            }
        }
}

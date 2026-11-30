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
                repo.clearProgress()
                assertEquals(ResumeDecision.StartFromZero, repo.open(b, policy).decision)
            } finally {
                db.close()
            }
        }
}

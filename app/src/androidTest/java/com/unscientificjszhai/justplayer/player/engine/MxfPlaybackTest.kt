package com.unscientificjszhai.justplayer.player.engine

import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import android.util.Base64
import android.view.Gravity
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.net.toUri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlin.time.Duration.Companion.milliseconds

/** 验证纯 LGPL-2.1 `libavformat` 兜底解复用器可正常播放本地与在线顺序流 MXF 视频并报告容器元数据。 */
class MxfPlaybackTest {
    /** 本地打开纯亮绿色 MPEG-2 + PCM 16bit MXF 样片，验证播放推进、绿色非黑画面及媒体信息显示标准 MXF 容器。 */
    @Test
    fun localMxfVideo_playsNonBlackFramesAndReportsMxfContainerInMediaInfo() {
        val env = PlaybackTestEnvironment()
        val sample = writeMxfSample(env.context.cacheDir, "local-sample.mxf")
        val source =
            MediaSource.LocalVideo(
                mediaKey = "test://synthetic/local-mxf",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = sample.toUri().toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = 2_000L,
            )
        try {
            verifyMxfPlayback(env.context, env.remote, source, expectedInfo = "MXF (application/mxf)")
        } finally {
            sample.delete()
        }
    }

    /** 以不支持随机定位的在线顺序流打开 MXF 样片，验证 `FfmpegContainerExtractor` 在非可定位模式下仍可顺畅起播并出画。 */
    @Test
    fun sequentialUnseekableLanMxfVideo_playsNonBlackFrames() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sample = writeMxfSample(context.cacheDir, "lan-sequential-sample.mxf")
        val remote =
            object : LanFileBrowserRepository {
                override suspend fun list(
                    serverId: String,
                    relativePath: String,
                ): List<LanRemoteNode> = emptyList()

                override suspend fun open(
                    serverId: String,
                    file: LanRemoteNode,
                ): RandomAccessRemoteStream =
                    object : RandomAccessRemoteStream {
                        override val totalLengthBytes: Long = sample.length()
                        override val isExactSeekSupported: Boolean = false

                        override fun openAt(byteOffset: Long): InputStream {
                            val stream = sample.inputStream()
                            var remaining = byteOffset
                            while (remaining > 0) {
                                val skipped = stream.skip(remaining)
                                if (skipped <= 0) {
                                    if (stream.read() < 0) break
                                    remaining--
                                } else {
                                    remaining -= skipped
                                }
                            }
                            return stream
                        }
                    }
            }
        val source =
            MediaSource.LanVideo(
                serverId = "mxf-sequential-fixture",
                relativePath = sample.name,
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
            )
        try {
            verifyMxfPlayback(context, remote, source, expectedInfo = "MXF (application/mxf)")
        } finally {
            sample.delete()
        }
    }

    private fun verifyMxfPlayback(
        context: android.content.Context,
        remote: LanFileBrowserRepository,
        source: MediaSource,
        expectedInfo: String,
    ) {
        val hostIntent = Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
        ActivityScenario.launch<PlayerActivity>(hostIntent).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val root = FrameLayout(host)
                video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                val params = FrameLayout.LayoutParams(480, 384, Gravity.CENTER)
                root.addView(video, params)
                root.addView(subtitles, params)
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(context, Dispatchers.IO, remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
                    val playing =
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING &&
                                    it.videoWidth > 0 &&
                                    (it.confirmedPositionMs ?: 0L) >= 150L
                            }
                        }
                    assertEquals(160, playing.videoWidth)
                    assertEquals(128, playing.videoHeight)
                    val info = withContext(Dispatchers.Main) { engine.mediaInfo() }
                    assertTrue("媒体信息应包含标准 MXF 容器格式，实际：\n$info", info.contains(expectedInfo))

                    var rgb = Triple(0, 0, 0)
                    val deadline = SystemClock.elapsedRealtime() + 6_000L
                    while (SystemClock.elapsedRealtime() < deadline) {
                        rgb = sampleCenterRgb(video)
                        if (rgb.second > 120 && rgb.second > rgb.first + 50 && rgb.second > rgb.third + 40) break
                        delay(60.milliseconds)
                    }
                    assertTrue(
                        "MXF 样片播放画面应呈现亮绿色而非黑屏，实际 rgb=$rgb",
                        rgb.second > 120 && rgb.second > rgb.first + 50 && rgb.second > rgb.third + 40,
                    )
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    private suspend fun sampleCenterRgb(video: SurfaceView): Triple<Int, Int, Int> {
        val point = IntArray(2)
        val size = IntArray(2)
        withContext(Dispatchers.Main) {
            video.getLocationOnScreen(point)
            size[0] = video.width
            size[1] = video.height
        }
        val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        return try {
            val cx = (point[0] + size[0] / 2).coerceIn(0, screenshot.width - 1)
            val cy = (point[1] + size[1] / 2).coerceIn(0, screenshot.height - 1)
            val pixel = screenshot.getPixel(cx, cy)
            Triple(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
        } finally {
            screenshot.recycle()
        }
    }

    private fun writeMxfSample(
        cacheDir: File,
        fileName: String,
    ): File {
        val gzBytes = Base64.decode(TINY_GREEN_MXF_GZIP_BASE64, Base64.DEFAULT)
        val output = File(cacheDir, fileName).apply { delete() }
        GZIPInputStream(ByteArrayInputStream(gzBytes)).use { input ->
            output.outputStream().use { out -> input.copyTo(out) }
        }
        return output
    }

    /** 内嵌经过 GZIP 与 Base64 压缩的最小合法 MXF Op1a 样片（160×128 25fps MPEG-2 亮绿色 + 48kHz PCM S16LE 2 秒）。 */
    private companion object {
        private val TINY_GREEN_MXF_GZIP_BASE64 =
            """
            H4sICFcYFmsCA2pwX3Rpbnlfc2FtcGxlLm14ZgDt3W+MHMldxvGq6j8zO7trz3p3vbvHQXxnX+6WC7nN7OmMtbsaI9ac5eOE4yDB
            C7+4SJeQKAk6LEHyAokxx4vIijCOVoJ3vhdegRTyJgbZMiDduwsWL0CKBC94YST8Km+QDIkhwFDV3TvTNVunnvY5wMzv+zndjbu2
            prq6q7q364nVSY+8/KpJtJ7XRmsTq3eV+rrSKlLKqKD4oPy4+jCpbTPWRZt6xhXZ9lS7KDfzOrK7eksP69ntNDr4XpRt/47Otu2P
            jd1qa9vAu0pfVHiq0vL4J1r9bqNtS9+2/x7bbhUDYC1no75lDoakYXTbzha1lZQGSSeuTqNcEruS9KAk1TpO3beicomxY7s1U5Qk
            2pgo21erVNLO6sx6JbZH2wffMsmJhnZTZFuXS9y3tk25JHIlUbnE9XA7Lpckrk5SLmm4Oql37LaP241ynZar0yyXpLadNV0+Utfy
            mvFK7FG8WK7jvqS6By3HOopdB9WuLo1FOytJyv3Rtj+7sddDOxi7ZvCtKHInQ+16Zz61dV73euiO6/ygROcnVZ0ftOx65EreGJ7n
            jTjJSspzI3K1zvujbI/DDL4VN7KGlSl9y05A+62215/U3j2Oaa9l285CuY4bUrVQPquRm6zL/rdsH5cHdWJ3F0ptyUEPtStxh9E9
            +Fac7X1WqY2DcU9cy67OxmAsXCV3FBumVJJdKRtx+ShcWWduUCc/CNWZH/THdtm13Bn2RydugquOKZe4nXWOH/THfavpSpJSHZ2V
            xOUSN3s7abnE3ZI7jXKJm72dmXLJnCtplktmXUmrXDLvSmbLJUdcyUq5h9nejwzr6OyUddrDY3e/JIzqPOOV2FHtrBUlM1mJvTI6
            i4M6q/l57iyVSrKZ2RnOsfxiUp1jpfOsU1eyPOhhohddnc3St5LInY3N8pnP5sZms1RHu4twszxeWcubjVJ/sit3szwWkeviZnm8
            IldpMy3v3e1r52Dvsb0ks4Z2okGfbYk7iTvDlvNLR+00hnV0/i1daifb185wXyb/Xd4d3FfttZxmJQdzNcmuHXs6uvPDEvegYEuS
            QctpNjFVNy3dtbJ7Qrc5qOMuMFcyuM+7ErezbqtUkl0FPTWcP7ZpO+16kVdiK/Vir8Q21Eu9EnsZ9BpeiT2KXtMrsZfBzkzprOZn
            vlUqyQ7s8GOI+uvp+v3/Gff733lFXb233VLtb39r99QrL7z5wTf7ajb/xa+aB9/YSux9PNpqKDeb9FaqVt2ne74rfWsuqxl5ZfNZ
            2czgOXDwfLjVUj/7pM+IW7PDnvnHsqGufnfkWLJebc8cKtPbWh1Rv2D/+Yp6R31O/Zp7bLAPuL+kLqpPqc+qE+pN9Zvqa/YnV9zj
            g2qprmpnD0n20UEtqdfUpvqkrfla9t8N+499FFDPql+03/0t9Xn7/Zds7c/ab39VfVH9ulp3DxjlXqz/le2H2U6Hx7LdKO/FP7JV
            dXnkwLJTu6btbvLn9vLPsmuztO1+rtdMcNjah3f2mrr6jZG96fyJRJ1IW8XzmP1NsPj2d3qX9n7j1T+2nyr/g31GGR7Qblz6czQc
            8FK7MyM9ddt6ZNv4vdtSF0c6lzVyXuez83ycfdrHlWzna67sjdJcPu/P0PTw4R89tIOskr0xDKax/SWX3dvMsOGOvVGEzm98eAdL
            6o2RHcTj7GBZD4/CPpwbtbYcKa3GOTu6ODvmCc6OHufs6JHOmzHPTnR4BwvqyyM7iMbZwbHS2Vmonqh6weRnZJzTZ4rTFz3B6TPj
            nD4zenRm/NNnxjl9lTt4wtMX+Ts/ra6+N7L37N4zxp1DP8GdIxrZjke2k9e1953G4WtxV7010uGs0kZpgDfiwakb/A7qhm+8R0Zu
            Z0cOT+/wDIs+wu0rGmeGRR/h9hWNc/uKfoy3r7h8+1q2D4M1zk48ztmJP8LtKx7n+ovr3r6qHuKK62/k9H3aBWYnR/afTcqNND+D
            HzKxBw9fnSir914nb7/XSYrtuNjO27FryeJzpvh5s/h5qyifzT8385Frbha3281m8WnHPt1suCtoM2+6vZnv6vub+S7+qTNnz3dn
            PntCcRdafHDsnSPZMbhH97gzPK+RXTMaNwA9V1d/7/1ew15PPTfJerH7T2qbmes1XWPjzLqkfNc/bldbNWZdMs6sSz7CXT8ZZ9Yl
            de/6TzbrXnfroy8FZp0uZl2Uz7q/6I3MusEj/o5RWu9Ew0o7xVpjJx+C9k7LjprZcZNNf3Vk9yfV+ZF9Z8+0L47xO6db7KabDh8G
            RtZ9fzfd+W8Uyv9XPyT//1Ca/H8Sxz9y4Zwb/zOX4/L/jDMYjkOuBhv7+YPGjLaNnXy3+sILjPMXGJn/vfF3l6kbMvcwZc/9TXsJ
            326p3mK//8DePPWfL13Ll/z6rr0nn81+BR3tP3Y/ud5/9HP2Fq314r29/Ud3Hp5ev7B7eX994crerXP3L91YObzpvm5q1Y5q1Y5r
            1U5q1U5r1W7Uqt0cv3bg99KZpzL+7rHmXXWUiwIAAAAAICcT8RfY/zDNxxrO/3R1/qdDjZH/Tdxc9/I/dSFL+H6l/6Oei/iufqyI
            +I6984HL7vKPKP+I848k/0jzj0b+0bQfgZH9fc75/9fxJ/8DAAAAAIhbE4vP/0x1/mdCjZH/TdxcD+V/f0j+J238yf8AAAAAAOLW
            xOLzv6g6/4tCjZH/TdxcD+V/f0/+J238yf8AAAAAAOLWxOLzv7g6/4tDjZH/TdxcD+R/eoX8T9r4k/8BAAAAAMSticXnf0l1/peE
            GiP/m7i5Hsr/eP+fuPEn/wMAAAAAiFsTi8//0ur8Lw01Rv43cXM9lP/x/j9x40/+BwAAAAAQtyYWn/81qvO/Rqgx8r+Jm+uh/I/3
            /4kbf/I/AAAAAIC4NbH4/K9Znf81Q42R/03cXA/kf4b3/4kbf/I/AAAAAIC4NbH4/G+mOv+bCTVG/jdxcz2U//H+P3HjT/4HAAAA
            ABC3Jhaf/7Wq8792qDHyv4mb66H8j/f/iRt/8j8AAAAAgLg1sfj8b7Y6/1sINUb+N3FzPZT/8f4/ceNP/gcAAAAAELcmFp//zVXn
            f8dCjZH/Tdxc9/I/fVMpfbuleov9/oO2iwCXrqls9PVd1XT/l89242j/sfvJ9X4RDi7e29t/dOfh6fULu5f31xeu7N06d//SjZXD
            m2ddhlirdlSrdlyrdlKrdlqrdqNW7eb4tQO3pzNPZfzJ/wAAAAAA4jIR8fnffHX+txhqjPxv4uZ64O//Kd7/J278yf8AAAAAAOLW
            xOLzvyPV+d9SqDHyv4mb66H8j/f/iRt/8j8AAAAAgLg1sfj872h1/rccaoz8b+Lmeij/4/1/4saf/A8AAAAAIG5NLD7/a1fnf8dD
            jZH/TdxcD+R/eoX8T9r4k/8BAAAAAMSticXnfwvV+d9KqDHyv4mb66H8j/f/iRt/8j8AAAAAgLg1sfj871h1/rcaaoz8b+Lmeij/
            4/1/4saf/A8AAAAAIG5NLD7/W6zO/9ZCjZH/TdxcD+V/vP9P3PiT/wEAAAAAxK2Jxed/S9X534lQY+R/EzfXA/mf4f1/4saf/A8A
            AAAAIG5NLD7/W67O/54LNUb+N3FzPZT/8f4/ceNP/gcAAAAAELcmFp//Ha/O/54PNUb+N3FzPZT/8f4/ceNP/gcAAAAAELcmFp//
            rVTnfydDjZH/TdxcD+V/vP9P3PiT/wEAAAAAxK2Jxed/q9X536lQY+R/EzfXvfxP31RK326p3mK//6DtIsClayobfX1XNefcp1JH
            +4/dT673i3Bw8d7e/qM7D0+vX9i9vL++cGXv1rn7l26sHN486zLEWrWjWrXjWrWTWrXTWrUbtWo3x68duD2deSrjT/4HAAAAABCX
            iYjP/9aq8z+lA42R/03cXA/8/T/F+//EjT/5HwAAAABA3JpYfP73THX+p8n/pmKuh/I/3v8nbvzJ/wAAAAAA4tbE4vO/n6jO/wz5
            31TM9VD+x/v/xI0/+R8AAAAAQNyaWHz+92x1/heR/03FXA/kf3qF/E/a+JP/AQAAAADErYnF538/WZ3/xeR/UzHXQ/kf7/8TN/7k
            fwAAAAAAcWti8fnfT1Xnfwn531TM9VD+x/v/xI0/+R8AAAAAQNyaWHz+97Hq/C8l/5uKuR7K/3j/n7jxJ/8DAAAAAIhbE4vP/05U
            538N8r+pmOuB/M/w/j9x40/+BwAAAAAQtyYWn/89V53/Ncn/pmKuh/I/3v8nbvzJ/wAAAAAA4tbE4vO/56vzvxnyv6mY66H8j/f/
            iRt/8j8AAAAAgLg1sfj872R1/tcm/5uKuR7K/3j/n7jxJ/8DAAAAAIhbE4vP/05V538L5H9TMde9/E/fVErfbqneYr//oO0iwKVr
            KhtofVc1X+i5dFAd7T92P7neL8LBxXt7+4/uPDy9fmH38v76wpW9W+fuX7qxcnjzrMsQa9WOatWOa9VOatVOa9Vu1KrdHL924PZ0
            5qmMP/kfAAAAAEBcJiI+/3uhOv87Rv43FXM98Pf/FO//Ezf+5H8AAAAAAHFrYvH538er879F8r+pmOuh/I/3/4kbf/I/AAAAAIC4
            NbH4/O/F6vxvifxvKuZ6KP/j/X/ixp/8DwAAAAAgbk0sPv97qTr/Wyb/m4q5Hsj/9Ar5n7TxJ/8DAAAAAIhbE4vP/9ar87/j5H9T
            MddD+R/v/xM3/uR/AAAAAABxa2Lx+d9PV+d/K+R/UzHXQ/kf7/8TN/7kfwAAAAAAcWti8fnfy9X53yr531TM9VD+x/v/xI0/+R8A
            AAAAQNyaWHz+94nq/G+N/G8q5nog/zO8/0/c+JP/AQAAAADErYnF538/U53/nSD/m4q5Hsr/eP+fuPEn/wMAAAAAiFsTi8//Plmd
            /z1H/jcVcz2U//H+P3HjT/4HAAAAABC3Jhaf/71Snf89T/43FXM9lP/x/j9x40/+BwAAAAAQtyYWn/9tVOd/J8n/pmKue/mfvqmU
            vt1SvcV+/0HbRYBL11Q20Pquar7cc+mgOtp/7H5yvV+Eg4v39vYf3Xl4ev3C7uX99YUre7fO3b90Y+Xw5lmXIdaqHdWqHdeqndSq
            ndaq3ahVuzl+7cDt6cxTGX/yPwAAAACAuExEfP73qer87xT531TM9cDf/1O8/0/c+JP/AQAAAADErYnF5X9G6zh2x/p1pVWklMkr
            xMWnWh3ZPpCFhWa0zVgXbeoZV2TbU+2i3GSBYvyWHtaz22mkRgPHQHp0kdn5Yxj/zxRj1Xb5b/SV7ZZqf/tbu6deeeHND77ZzwOh
            7qxq2o81+6/uzmV/znTnB3/udJN8MnTT7NN0G9mn7jaV1t0Z9UwxEdLh7o3K/2pht2V+4Jqw/9rdve/Nrv7z+R+X8s3/LjZfyjf/
            q9jczjf/s9i8mG/+qNh8O9/8j2Lza/nmvxeb38g3Hxeb7+WbPyw2/yzf/EGx+d1889+KzX8sLoGiz//i9VnHXp/1qtdn/Qmvz/qs
            12f9y16fs0h82Gf9216f9R94fda3vD7ru16f9d94fdYP/D7/q9dn0/T6bJ71+mw2vD6bXa/P5le9Ppsve302Pa/PZs/rs/kTr8/m
            L70+m7/1+mz+2e/zY6/P0ZzX5+iE1+foVa/P0Xmvz9Flr8/RO16fo9/z+hz9kdfn6E+9Pkfve32OvpdtBn7ZfOn/6v6/oLOrqkx7
            N//hL4Az/wM/xX60OQgEAA==
            """.trimIndent()
    }
}

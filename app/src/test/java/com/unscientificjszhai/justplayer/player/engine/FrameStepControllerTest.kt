package com.unscientificjszhai.justplayer.player.engine

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 用可控的呈现时间戳序列验证双向步进顺序与不可定位来源的处理。 */
class FrameStepControllerTest {
    /**
     * 按给定的微秒时间戳提供模拟样本，记录控制器提交的渲染目标及定位模式。
     *
     * @param pts 按呈现顺序排列的帧时间戳，单位为微秒。
     * @param canStep 此媒体是否允许精确步进。
     */
    private class Backend(
        private val pts: List<Long>,
        override val canStep: Boolean = true,
    ) : FrameStepBackend {
        val seeks = mutableListOf<Pair<Long, Boolean>>()
        val frameSeeks = mutableListOf<FrameTimestampKey>()
        override val durationUs get() = pts.last() + 16_667

        override suspend fun samples(
            start: Long,
            end: Long,
        ) = pts.filter { it in start until end }.reversed()

        override suspend fun render(
            target: Long,
            next: Long?,
            fast: Boolean,
        ): Boolean {
            seeks.add(target to fast)
            return true
        }

        override suspend fun renderFrame(
            target: FrameTimestampKey,
            next: FrameTimestampKey?,
            fast: Boolean,
        ): Boolean {
            frameSeeks.add(target)
            return super.renderFrame(target, next, fast)
        }
    }

    /** 对间隔不均的帧序列走到末尾再逐帧返回，确认目标按呈现顺序相邻、首尾给出方向性限制，并始终使用精确定位。 */
    @Test fun variableIntervalsAndGopBoundaries_stepInPresentationOrderInBothDirections() =
        runTest {
            val pts = listOf(0L, 41_667L, 83_333L, 100_000L, 116_667L, 1_000_000L, 1_033_333L)
            val backend = Backend(pts)
            val controller = FrameStepController(backend)
            val forward = FrameStepDirection.FORWARD
            val back = FrameStepDirection.BACKWARD
            controller.showAt(0)
            assertEquals(FrameStepResult.Unavailable(back, FrameStepUnavailableReason.AT_FIRST_FRAME), controller.step(back))
            for (target in pts.drop(1)) {
                assertEquals(target, (controller.step(forward) as FrameStepResult.Success).presentedPtsUs)
            }
            assertEquals(FrameStepResult.Unavailable(forward, FrameStepUnavailableReason.AT_LAST_FRAME), controller.step(forward))
            for (target in pts.dropLast(1).reversed()) {
                assertEquals(target, (controller.step(back) as FrameStepResult.Success).presentedPtsUs)
            }
            assertEquals(pts + pts.dropLast(1).reversed(), backend.seeks.map { it.first })
            assertFalse(backend.seeks.any { it.second })
        }

    /** 在长静帧的中途首次暂停，前后分别步进时均从仍在显示的长帧移至相邻帧。 */
    @Test fun firstStepInsideLongHeldFrame_anchorsToDisplayedSampleInBothDirections() =
        runTest {
            val backend = Backend(listOf(0L, 100_000L, 1_100_000L, 1_200_000L, 2_000_000L))
            val controller = FrameStepController(backend)
            controller.showAt(900_000)
            val forward = controller.step(FrameStepDirection.FORWARD) as FrameStepResult.Success
            assertEquals(1_100_000L, forward.presentedPtsUs)
            controller.reset()
            controller.showAt(900_000)
            val backward = controller.step(FrameStepDirection.BACKWARD) as FrameStepResult.Success
            assertEquals(0L, backward.presentedPtsUs)
        }

    /** 暂停时刻离未来样本仅一微秒也应先呈现覆盖它的帧，清除锚点后禁止直接猜测步进。 */
    @Test fun firstStepRequiresDisplayedAnchor_evenWhenPauseClockAlmostReachesNextFrame() =
        runTest {
            val backend = Backend(listOf(0, 33_333L, 66_667L, 100_000L))
            val controller = FrameStepController(backend)
            val forward = FrameStepDirection.FORWARD
            controller.showAt(66_666)
            assertEquals(33_333L, controller.presented)
            assertEquals(66_667L, (controller.step(forward) as FrameStepResult.Success).presentedPtsUs)
            controller.reset()
            assertEquals(
                FrameStepResult.Unavailable(forward, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED),
                controller.step(forward),
            )
        }

    /** 让后端声明不支持步进，确认前后两个方向均报告流不可定位，且没有发出定位请求。 */
    @Test fun restrictedStream_blocksEachDirectionWithoutIssuingAnySeek() =
        runTest {
            val backend = Backend(listOf(0L, 500L), false)
            val controller = FrameStepController(backend)
            FrameStepDirection.entries.forEach { dir ->
                assertEquals(FrameStepResult.Unavailable(dir, FrameStepUnavailableReason.STREAM_NOT_SEEKABLE), controller.step(dir))
            }
            assertEquals(emptyList<Pair<Long, Boolean>>(), backend.seeks)
        }

    /**
     * 测试场景：媒体包含多个相同呈现时间戳（Duplicate PTS）但画面不同的连续视频帧。
     * 触发操作：绑定首帧锚点后连续向前步进至尾帧，再连续向后步进回到首帧。
     * 预期结果：控制器按 `(ptsUs, occurrenceIndex)` 稳定区分同时间戳的每一帧，前后双向完整遍历零跳过、零卡死。
     */
    @Test fun duplicateTimestamps_stepsDistinguishedByOccurrenceOrderInBothDirections() =
        runTest {
            val pts = listOf(0L, 33_333L, 33_333L, 33_333L, 66_667L)
            val expectedForward =
                listOf(
                    FrameTimestampKey(33_333L, 0),
                    FrameTimestampKey(33_333L, 1),
                    FrameTimestampKey(33_333L, 2),
                    FrameTimestampKey(66_667L, 0),
                )
            val expectedBackward =
                listOf(
                    FrameTimestampKey(33_333L, 2),
                    FrameTimestampKey(33_333L, 1),
                    FrameTimestampKey(33_333L, 0),
                    FrameTimestampKey(0L, 0),
                )
            val backend = Backend(pts)
            val controller = FrameStepController(backend)
            val anchor = controller.bindInitialAnchor(0L) as FrameStepResult.Success
            assertEquals(0L, anchor.presentedPtsUs)
            assertEquals(0, anchor.occurrenceIndex)

            for (expected in expectedForward) {
                val res = controller.step(FrameStepDirection.FORWARD) as FrameStepResult.Success
                assertEquals(expected.ptsUs, res.presentedPtsUs)
                assertEquals(expected.occurrenceIndex, res.occurrenceIndex)
            }
            assertEquals(
                FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.AT_LAST_FRAME),
                controller.step(FrameStepDirection.FORWARD),
            )
            for (expected in expectedBackward) {
                val res = controller.step(FrameStepDirection.BACKWARD) as FrameStepResult.Success
                assertEquals(expected.ptsUs, res.presentedPtsUs)
                assertEquals(expected.occurrenceIndex, res.occurrenceIndex)
            }
            assertEquals(
                FrameStepResult.Unavailable(FrameStepDirection.BACKWARD, FrameStepUnavailableReason.AT_FIRST_FRAME),
                controller.step(FrameStepDirection.BACKWARD),
            )
            assertEquals(expectedForward + expectedBackward, backend.frameSeeks)
        }
}

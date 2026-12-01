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
}

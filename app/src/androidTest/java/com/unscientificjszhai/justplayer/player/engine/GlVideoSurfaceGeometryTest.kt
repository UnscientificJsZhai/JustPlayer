package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** 验证 OpenGL 视频渲染管线的目标矩形与视口裁剪几何计算。 */
@RunWith(AndroidJUnit4::class)
class GlVideoSurfaceGeometryTest {
    /** 验证 GlVideoSurfaceManager 拉伸画幅、缩放倍率与越界视口裁剪几何计算精确对齐。 */
    @Test
    fun surfaceGeometry_stretchesFitScreenAndClipsZoomedSource() {
        val stretched = GlVideoSurfaceManager.computeDestinationRect(2400, 1080, 1920, 1080, VideoScaleMode.FIT_SCREEN)
        assertEquals(Rect(0, 0, 2400, 1080), stretched)

        val zoomed = GlVideoSurfaceManager.computeDestinationRect(1000, 1000, 1000, 1000, VideoScaleMode.BEST_FIT, zoom = 2f)
        assertEquals(Rect(-500, -500, 1500, 1500), zoomed)

        val (clippedSrc, clippedDst) =
            GlVideoSurfaceManager.clipGeometryToViewport(Rect(0, 0, 1000, 1000), zoomed, 1000, 1000)
        assertEquals(Rect(0, 0, 1000, 1000), clippedDst)
        assertEquals(Rect(250, 250, 750, 750), clippedSrc)
    }
}

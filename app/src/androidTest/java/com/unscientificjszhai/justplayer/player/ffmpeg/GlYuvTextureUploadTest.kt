package com.unscientificjszhai.justplayer.player.ffmpeg

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/**
 * 单组件插桩单元测试：在真实离屏 EGL14 OpenGL ES 2 上下文中验证 [FfmpegLibrary.uploadYuvPlaneBufferToGlTexture]
 * 的 `glTexImage2D` 首次分配与 `glTexSubImage2D` 同规格复用路径无 GL 错误，且分辨率/位深切换正确重分配。
 */
@RunWith(AndroidJUnit4::class)
class GlYuvTextureUploadTest {
    /**
     * 测试场景：在离屏 EGL ES 2 上下文中连续上传 8-bit 1080p 与 10-bit 4K YUV 平面纹理并触发格式与尺寸切换。
     * 触发操作：创建三平面 2D 纹理，借助 [YuvTextureUploadState] 依次上传同规格帧、切换至 10-bit 4K 帧及重置状态后再上传。
     * 预期结果：首次与规格变更/重置后走 `ALLOCATE`（`glTexImage2D`），同规格后续帧走 `SUB_IMAGE`（`glTexSubImage2D`），全程 `glGetError()` 为 `GL_NO_ERROR`。
     */
    @Test
    fun uploadYuvPlaneBufferToGlTexture_reusesSubImageWithoutGlErrors() {
        withOffscreenEglContext {
            val textures = IntArray(3)
            GLES20.glGenTextures(3, textures, 0)
            try {
                textures.forEach { texId ->
                    assertNotEquals(0, texId)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                }
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)

                val state = YuvTextureUploadState()
                val buf8Bit = ByteBuffer.allocateDirect(64 * 36)
                val buf10Bit = ByteBuffer.allocateDirect(128 * 72 * 2)

                val firstMode =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        planeIndex = 0,
                        textureId = textures[0],
                        glFormat = GLES20.GL_LUMINANCE,
                        width = 64,
                        height = 36,
                        buffer = buf8Bit,
                        textureState = state,
                    )
                assertEquals(YuvPlaneUploadMode.ALLOCATE, firstMode)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())

                val secondMode =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        planeIndex = 0,
                        textureId = textures[0],
                        glFormat = GLES20.GL_LUMINANCE,
                        width = 64,
                        height = 36,
                        buffer = buf8Bit,
                        textureState = state,
                    )
                assertEquals(YuvPlaneUploadMode.SUB_IMAGE, secondMode)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())

                val switchedFormatMode =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        planeIndex = 0,
                        textureId = textures[0],
                        glFormat = GLES20.GL_LUMINANCE_ALPHA,
                        width = 128,
                        height = 72,
                        buffer = buf10Bit,
                        textureState = state,
                    )
                assertEquals(YuvPlaneUploadMode.ALLOCATE, switchedFormatMode)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())

                val reused10BitMode =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        planeIndex = 0,
                        textureId = textures[0],
                        glFormat = GLES20.GL_LUMINANCE_ALPHA,
                        width = 128,
                        height = 72,
                        buffer = buf10Bit,
                        textureState = state,
                    )
                assertEquals(YuvPlaneUploadMode.SUB_IMAGE, reused10BitMode)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())

                state.reset()
                val afterResetMode =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        planeIndex = 0,
                        textureId = textures[0],
                        glFormat = GLES20.GL_LUMINANCE_ALPHA,
                        width = 128,
                        height = 72,
                        buffer = buf10Bit,
                        textureState = state,
                    )
                assertEquals(YuvPlaneUploadMode.ALLOCATE, afterResetMode)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
            } finally {
                GLES20.glDeleteTextures(3, textures, 0)
            }
        }
    }

    private fun withOffscreenEglContext(block: () -> Unit) {
        val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertNotEquals(EGL14.EGL_NO_DISPLAY, display)
        val version = IntArray(2)
        assertTrue(EGL14.eglInitialize(display, version, 0, version, 1))
        val configAttribs =
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        assertTrue(EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0))
        val config = checkNotNull(configs[0])
        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val context: EGLContext = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        assertNotEquals(EGL14.EGL_NO_CONTEXT, context)
        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val surface: EGLSurface = EGL14.eglCreatePbufferSurface(display, config, pbufferAttribs, 0)
        assertNotEquals(EGL14.EGL_NO_SURFACE, surface)
        try {
            assertTrue(EGL14.eglMakeCurrent(display, surface, surface, context))
            block()
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }
}

package com.unscientificjszhai.justplayer

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 验证设备插桩使用的是 JustPlayer 应用上下文。
 *
 * 参见 [Android 测试文档](http://d.android.com/tools/testing)。
 */
@RunWith(AndroidJUnit4::class)
class ExampleInstrumentedTest {
    /** 读取被测应用的上下文，确认包名与 JustPlayer 的应用标识一致。 */
    @Test
    fun useAppContext() {
        // Context of the app under test.
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.unscientificjszhai.justplayer", appContext.packageName)
    }
}

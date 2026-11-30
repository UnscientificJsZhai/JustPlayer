package com.unscientificjszhai.justplayer

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 用基本算术断言验证本地 JUnit 测试能够运行。
 *
 * 参见 [Android 测试文档](http://d.android.com/tools/testing)。
 */
class ExampleUnitTest {
    /** 计算两个整数 2 的和，并断言结果等于 4。 */
    @Test
    fun addition_isCorrect() {
        assertEquals(4, 2 + 2)
    }
}

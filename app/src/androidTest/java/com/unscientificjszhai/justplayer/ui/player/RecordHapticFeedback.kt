package com.unscientificjszhai.justplayer.ui.player

import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView

/**
 * 记录播放器请求的系统触感，避免测试依赖设备的振动设置。
 *
 * @param feedback 按触发顺序收集系统触感常量的可变列表。
 * @param content 需要置于替身宿主视图下测量的界面内容。
 */
@Composable
internal fun RecordHapticFeedback(feedback: MutableList<Int>, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val view =
        remember(context, feedback) {
            // Material 按钮需要 ViewGroup 承载按压波纹。
            object : FrameLayout(context) {
                override fun performHapticFeedback(feedbackConstant: Int): Boolean = feedback.add(feedbackConstant)

                override fun performHapticFeedback(feedbackConstant: Int, flags: Int): Boolean = feedback.add(feedbackConstant)
            }
        }
    CompositionLocalProvider(LocalView provides view, content = content)
}

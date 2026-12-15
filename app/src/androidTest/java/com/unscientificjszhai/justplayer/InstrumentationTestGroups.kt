package com.unscientificjszhai.justplayer

/** 需要实际解码播放视频的用例，由手动工作流准备样片并执行，包含在设备上编码的样片。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
internal annotation class RequiresVideoPlayback

/** 需要显式配置外部局域网服务的用例，不在通用 CI 模拟器上运行。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
internal annotation class RequiresLanEndpoint

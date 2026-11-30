package com.unscientificjszhai.justplayer.domain.model

private val videoExtensions =
    setOf(
        "mp4",
        "m4v",
        "mkv",
        "webm",
        "mov",
        "avi",
        "wmv",
        "flv",
        "mpeg",
        "mpg",
        "ts",
        "m2ts",
        "3gp",
        "ogv",
        "vob",
        "m2v",
        "asf",
        "mxf",
    )

/**
 * 按文件名的扩展名判断其是否属于支持展示的视频格式。
 *
 * @param name 待识别的文件名。
 * @return 扩展名属于视频格式集合时为真。
 */
fun isVideoFileName(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in videoExtensions

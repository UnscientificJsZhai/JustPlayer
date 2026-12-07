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

private val audioTrackExtensions =
    setOf(
        "mp3",
        "aac",
        "m4a",
        "flac",
        "wav",
        "ogg",
        "oga",
        "opus",
        "mka",
        "ac3",
        "eac3",
        "dts",
        "dtshd",
        "thd",
        "truehd",
        "wma",
        "amr",
        "ape",
        "alac",
        "aiff",
        "aif",
        "wv",
        "mp2",
    )

/**
 * 按文件名的扩展名判断其是否属于支持展示的视频格式。
 *
 * @param name 待识别的文件名。
 * @return 扩展名属于视频格式集合时为真。
 */
fun isVideoFileName(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in videoExtensions

/**
 * 按文件名的扩展名判断其是否属于支持加载的外挂音轨格式。
 *
 * @param name 待识别的文件名。
 * @return 扩展名属于外挂音轨格式集合时为真。
 */
fun isAudioTrackFileName(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in audioTrackExtensions

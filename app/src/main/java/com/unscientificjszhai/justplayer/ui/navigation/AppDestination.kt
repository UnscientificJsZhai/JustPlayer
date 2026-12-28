package com.unscientificjszhai.justplayer.ui.navigation

import kotlinx.serialization.Serializable

/** 标识可由应用导航图解析的类型安全目的地。 */
sealed interface AppDestination

/** 进入本地视频与局域网媒体来源的首页。 */
@Serializable
data object HomeRoute : AppDestination

/**
 * 定位本地来源中的文件夹。
 *
 * @property bucketKey 本地媒体卷或授权目录对应的来源键。
 * @property currentRelativePath 当前目录在来源中的相对路径。
 * @property title 在文件夹页面显示的标题。
 */
@Serializable
data class LocalFolderRoute(
    val bucketKey: String,
    val currentRelativePath: String,
    val title: String,
) : AppDestination

/**
 * 定位已配置服务器上的目录。
 *
 * @property serverId 已保存服务器的标识。
 * @property remotePath 相对于共享根目录的路径。
 * @property title 在浏览页显示的目录名称。
 */
@Serializable
data class LanFolderRoute(
    val serverId: String,
    val remotePath: String,
    val title: String,
) : AppDestination

/**
 * 使用媒体键打开播放器，可选附带所属播放列表及条目。
 *
 * @property mediaKey 可解析为本地或局域网媒体来源的键。
 * @property playlistId 关联的播放列表主键，独立播放时为负一。
 * @property playlistItemId 当前选播的列表条目标识，未知时为负一。
 */
@Serializable
data class PlayerRoute(
    val mediaKey: String,
    val playlistId: Long = -1L,
    val playlistItemId: Long = -1L,
) : AppDestination

/** 进入独立的已保存播放列表管理页面。 */
@Serializable
data object PlaylistsRoute : AppDestination

/** 进入全局设置的分类列表或宽屏双栏布局。 */
@Serializable
data object SettingsRoute : AppDestination

/**
 * 进入窄屏设置分类详情。
 *
 * @property category 对应设置分类的名称。
 */
@Serializable
internal data class SettingsCategoryRoute(
    val category: String,
) : AppDestination

/** 进入本地目录授权管理页面。 */
@Serializable
data object LocalDirectoriesManageRoute : AppDestination

/** 进入局域网服务器配置管理页面。 */
@Serializable
data object LanServersManageRoute : AppDestination

/** 进入第三方解码器插件管理、信任授权与音频排序页面。 */
@Serializable
data object DecoderPluginsRoute : AppDestination

/** 进入应用关于与基本信息页面。 */
@Serializable
data object AboutRoute : AppDestination

/** 进入开放源代码组件及许可证页面。 */
@Serializable
data object OpenSourceLicensesRoute : AppDestination

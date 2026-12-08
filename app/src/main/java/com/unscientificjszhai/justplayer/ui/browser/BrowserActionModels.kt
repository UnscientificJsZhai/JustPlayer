package com.unscientificjszhai.justplayer.ui.browser

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LocalDirectoryNode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.MediaDetailsInfo
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState

/** 表示文件浏览长按菜单中可执行的操作类型。 */
enum class BrowserMenuAction {
    RENAME,
    MOVE,
    COPY,
    ADD_TO_PLAYLIST,
    MEDIA_INFO,
    DELETE,
}

/** 表示文件浏览页面中被长按选中的条目及其上下文。 */
@Immutable
sealed interface BrowserActionTarget {
    /** 界面弹窗顶部展示的条目名称。 */
    val displayName: String

    /**
     * 获取该条目当前支持的长按菜单操作列表。
     *
     * @return 按菜单展示顺序排列的可用操作列表。
     */
    fun availableActions(): List<BrowserMenuAction>

    /**
     * 首页根目录或本地目录浏览页中的本地视频条目。
     *
     * @property video 选中的本地视频媒体源。
     * @property parentFolder 视频所在的直接父目录标识。
     */
    @Immutable
    data class LocalVideoItem(
        val video: MediaSource.LocalVideo,
        val parentFolder: LocalFolderId,
    ) : BrowserActionTarget {
        override val displayName: String get() = video.displayName

        override fun availableActions(): List<BrowserMenuAction> =
            listOf(
                BrowserMenuAction.RENAME,
                BrowserMenuAction.MOVE,
                BrowserMenuAction.COPY,
                BrowserMenuAction.ADD_TO_PLAYLIST,
                BrowserMenuAction.MEDIA_INFO,
                BrowserMenuAction.DELETE,
            )
    }

    /**
     * 首页或本地目录浏览页中允许管理的本地子目录条目。
     *
     * @property folder 选中的本地目录摘要。
     */
    @Immutable
    data class LocalFolderItem(
        val folder: LocalFolderSummary,
    ) : BrowserActionTarget {
        override val displayName: String get() = folder.title

        override fun availableActions(): List<BrowserMenuAction> =
            listOf(
                BrowserMenuAction.RENAME,
                BrowserMenuAction.MOVE,
                BrowserMenuAction.COPY,
                BrowserMenuAction.DELETE,
            )
    }

    /**
     * 局域网共享目录浏览页中的远程视频条目（只读）。
     *
     * @property video 选中的局域网视频媒体源。
     * @property node 对应的远程目录节点元数据。
     */
    @Immutable
    data class LanVideoItem(
        val video: MediaSource.LanVideo,
        val node: LanRemoteNode,
    ) : BrowserActionTarget {
        override val displayName: String get() = video.displayName

        override fun availableActions(): List<BrowserMenuAction> =
            listOf(
                BrowserMenuAction.MEDIA_INFO,
                BrowserMenuAction.ADD_TO_PLAYLIST,
            )
    }
}

/** 描述文件浏览长按管理流程当前处于哪个弹窗或面板阶段。 */
@Immutable
sealed interface BrowserActiveDialog {
    /**
     * 展示当前条目的长按操作菜单。
     *
     * @property target 被长按的条目目标。
     */
    @Immutable
    data class ActionMenu(
        val target: BrowserActionTarget,
    ) : BrowserActiveDialog

    /**
     * 展示文件或文件夹重命名输入框。
     *
     * @property target 待重命名的目标条目。
     * @property input 用户当前输入的新名称文本。
     * @property submitting 正在执行底层重命名时为真。
     * @property errorRes 名称校验或底层重命名失败的提示文案资源，无错误时为空。
     */
    @Immutable
    data class Rename(
        val target: BrowserActionTarget,
        val input: String,
        val submitting: Boolean = false,
        @get:StringRes val errorRes: Int? = null,
    ) : BrowserActiveDialog

    /**
     * 展示删除文件或文件夹的二次确认对话框。
     *
     * @property target 待永久删除的目标条目。
     * @property submitting 正在执行删除时为真。
     * @property errorRes 删除失败时的提示文案资源，无错误时为空。
     */
    @Immutable
    data class ConfirmDelete(
        val target: BrowserActionTarget,
        val submitting: Boolean = false,
        @get:StringRes val errorRes: Int? = null,
    ) : BrowserActiveDialog

    /**
     * 展示视频文件的属性、容器格式及音视频/字幕轨详情。
     *
     * @property details 已采集的文件与轨道详情快照。
     * @property loadingTracks 正在异步解析容器和轨道元数据时为真。
     */
    @Immutable
    data class MediaInfo(
        val details: MediaDetailsInfo,
        val loadingTracks: Boolean,
    ) : BrowserActiveDialog

    /**
     * 展示将视频添加到已有播放列表或新建播放列表的对话框。
     *
     * @property source 待添加的本地或局域网视频来源。
     * @property submitting 正在写入数据库时为真。
     * @property errorRes 写入失败时的提示文案资源，无错误时为空。
     */
    @Immutable
    data class AddToPlaylist(
        val source: MediaSource,
        val submitting: Boolean = false,
        @get:StringRes val errorRes: Int? = null,
    ) : BrowserActiveDialog

    /**
     * 展示移动或复制的目标目录逐级选择面板。
     *
     * @property target 待移动或复制的本地视频或文件夹。
     * @property mode 移动或复制模式。
     * @property roots 当前可写入的本地存储根列表。
     * @property currentFolder 当前已进入的目录标识；为空时展示 [roots] 列表。
     * @property currentTitle 当前层级展示的目录标题。
     * @property subdirectories 当前目录下的直接子目录列表。
     * @property loading 正在加载当前层级的子目录时为真。
     * @property transferring 正在执行文件或目录移动/复制时为真。
     * @property creatingFolder 是否正在展示内嵌的新建子文件夹输入框。
     * @property newFolderInput 新建子文件夹输入框中的当前文本。
     * @property errorRes 目录创建或文件传输失败的提示文案资源，无错误时为空。
     */
    @Immutable
    data class FolderPicker(
        val target: BrowserActionTarget,
        val mode: FileTransferMode,
        val roots: List<LocalDirectoryNode>,
        val currentFolder: LocalFolderId?,
        val currentTitle: String,
        val subdirectories: List<LocalDirectoryNode> = emptyList(),
        val loading: Boolean = false,
        val transferring: Boolean = false,
        val creatingFolder: Boolean = false,
        val newFolderInput: String = "",
        @get:StringRes val errorRes: Int? = null,
    ) : BrowserActiveDialog

    /**
     * 缺少本地文件写权限时提示用户授予文件管理权限的引导对话框。
     *
     * @property usesLegacyWritePermission Android 10 设备请求传统写存储权限时为真，Android 11+ 跳转所有文件访问权限页时为假。
     */
    @Immutable
    data class PermissionRequired(
        val usesLegacyWritePermission: Boolean,
    ) : BrowserActiveDialog
}

/**
 * 聚合长按管理宿主的状态：当前打开的弹窗以及可供选择的已保存播放列表。
 *
 * @property dialog 当前激活的弹窗状态，未打开任何弹窗时为空。
 * @property playlists 已保存的播放列表摘要，供“添加到播放列表”弹窗展示。
 */
@Immutable
data class BrowserActionsState(
    val dialog: BrowserActiveDialog? = null,
    val playlists: List<PlaylistSummary> = emptyList(),
) : UiState

/** 表示用户在长按菜单及各管理弹窗中触发的交互操作。 */
sealed interface BrowserActionsIntent : UiIntent {
    /**
     * 长按列表行时打开该条目的操作菜单。
     *
     * @property target 被长按的文件或文件夹目标。
     */
    data class OpenMenu(
        val target: BrowserActionTarget,
    ) : BrowserActionsIntent

    /** 关闭当前处于活动状态的菜单或弹窗，并取消进行中的异步探测。 */
    data object Dismiss : BrowserActionsIntent

    /**
     * 在长按菜单中选择了具体操作。
     *
     * @property action 用户点击的菜单项。
     */
    data class SelectMenuAction(
        val action: BrowserMenuAction,
    ) : BrowserActionsIntent

    /**
     * 更新重命名对话框中的输入文本。
     *
     * @property value 最新的名称输入值。
     */
    data class UpdateRenameInput(
        val value: String,
    ) : BrowserActionsIntent

    /** 提交重命名请求。 */
    data object SubmitRename : BrowserActionsIntent

    /** 在二次确认对话框中确认永久删除目标文件或文件夹。 */
    data object ConfirmDelete : BrowserActionsIntent

    /**
     * 将目标视频添加到指定的已有播放列表。
     *
     * @property playlistId 目标播放列表主键。
     * @property playlistName 目标播放列表名称，用于成功提示文案。
     */
    data class AddToExistingPlaylist(
        val playlistId: Long,
        val playlistName: String,
    ) : BrowserActionsIntent

    /**
     * 新建播放列表并将目标视频作为首个条目加入。
     *
     * @property name 用户输入的新播放列表名称。
     */
    data class CreatePlaylistAndAdd(
        val name: String,
    ) : BrowserActionsIntent

    /**
     * 在目标目录选择器中进入指定目录节点。
     *
     * @property node 用户点击的目录或存储根节点。
     */
    data class EnterPickerDirectory(
        val node: LocalDirectoryNode,
    ) : BrowserActionsIntent

    /** 在目标目录选择器中返回上一级目录或存储根列表。 */
    data object NavigatePickerUp : BrowserActionsIntent

    /** 打开目标目录选择器内的新建文件夹对话框。 */
    data object OpenCreateFolder : BrowserActionsIntent

    /** 关闭目标目录选择器内的新建文件夹对话框。 */
    data object DismissCreateFolder : BrowserActionsIntent

    /**
     * 更新新建子文件夹输入框的文本。
     *
     * @property value 最新的目录名输入值。
     */
    data class UpdateNewFolderInput(
        val value: String,
    ) : BrowserActionsIntent

    /** 在当前目标目录内创建新子文件夹并刷新子目录列表。 */
    data object SubmitCreateFolder : BrowserActionsIntent

    /** 确认将源文件或文件夹移动/复制到当前选中的目标目录。 */
    data object ConfirmTransfer : BrowserActionsIntent

    /** 在权限引导对话框中点击确认，请求系统授予文件管理写权限。 */
    data object RequestWritePermission : BrowserActionsIntent
}

/** 由长按管理宿主界面执行的一次性系统跳转或轻提示副作用。 */
sealed interface BrowserActionsEffect : UiEffect {
    /** 打开 Android 11+ 的“所有文件访问权限”系统设置页。 */
    data object RequestAllFilesAccess : BrowserActionsEffect

    /** 申请 Android 10 的外部存储写入运行时权限。 */
    data object RequestLegacyWritePermission : BrowserActionsEffect

    /**
     * 使用资源字符串弹出操作结果提示。
     *
     * @property messageRes 待展示的文案资源标识。
     */
    data class ShowToastRes(
        @get:StringRes val messageRes: Int,
    ) : BrowserActionsEffect

    /**
     * 使用带参数的资源字符串弹出操作结果提示。
     *
     * @property messageRes 包含格式化占位符的文案资源标识。
     * @property arg 填入 `%1$s` 的动态参数。
     */
    data class ShowToastFormatted(
        @get:StringRes val messageRes: Int,
        val arg: String,
    ) : BrowserActionsEffect
}

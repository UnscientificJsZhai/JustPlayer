# JustPlayer 解码器插件协议 1.0

本目录面向独立开发的 Android 播放器和解码插件，最低 Android 10（API 29）。两个 APK 分别编译、签名和安装。宿主负责访问媒体和解封装，插件在隔离进程内解码，宿主负责播放与渲染。插件缺席时 JustPlayer 仍可使用系统和内置解码器。

## 接入步骤

1. 将 [aidl/](aidl/) 中的包目录完整复制到自己模块的 `src/main/aidl/`，保留包名 `com.unscientificjszhai.justplayer.plugin.protocol`。在 Android Gradle 配置中启用 `android { buildFeatures { aidl = true } }`。两端分别生成 Binder 接口，无需引入对方的工程或制品。
2. 在协议包内实现 [8 个 Parcelable 类型](wire-format.md)。`parcelable T;` 声明外部类型，须自行提供同名类、`writeToParcel` 和静态 `CREATOR`。自定义长度前缀、上限与字段顺序都是协议的一部分。
3. 按[服务发现与握手](discovery.md)注册插件。宿主绑定服务，协商版本、能力和资源上限。
4. 实现[会话与共享内存](session.md)和[音视频格式](media.md)。控制消息通过 Binder，压缩包、PCM 和 YUV 通过共享内存传输。
5. 按[互操作验证](verification.md)检查独立构建、跨包调用和异常输入。仓库提供 [AV1 与 FLAC 参考插件](../samples/reference-decoder-plugin/README.md)。

`protocol/` 仅发布规范和接口。宿主与示例插件各自保存本地 AIDL 副本。更新协议时同步更新两份副本，CI 将它们与此目录逐文件比对。独立构建不读取本目录。

## 接口与事务编号

下表的编号是 AIDL 方法末尾的显式编号。实际 Binder 事务码为 `IBinder.FIRST_CALL_TRANSACTION + 编号`，每个接口独立计数。包名、接口名、参数顺序、方向、同步方式均以对应 AIDL 为准。`oneway` 调用返回只代表请求已提交。

| 接口 | 调用方向 | 同步方法 | oneway 方法 |
| --- | --- | --- | --- |
| [IDecoderPlugin](aidl/com/unscientificjszhai/justplayer/plugin/protocol/IDecoderPlugin.aidl) | 宿主 → 插件 | `0 handshake`、`1 getCapabilities`、`2 createSession` | 无 |
| [IDecoderSession](aidl/com/unscientificjszhai/justplayer/plugin/protocol/IDecoderSession.aidl) | 宿主 → 插件 | `4 closeSession`、`5 reconfigureOutputPool` | `0 submitInput`、`1 releaseOutput`、`2 flush`、`3 drain` |
| [IDecoderCallback](aidl/com/unscientificjszhai/justplayer/plugin/protocol/IDecoderCallback.aidl) | 插件 → 宿主 | 无 | `0 onInputConsumed`、`1 onOutputFormatChanged`、`2 onOutputReady`、`3 onFlushCompleted`、`4 onEndOfStream`、`5 onError` |

## R8 / ProGuard 混淆规则

若宿主或第三方插件在 Release 构建中启用 `isMinifyEnabled = true`（尤其启用 `-adaptclassstrings` 等字符串适配优化时），必须保留公开协议的 Binder 接口名与 `Parcelable.CREATOR`，否则接口描述符 `DESCRIPTOR` 被改写会导致跨进程 `enforceInterface` 抛出 `SecurityException`，或因 `CREATOR` 被裁剪导致反序列化失败。

```proguard
# 保留公开协议 Binder 接口描述符（避免 -adaptclassstrings 改写 DESCRIPTOR）
-keepnames interface com.unscientificjszhai.justplayer.plugin.protocol.IDecoder*

# 保留公开协议 Parcelable 反序列化入口
-keepclassmembers class com.unscientificjszhai.justplayer.plugin.protocol.** implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator CREATOR;
}
```

若插件通过静态 JNI 符号（`Java_...`）调用原生解码库，还需额外 `-keep` 自身 JNI 桥接类与全部 `native <methods>;`。参考实现见 [samples/reference-decoder-plugin/proguard-rules.pro](../samples/reference-decoder-plugin/proguard-rules.pro)。

## 演进规则

- 当前主版本为 `1`，次版本为 `0`。协议版本、插件 APK 版本和每种 Parcelable 的结构版本分别管理。
- 同一主版本保留已有事务编号和字段含义。新增方法分配未使用的编号，先协商功能再调用。可选字段只能追加在结构末尾，接收方按负载长度跳过未知尾部。
- 修改既有方法签名、重排字段或改变传输语义时升级主版本，无法协商时拒绝创建会话。
- 本次公开版使用 `plugin.protocol` 接口描述符。开发期旧插件使用不同描述符，需以当前规范重新构建。第三方可自行选择应用包名、签名和解码器。

## 错误码

| 值 | 含义 | 建议处理 |
| --- | --- | --- |
| 0 | 成功 | 继续 |
| 1001 | 协议不兼容 | 停止握手，检查主版本范围 |
| 1002 | 调用方或会话未授权 | 拒绝请求，释放相关资源 |
| 1003 | 格式、档次或封包不支持 | 换用其他解码器 |
| 1004 | 非法参数、越界或包过大 | 停止处理该请求，检查描述符 |
| 1005 | 达到并发或内存上限 | 释放资源或回退，避免忙等 |
| 1006 | 共享内存权限或映射错误 | 放弃该池并关闭会话 |
| 1007 | 自检或解码器内部错误 | 回退并记录受控错误码 |
| 1008 | 状态不允许该操作 | 停止投递，按需重建会话 |

同步调用也可能抛出参数、权限或 Binder 异常。宿主应在工作线程设置超时并处理远端死亡，禁止把插件提供的原始错误文本直接写入日志或展示给用户。

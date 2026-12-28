# 服务发现与握手

[协议首页](README.md) · [字段顺序](wire-format.md) · [会话](session.md)

## Manifest

宿主在 `<manifest>` 下声明可见范围，再用相同的 Action 调用 `PackageManager.queryIntentServices`。

```xml
<queries>
    <intent>
        <action android:name="com.unscientificjszhai.justplayer.DECODER_PLUGIN" />
    </intent>
</queries>
```

插件在 `<application>` 下注册一个可导出、独立隔离的服务。示例只声明 FLAC，类名由插件自行决定。

```xml
<service
    android:name=".FlacDecoderService"
    android:exported="true"
    android:isolatedProcess="true">
    <intent-filter>
        <action android:name="com.unscientificjszhai.justplayer.DECODER_PLUGIN" />
    </intent-filter>
    <meta-data android:name="com.unscientificjszhai.justplayer.plugin.MIN_PROTOCOL_MAJOR" android:value="1" />
    <meta-data android:name="com.unscientificjszhai.justplayer.plugin.MAX_PROTOCOL_MAJOR" android:value="1" />
    <meta-data android:name="com.unscientificjszhai.justplayer.plugin.PROTOCOL_MINOR" android:value="0" />
    <meta-data android:name="com.unscientificjszhai.justplayer.plugin.DECLARED_AUDIO_MIMES" android:value="audio/flac" />
</service>
```

所有元数据键的前缀均为 `com.unscientificjszhai.justplayer.plugin.`。主版本上下限为必填正整数。次版本默认为 0。另外可提供字符串 `DISPLAY_NAME`、`LICENSE`、`DECLARED_AUDIO_MIMES` 和 `DECLARED_VIDEO_MIMES`。多种 MIME 以英文逗号分隔。清单中的格式仅用于展示，实际选路使用握手后的能力清单。

服务必须已启用，不设置阻止跨应用绑定的权限，包括从应用继承的权限。若包含原生库，APK 需覆盖目标设备主 ABI，64 位 ELF 的加载段至少按 16 KiB 对齐。参考插件支持 `arm64-v8a` 和 `x86_64`。

## 信任与隔离

- 宿主发现服务后等待用户确认。绑定前重新核对组件、签名、安装实例和清单。信任仅存本机，重新安装、签名变更或撤销授权后不可继续使用旧授权。自检失败时不保留首次授权。
- 宿主对明确的 `ComponentName` 调用 `bindIsolatedService`，实例名使用非空的 `[A-Za-z0-9_.]+`。服务在 `onBind` 返回实现 `IDecoderPlugin.Stub` 的 Binder。宿主通过 `IDecoderPlugin.Stub.asInterface` 取得代理。
- 插件在首次握手的 Binder 线程中锁定 `Binder.getCallingUid()`。能力查询和会话创建要求握手成功。所有会话方法都要校验调用者，切换到工作线程前完成检查。UID 锁定只约束同一绑定实例内的调用方。
- 插件可读取所选轨道的压缩内容。宿主只传入会话所需的媒体参数、压缩包及共享内存，禁止传递路径、URI、原始文件句柄、网络地址、凭据、字幕、播放记录或受 DRM 保护的样本。宿主对每个回调重新校验令牌和边界。

## 协商与能力

1. 宿主调用 `handshake`，传入主版本闭区间、次版本、功能位、最大输入字节数、最大并发会话数和本次绑定专用的随机 `handshakeNonce`。
2. 插件执行原生自检，失败时返回 `1007`。主版本区间无交集或区间无效时返回 `1001`。成功时取最高共同主版本、较小次版本、功能位按位与、两项资源上限分别取双方正值的较小者。返回实际插件版本、隔离进程 PID / UID 和与请求相同的 `echoedNonce`。
3. 宿主检查协商结果和 nonce。成功才调用 `getCapabilities`，读取实际 ABI、引擎摘要和最多 64 条能力。JustPlayer 当前每次握手与能力查询共用 1,500 ms 的等待窗口。
4. 每条能力给出具体 MIME、封包掩码、最大输入字节数和并发上限。拒绝空 MIME、通配符、空封包掩码及非正的输入或并发上限。尽管线缆格式允许列表 `count` 为 `0..64`，宿主自检要求至少返回 **1 条通过校验的有效能力条目**；若返回 0 条或全部条目无效，宿主将直接判定协议不兼容（`1001`）并拒绝启用该插件。按[音视频格式](media.md)解释其余字段。升级后应重新自检，不能把旧的能力缓存当作当前能力。

| 功能位数值 | 语义 |
| --- | --- |
| 1 | 音频解码 |
| 2 | 8 位视频解码 |
| 4 | 10 位视频解码 |
| 8 | 支持暂停逐帧，可创建独立暂停会话 |
| 16 | 支持通过共享内存提交超过 8 KiB 的初始化数据 |
| 32 | 初始采样率或声道数未知时可尝试解码，随后通知实际格式 |

功能掩码为 64 位。仅使用双方都支持且对应格式已声明的功能，忽略未知位。单插件并发名额不足时，宿主可以先关闭播放会话再打开逐帧会话。

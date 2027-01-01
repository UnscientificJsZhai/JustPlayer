# 独立构建与互操作验证

[协议首页](README.md) · [参考插件构建说明](../samples/reference-decoder-plugin/README.md)

## 独立性检查

从仓库根目录核对两个 APK 使用的接口定义。每次修改协议时都执行这两项检查。

```sh
diff -ru protocol/aidl app/src/main/aidl
diff -ru protocol/aidl samples/reference-decoder-plugin/src/main/aidl
```

为排除对相邻目录的隐式依赖，准备两个独立目录。设置 `ANDROID_HOME`，或在每个工程的 `local.properties` 内分别配置 `sdk.dir`。首次构建需要获取 Gradle、Android 构建依赖和第三方原生库源码。

| 目录 | 必需的工程文件 | 在该目录中执行 |
| --- | --- | --- |
| 宿主 | 仓库根目录的 Gradle 配置、Wrapper、`gradle/`、`config/`、`.editorconfig` 和 `app/` | `./gradlew :app:testDebugUnitTest :detekt :app:lintDebug :app:assembleDebug :app:assembleRelease` |
| 插件 | `samples/reference-decoder-plugin/` 中的工程文件，含自己的 Wrapper | `./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease` |

两个目录都不需要 `protocol/`、另一个工程的源码、预编译 AAR 或另一个工程的构建缓存。启动 API 35 模拟器后，在宿主目录执行 `./gradlew :app:connectedDebugAndroidTest`。插桩单元测试不要求安装示例插件。

## 互操作检查

在测试设备上安装上述两个独立签名的 APK。建议使用宿主 Debug 和参考插件 Release，以便同时验证跨签名绑定和原生库加载。默认插件包名为 `com.unscientificjszhai.justplayer.plugin.reference`，可用 `-PreferencePlugin.applicationId=...` 指定独立测试包名。

| 场景 | 操作 | 通过标准 |
| --- | --- | --- |
| 发现与授权 | 在高级播放设置中查看插件，先取消，再确认信任 | 取消不创建连接。确认后握手返回原 nonce、不同于宿主的隔离 UID 和已验证的真实能力 |
| 音频 | 指定参考插件解码 FLAC，检查输出采样率、声道与 PCM | 完整采样帧与对照解码结果一致，消费后可归还输出槽 |
| 视频 | 指定参考插件解码 AV1，按平面偏移、步长和裁剪区域读取 YUV | 可见样本与对照解码一致，逐行比较时忽略填充 |
| HDR 暂停逐帧 | 在 arm64 真机和 AVD 上播放含帧间预测的 10 位 AV1 PQ 样片，跳转后暂停、连续前后逐帧并恢复播放。卸载参考插件后重复 | 两次均可起播，逐帧时保持暂停且画面按方向变化，恢复后播放进度继续。覆盖报告 SVE2 但未报告 SVE 的 AVD，检查宿主与插件均未触发 `SIGILL` |
| 跳转 | 提交后执行 `flush`，再提交新代次数据 | 只接受一次对应代次的确认，不播放旧代次输出 |
| 扩容 | 用新池 ID 调用 `reconfigureOutputPool` | 返回 0 后后续帧来自新池，代次不变，旧池可释放 |
| 排空与关闭 | 调用 `drain`，等待 EOS，再关闭会话 | 残留输出先于唯一的 EOS 到达，重复关闭无副作用，预算恢复 |
| 错误输入 | 发送不兼容主版本、越界描述符或错误令牌 | 错误不能发布为新能力或可播放的帧，不得越界访问 |
| 撤销与缺席 | 撤销信任，或卸载插件后再次播放 | 旧授权失效，宿主可使用其他可用解码器 |

## 针对协议实现的回归检查

- 独立实现的 Binder 可以直接解析宿主 `submitInput` 的 44 字节描述符，按事务编号 5 返回扩容错误，再按编号 4 关闭。参见 [PluginParcelableBoundaryTest](../app/src/androidTest/java/com/unscientificjszhai/justplayer/player/plugin/PluginParcelableBoundaryTest.kt)。
- 宿主编码和插件解码分别对照[同一份 19 字节样例](session.md)。空段、非零偏移、截断和多余尾字节应产生一致的结果。参见[宿主测试](../app/src/test/java/com/unscientificjszhai/justplayer/plugin/protocol/DecoderPluginContractTest.kt)和[插件测试](../samples/reference-decoder-plugin/src/test/java/com/unscientificjszhai/justplayer/plugin/reference/ReferenceDecoderPluginTest.kt)。
- 新旧实现分别交换主版本区间、次版本、未知功能位与资源上限。交集为空时应拒绝，否则结果应对称且不超出任一端的能力。参见[协商测试](../samples/reference-decoder-plugin/src/test/java/com/unscientificjszhai/justplayer/plugin/reference/ProtocolNegotiatorTest.kt)。

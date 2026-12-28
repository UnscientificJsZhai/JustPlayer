# JustPlayer 免版税参考解码器插件（AV1 / FLAC）

这是一个可以单独复制、编译和签名的 Android 应用。它实现了 [JustPlayer 解码器插件公开协议 1.0](../../protocol/README.md)，通过 Binder 接收解码请求，通过共享内存交换音视频数据。构建只读取插件目录中的工程文件和本机开发环境。

本地 [AIDL 定义](src/main/aidl/com/unscientificjszhai/justplayer/plugin/protocol/)与[数据读写实现](src/main/java/com/unscientificjszhai/justplayer/plugin/protocol/)随插件一起编译。[隔离服务](src/main/java/com/unscientificjszhai/justplayer/plugin/reference/IsolatedDecoderPluginService.kt)负责握手和共享内存生命周期，[参考实现](src/main/java/com/unscientificjszhai/justplayer/plugin/reference/ReferenceDecoderPluginService.kt)负责实际解码。派生插件可以替换解码器和插件包名，保留协议包名、事务编号与数据格式。

---

## 一、内置免版税解码能力与许可证说明

| 轨道类型 | MIME 类型 | 实现来源 | 支持规格 | 开源许可证 |
| --- | --- | --- | --- | --- |
| 视频 | `video/av01` | `libdav1d` 1.5.3（静态链接） | 最大 `3840×2160`，8 位 `YUV420P` 与 10 位 `YUV420P10LE`（低 10 位小端 `0..1023`），透传 25 字节 CTA-861.3 静态 HDR 元数据，支持暂停精确逐帧 | BSD-2-Clause |
| 音频 | `audio/flac` | 自包含原生 RFC 9639 FLAC 解码器（`src/main/cpp/flac_decoder.h`） | 最高 8 声道源声道无损输出（`S16LE` / `F32LE`），不自行下混 | Apache-2.0（同项目许可） |

- **真实能力严格绑定**：插件仅申报当前构建内具备真实原生解码器实现的格式（不申报未实现的占位格式，也不存在任何合成 YUV 画面或伪随机 PCM 输出分支）；任何解码失败均通过受控错误码通知宿主触发回退。

- **零权限清单**：[`AndroidManifest.xml`](src/main/AndroidManifest.xml) 仅注册唯一合规服务 `ReferenceDecoderPluginService`（`android:exported="true"`、`android:isolatedProcess="true"`、无 `signature` 权限、无网络/存储权限、无 Launcher 入口）。
- **16 KB 页对齐**：[`src/main/cpp/CMakeLists.txt`](src/main/cpp/CMakeLists.txt) 显式启用 `-Wl,-z,max-page-size=16384`，满足 Android 15+ 16 KB 内存页设备要求。
- **禁止插件侧下混或色调映射**：FLAC 输出保持源声道数，10 位 AV1 保持原始 `YUV420P10LE` 与色彩元数据，多声道立体声下混和 HDR→SDR 色调映射全部交由宿主 JustPlayer 统一完成。

---

## 二、独立干净环境构建、签名、安装与升级

### 1. 前置条件

- JDK 17+、Android SDK Platform 37、Build Tools 36.0.0、NDK `28.2.13676358`、CMake `3.31.6`。
- 设置 `ANDROID_HOME` 或在本目录的 `local.properties` 中设置 `sdk.dir`。以下命令均在包含本 README 的目录运行，使用随附的 Gradle Wrapper。
- 首次原生构建时，[CMake](src/main/cpp/CMakeLists.txt) 下载 dav1d 1.5.3，校验 SHA-256 后按 ABI 编译静态库。源码包和产物缓存在本目录的 `.gradle/dav1d-cache/`。离线环境可以预置 `dav1d-1.5.3.tar.xz` 到该目录，仍会校验摘要。

### 2. 构建与单测（不依赖修改宿主工程）

构建时会在 `build/reference-keystores/` 生成独立的 PKCS12 测试密钥。执行 `clean` 会删除该密钥，升级测试期间应保留原密钥。正式分发时请使用自己的签名配置。

```sh
# 1) 运行插件单元测试与 Lint 检查
./gradlew testDebugUnitTest lintDebug

# 2) 构建 Debug / Release APK（支持 arm64-v8a 与 x86_64 双 ABI）
./gradlew assembleDebug assembleRelease

# 3) 安装到已连接的 Android 10+ 设备或模拟器
adb install -r build/outputs/apk/release/reference-decoder-plugin-release.apk
```

### 3. 独立包名、独立证书与同签名版本升级示例

开发者可通过 Gradle 属性自定义包名、签名别名、并发上限与版本号（无需改动任何源码）：

```sh
# 安装 v1 版本
./gradlew assembleRelease \
  -PreferencePlugin.applicationId=com.example.myplugin \
  -PreferencePlugin.keyAlias=my-plugin-key \
  -PreferencePlugin.keyCn=MyPluginSigner \
  -PreferencePlugin.versionCode=1 \
  -PreferencePlugin.versionName=1.0.0

adb install -r build/outputs/apk/release/reference-decoder-plugin-release.apk

# 使用同一密钥别名升级至 v2（同签名更新：宿主保留信任授权并使旧能力快照失效，点击“重新自检”通过后恢复）
./gradlew assembleRelease \
  -PreferencePlugin.applicationId=com.example.myplugin \
  -PreferencePlugin.keyAlias=my-plugin-key \
  -PreferencePlugin.keyCn=MyPluginSigner \
  -PreferencePlugin.versionCode=2 \
  -PreferencePlugin.versionName=1.1.0

adb install -r build/outputs/apk/release/reference-decoder-plugin-release.apk
```

---

## 三、用户使用说明与能力边界

1. **独立安装与免打开激活**：第三方解码器插件是独立签名的普通 Android APK，通常不包含桌面图标，也无需手动“打开一次”。安装后直接进入 JustPlayer **「设置 → 高级播放 → 解码器插件」**即可看到该插件（状态为「不受信任」）。
2. **首次授权与数据可见范围**：
   - 未经用户明确确认前，JustPlayer 绝不会绑定或拉起任何插件进程。
   - 点击启用时，应用会展示插件包名、SHA-256 签名证书指纹与所声明的额外权限；确认后立即发起隔离绑定与自检，自检失败不会保存授权。
   - 插件仅接收当前获准播放轨道的标准化压缩数据包，**无法访问**本地路径、局域网地址、服务器账号密码、字幕文件或观看历史，也无法在隔离进程内联网。
3. **定制 ROM「关联启动」拦截处理**：部分国产定制系统默认阻止应用跨包拉起新安装的独立服务。若启用自检或播放绑定提示受限，可在异常引导卡片点击 **「前往系统应用详情允许“关联启动”」**（或在插件详情页点击 **「打开系统应用详情」**），前往系统电池/自启动管理页面允许该插件被关联启动后重新自检。
4. **优先级与按格式指定**：在插件管理页可切换全局插件策略（禁用 / 自动补充 / 插件软解优先 / 指定格式优先），分别调整音频与视频插件的候选顺序，或在播放器内为当前视频临时切换音频/视频解码器。
5. **换机备份与恢复**：插件信任授权记录物理保存在设备本机 `noBackupFilesDir` 中，不随系统云备份迁移。换机或重装恢复偏好后，旧插件优先级和按格式指定偏好会在新设备上安全回退至“自动补充”，需在目标设备重新核对指纹并确认信任后才恢复生效。
6. **版本升级、撤销与卸载**：
   - 同证书升级插件后，JustPlayer 会保留用户信任授权，但会使旧能力快照失效并提示需要重新自检，点击“重新自检”通过后即恢复插件解码；若检测到签名证书变更，会立即撤销旧信任、终止活跃会话并要求重新确认。
   - 可随时在详情页禁用插件、撤销信任或直接卸载插件 APK，JustPlayer 会立即停止使用并平滑回退至系统硬解或内置 FFmpeg。
7. **当前版本明确边界**：
   - **目录浏览缩略图**：为保证列表滑动性能与安全隔离，目录浏览缩略图提取**不调用**第三方插件；系统无法提取缩略图的格式会直接显示占位图标。
   - **10 位 HDR 视频输出**：当使用第三方插件解码 10 位 HDR（PQ / HLG）视频时，首版统一由宿主 OpenGL ES 2.0（及暂停逐帧 CPU 转换器）执行同源 SDR 色调映射输出；在支持 HDR10 直出的真机屏幕上，系统硬解可用时默认优先保留系统硬解 `SurfaceControl` HDR 直出，除非用户显式覆盖选择插件。
   - **免责声明**：本架构分离与免版税示例仅供通用扩展协议参考，不构成任何第三方专利或分发许可建议；发行包含受专利或特定开源协议约束的解码器插件前，开发者须自行完成相应的知识产权与许可证审查。

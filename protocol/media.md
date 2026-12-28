# 音视频格式

[协议首页](README.md) · [字段顺序](wire-format.md) · [传输流程](session.md)

时间单位为微秒。未知的 `ptsUs` 或 `durationUs` 用 `Long.MIN_VALUE` 表示。音视频共用的结构中，不适用的数值字段通常填 0，特殊默认值见字段说明。

## 压缩输入

`mediaType` 为 1 表示音频，2 表示视频。`mimeType` 使用具体的小写 MIME，如 `audio/flac` 或 `video/av01`。`supportedPacketFormats` 按位或组合下表的值。宿主完成解封装与必要的封包转换，`packetFormat` 只选择其中一种。

| 数值 | 封包 |
| --- | --- |
| 1 | 原始压缩包，例如 AV1 OBU、FLAC 帧 |
| 2 | Annex B 起始码 |
| 4 | ISO BMFF 长度前缀，例如 AVCC、HVCC |
| 8 | ADTS |
| 16 | 配合 AudioSpecificConfig 的音频裸帧 |

`flags` 按位或组合。1 表示关键帧，2 表示仅解码不呈现，4 表示时间轴不连续，8 表示流尾，16 表示共享初始化数据。解码输出保留对应画面的时间戳和仅解码标志。逐帧时按呈现顺序输出，时间戳相同的不同画面仍各自提交。

## 音频

- 保留源声道数和顺序，逐采样帧交错排列。`sampleRateHz` 为每秒采样帧数，`channelCount` 为声道数，`channelMask` 为声道掩码，未知时填 0。下混、音效和变速由宿主执行。
- `pcmEncoding` 与 `preferredPcmEncoding` 使用枚举值。1 为有符号 16 位小端整数，2 为 IEEE 754 32 位小端浮点。`supportedPcmEncodings` 使用 `1 << 枚举值` 的位掩码，同时支持两者时为 6。`maxAudioChannels` 为支持的最大声道数。
- 每个输出至少含一整帧。`lengthBytes` 必须是 `channelCount × 每个样本字节数` 的整数倍，禁止跨槽拼接半个采样帧。
- JustPlayer 默认输入池 8 × 64 KiB，单包上限 512 KiB，输出池 8 × 256 KiB。实际尺寸以创建会话时传入的池参数为准。

## 视频

- `pixelFormat` 为 1 时使用三平面 YUV420P，每样本 1 字节，位深 8。为 2 时使用 YUV420P10LE，每样本 2 字节，小端低 10 位有效，位深 10。`supportedPixelFormats` 按 `1 << pixelFormat` 组合，`supportedBitDepths` 按 `1 << bitDepth` 组合。支持 8 和 10 位时位深掩码为 1280。
- 声明 `maxVideoWidth`、`maxVideoHeight` 和可选的 `maxVideoProfile`、`maxVideoLevel`。`supportsHdrMetadata` 和 `supportsFrameStep` 分别表示可传递 HDR 元数据和可逐帧解码。
- `codedWidth` 和 `codedHeight` 给出编码尺寸，缺省时用 `width` 和 `height`，两者均必须在 `1..16384` 范围内。Y 平面使用编码尺寸，U、V 平面的宽高各自除以 2 向上取整。`cropLeft`、`cropTop` 为裁剪起点，`cropWidth`、`cropHeight` 给出可见尺寸，缺省用显示尺寸。裁剪矩形必须在编码尺寸内。像素宽高比默认为 1/1。
- `strideY`、`strideUV`、`strideV` 分别是 Y、U、V 的行字节数，V 未单独声明时取 U 的行步长。`planeOffsetY/U/V` 均相对于本帧 `offsetBytes`。Y 默认从 0 开始，U、V 为 -1 时依次接在上一平面的完整行存储之后。
- 每行步长至少覆盖一行有效样本，10 位平面偏移和步长必须为偶数。每个平面的最后一个有效字节都应在描述符和槽位内。按 64 位计算 `planeOffset + (行数 - 1) × stride + 每行有效字节数 ≤ lengthBytes`。Y、U、V 三个平面的有效字节区间两两不得重叠（即使是灰阶或单色流也不可令 U 与 V 共用同一片内存区间）。
- `frameSeq` 表示同一 `generation` 内的输出顺序，推荐从 `1` 开始严格单调递增；若插件填 `<= 0`（默认 `0`），宿主会以对应租约号 `leaseSeq` 作为有效帧序号 `effectiveFrameSeq`，并强制每帧满足 `effectiveFrameSeq > lastAcceptedFrameSeq`（例如不可第 1 帧填 `0` 落入 `leaseSeq = 1` 而第 2 帧填 `1`，否则宿主立即拒帧并终止会话）。
- `formatVersion` 标识当前会话内的输出格式版本且必须单调非减（输出池重配或格式变更后不得回退至更小的版本号）。颜色字段取值见下表。`hdrStaticInfo` 携带 25 字节的 CTA-861.3 Type 1 元数据，缺失则为 null。必须保留协商的源位深和传递特性，禁止 10 位会话静默降级输出 8 位帧（10 位会话必须输出 `bitDepth = 10` 与 `PIXEL_FORMAT_YUV420P10LE`，8 位会话不得输出 10 位帧），色调映射由宿主负责。
- JustPlayer 默认输入池 4 × 1 MiB，单包上限 4 MiB。输出池通常有 3 槽，按分辨率、位深和行步长分配，插件应根据实际槽尺寸决定是否需要扩容。

| 字段 | 0 | 1 | 2 | 3 |
| --- | --- | --- | --- | --- |
| `colorSpace` | 未指定 | BT.709 | BT.601 | BT.2020 |
| `colorRange` | 未指定 | 有限范围 | 全范围 | 保留 |
| `colorTransfer` | 未指定 | SDR | ST 2084 / PQ | HLG |

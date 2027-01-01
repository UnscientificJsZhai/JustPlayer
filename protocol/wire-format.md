# Parcelable 字段顺序与编码

[协议首页](README.md) · [AIDL 声明](aidl/com/unscientificjszhai/justplayer/plugin/protocol/) · [媒体字段含义](media.md)

两端使用 Android `Parcel` 的读写方法。以下顺序是 `writeToParcel` 的写入顺序，构造函数参数可以不同。顶层 AIDL `in` Parcelable 参数与返回值的对象非空存在标记（`int32`，`0` 表示 `null`、`1` 表示非空紧随对象信封）、接口令牌及同步异常头均由 AIDL 生成代码处理，不在自定义对象内重复写入；但在对象内部通过 `T[n]` 嵌套写入的元素（如 `PluginCapabilities.codecs`）直接写入该元素的信封头，**不附加** `0/1` 存在标记。

## 通用格式

每个对象先 `writeInt(wireVersion)`，再 `writeInt(payloadBytes)`，然后写字段。`payloadBytes` 等于字段区结束位置减去字段区起始位置，包含 Parcel 的对齐填充，**不含前两个 Int**。用 `dataPosition()` 记录起止位置，写完后回填长度。每个嵌套对象也有独立的版本和长度。

接收方用 64 位加法计算末尾位置，拒绝版本小于 1、负载不在 1 到 262144 字节内、超出外层边界或缺少必填字段的对象。对于存在多版本演进的结构（如结构版本 2 的 `CodecCapability`、`OutputBufferDescriptor`、`DecodedFormatInfo`），接收方必须依据 `wireVersion` 严格分枝：`wireVersion == 1` 时读完 v1 字段即停止，由信封快进跳过可能存在的未知尾字节；`wireVersion >= 2` 时必须确认信封剩余字节数不少于 v2 新增必填字段总宽度（分别为 8、68、40 字节，不足则按残缺包拒绝；允许大于以兼容未来 v3+ 尾字段），禁止跨界借用下一个参数。成功后将游标定位到声明的末尾，跳过未知扩展。必须先校验长度和计数再分配内存。

下文用 `类型 名称` 逐行列出字段。同行内逗号分隔的字段按从左到右的顺序分别写入。

| 类型 | 编码 |
| --- | --- |
| `I` | `writeInt`，32 位有符号整数。布尔值写 0 或 1 |
| `L` | `writeLong`，64 位有符号整数 |
| `S` | `writeString`，非空引用，可用空字符串表示未知，最多 256 个 UTF-16 代码单元 |
| `B` | 先 `writeInt(n)`：`null` 仅写 4 字节 `[int32 -1]`，空数组仅写 4 字节 `[int32 0]`，这两种情况均**不得**再调用 `writeByteArray` / `AParcel_writeByteArray`；仅当 `n > 0` 时紧随调用 `writeByteArray(bytes)`，因此 NDK `libbinder_ndk`（`AParcel`）视角下非空数组的完整线缆布局为 `[int32 n][int32 n][n 字节原始数据][0..3 字节补零至 4 字节对齐]`。读端先检查外层长度 `n`，仅在 `n > 0` 时调用 `readByteArray` |
| `T[n]` | 按顺序写 n 个 T，数量已在前一个字段中给出，不再加列表头或 `0/1` 存在标记 |

静态 HDR 数据只能为 null 或 25 字节。内联初始化数据不允许 null 段，允许长度为 0 的段。共享内存中的多段数据另用[紧凑的小端布局](session.md)，没有 Parcel 的二次长度及对齐。

## PluginHandshakeRequest · 结构版本 1

```text
I minProtocolMajor, maxProtocolMajor, protocolMinor
L supportedFeatures
I maxInputPacketBytes, maxConcurrentSessions
S handshakeNonce
```

## PluginHandshakeResult · 结构版本 1

```text
I errorCode, negotiatedMajor, negotiatedMinor
L negotiatedFeatures
S pluginVersionName
L pluginVersionCode
I effectiveMaxInputBytes, effectiveMaxConcurrentSessions, isolatedPid, isolatedUid
S selfCheckSummary, echoedNonce
```

成功的 `errorCode` 为 0。失败时协商版本、功能和资源上限均写 0，仍回显收到的 nonce。

## PluginCapabilities · 结构版本 1

```text
S nativeLibraryAbi, engineSummary
I count
CodecCapability[count] codecs
```

`count` 线缆允许 0 到 64（但宿主自检要求至少包含 1 条通过校验的有效能力，详见[服务发现与握手](discovery.md)）。每个 `CodecCapability` 直接调用其 `writeToParcel`，不附加额外的类型名或 `0/1` 存在标记。

## CodecCapability · 结构版本 2

```text
I mediaType
S mimeType, codecDisplayName
I supportedPacketFormats, maxInputBytes, maxConcurrentSessions
I maxAudioChannels, supportedPcmEncodings
I maxVideoWidth, maxVideoHeight, supportedBitDepths, supportedPixelFormats
I supportsHdrMetadata, supportsFrameStep
I maxVideoProfile, maxVideoLevel
```

结构版本 1 截止到 `supportsFrameStep`。缺省的 Profile、Level 上限均为 0，表示未指定。

## DecoderSessionConfig · 结构版本 1

```text
S sessionToken
I mediaType
S mimeType, codecsString
I packetFormat
I inputPoolId, inputSlotCount, inputSlotSizeBytes
I outputPoolId, outputSlotCount, outputSlotSizeBytes
I sampleRateHz, channelCount, preferredPcmEncoding
I width, height, bitDepth, colorSpace, colorRange, colorTransfer
B hdrStaticInfo
I segmentCount
B[segmentCount] inlineInitData
I sharedInitDataTotalBytes
```

`sessionToken` 非空，每条会话唯一。`codecsString` 无值时写空字符串。两个池的槽位数和单槽字节数均为正数。`segmentCount` 上限为 16，各段原始字节数之和最多 8192。使用共享初始化数据时 `segmentCount` 为 0，末字段写完整封包的字节数，否则末字段为 0。

## InputBufferDescriptor · 结构版本 1

```text
I poolId, slotIndex, offsetBytes, lengthBytes
L ptsUs
I flags
L generation, leaseSeq
```

此版本字段区恰好 44 字节。`offsetBytes` 相对整个池，`slotIndex` 从 0 开始，`ptsUs` 单位为微秒。

## OutputBufferDescriptor · 结构版本 2

```text
I poolId, slotIndex, offsetBytes, lengthBytes
L ptsUs
I flags
L generation, leaseSeq
I width, height, bitDepth, strideY, strideUV, pixelFormat
I sampleRateHz, channelCount, pcmEncoding
I colorSpace, colorRange, colorTransfer
I formatVersion
L frameSeq, durationUs
I planeOffsetY, planeOffsetU, planeOffsetV, strideV
I codedWidth, codedHeight, cropLeft, cropTop, cropWidth, cropHeight
I pixelAspectRatioNum, pixelAspectRatioDen
```

结构版本 1 截止到 `colorTransfer`。缺省的 `durationUs` 为 `Long.MIN_VALUE`，`planeOffsetU` 和 `planeOffsetV` 为 -1，像素宽高比为 1/1，其他尾字段为 0。平面偏移相对 `offsetBytes`，单位为字节。

## DecodedFormatInfo · 结构版本 2

```text
I mediaType, sampleRateHz, channelCount, channelMask, pcmEncoding
I width, height, bitDepth, pixelFormat
I colorSpace, colorRange, colorTransfer
B hdrStaticInfo
I formatVersion
I codedWidth, codedHeight, cropLeft, cropTop, cropWidth, cropHeight
I pixelAspectRatioNum, pixelAspectRatioDen
I requiredOutputSlotBytes
```

结构版本 1 截止到 `hdrStaticInfo`。缺省像素宽高比为 1/1，其他尾字段为 0。`formatVersion` 是会话内的媒体格式序号，与结构版本相互独立。`requiredOutputSlotBytes` 为 0 表示没有额外的扩容要求。

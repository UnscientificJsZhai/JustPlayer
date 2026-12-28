# 解码会话与共享内存

[协议首页](README.md) · [字段顺序](wire-format.md) · [音视频格式](media.md)

## 创建和传输

宿主在握手通过后调用 `createSession(config, inputPool, outputPool, callback)`。每条会话使用独立的令牌、Binder、输入池和输出池。一个池是一块 Android `SharedMemory`，同一池内槽位等长，起始代次 `generation = 1`。

因 `createSession` 直接返回 `IDecoderSession` 而无独立错误码字段，当插件拒绝创建会话（如未完成握手、调用方 UID 不匹配、配置或池参数越界、不支持所请求格式或并发会话已达上限）时，应返回 `null` 或抛出 Android Binder 原生支持的异常（`IllegalArgumentException`、`IllegalStateException`、`SecurityException`）；宿主将其统一视为创建失败并触发回退或故障记账。

| 池 | 宿主 | 插件 |
| --- | --- | --- |
| 输入 | 先取得读写映射，再用 `setProtect(PROT_READ)` 限制后续映射，保留原写映射 | 拒绝仍可写的句柄，仅使用只读映射 |
| 输出 | 允许读写映射，宿主自己只读 | 读写映射，写入解码结果 |

两端校验 `slotCount × slotSizeBytes ≤ SharedMemory.size`。槽位索引 i 的区间为 `[i × slotSizeBytes, (i + 1) × slotSizeBytes)`。每次读写都要用 64 位运算检查索引、偏移、长度和结束位置，禁止跨槽。空闲槽耗尽时暂停生产，禁止覆盖使用中的数据。

```text
宿主                                              插件
写压缩包 → submitInput(descriptor) ──────────────→ 消费输入
回收输入槽 ← onInputConsumed(token, pool, slot, generation, leaseSeq, status)
接收新格式 ← onOutputFormatChanged(token, generation, formatInfo)
读取输出槽 ← onOutputReady(token, descriptor) ─── 写 PCM 或 YUV
消费完成 → releaseOutput(pool, slot, generation, leaseSeq) → 回收输出槽
```

- 槽位每次借出都有新的正整数 `leaseSeq`，由写端递增。归还时必须匹配 `(sessionToken, poolId, slotIndex, generation, leaseSeq)`。会话 Binder 隐含令牌，回调必须带原令牌。
- 插件完成对输入的全部读取后才发 `onInputConsumed`。每份输入只归还一次。一个压缩包可以产生零个或多个输出，不能假设输入槽与输出槽一一对应。
- 格式首次确定或变化时先发 `onOutputFormatChanged`，随后发送该格式的输出。宿主确认令牌、代次和边界，完成播放、纹理上传或拷贝后归还租约。跨进程方法返回后不得继续使用已经归还的槽。
- `onInputConsumed` 的 `statusCode` 表示输入处理结果。会话级错误还要发送 `onError(token, generation, errorCode, message)`。宿主应丢弃过期事件，终止时只处理首次有效的终止原因。

## 初始化数据

最多 16 段，按容器提供的原始顺序传递。总长不超过 8192 字节时放入 `inlineInitData`。更长时需协商功能位 16，配置中清空内联列表，`sharedInitDataTotalBytes` 写入**含长度前缀**的总字节数。

共享初始化数据通过第一个 `submitInput` 传递，设置标志位 16。插件解析后归还该槽，随后才能把普通输入交给解码器。整包必须同时满足输入槽容量和协商上限，超限时拒绝会话，禁止截断。

封包依次写入小端 Int32 段数，再为每一段写入小端 Int32 长度与紧随的原始字节。不对齐，不重复长度，允许空段。负长度、越界或末尾多余字节均为非法。示例中的三段分别为 `11 22`、空段和 `33`，合计 19 字节。

```text
03 00 00 00  02 00 00 00 11 22  00 00 00 00  01 00 00 00 33
```

## 跳转、扩容与退出

| 操作 | 双方约定 |
| --- | --- |
| 跳转 | 宿主暂停提交，调用 `flush(newGeneration)` 递增代次。插件丢弃旧代输入、输出和待发 EOS，停止访问旧槽后只发一次 `onFlushCompleted`。宿主收到对应代次的确认后再复用槽，过期确认和旧输出不得污染新代 |
| 输出池扩容 | 插件在 `DecodedFormatInfo.requiredOutputSlotBytes` 中报告所需容量，保留待输出帧。宿主停止借出旧槽并归还租约，再用新池 ID、槽数、单槽大小和句柄同步调用 `reconfigureOutputPool`。成功返回 0，保留解码上下文和当前代次，后续输出只用新池。失败时不得按新池解释旧数据 |
| 流尾 | 最后一个输入之后调用 `drain(generation)`。若使用带 EOS 标志的输入，它也表示排空请求。插件先输出全部延迟帧，扩容期间暂缓结束，最后每代最多发送一次 `onEndOfStream(token, generation, totalFrames)` |
| 关闭 | `closeSession()` 同步且幂等。先停止工作线程和回调，再解除映射、关闭句柄。宿主在最后一个本地读者归还后释放旧映射。创建失败、解绑、进程死亡或超时也应回收本端资源 |

仅在同一会话的有效代次接受回调。同步调用与 `oneway` 工作可能并发，插件应串行化同会话的状态变更，不可在等待释放槽位时阻塞处理归还请求的线程。

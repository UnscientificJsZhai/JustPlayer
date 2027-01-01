package com.unscientificjszhai.justplayer.plugin.protocol;

import android.os.SharedMemory;
import com.unscientificjszhai.justplayer.plugin.protocol.InputBufferDescriptor;

/**
 * JustPlayer 通用解码器插件协议 1.0 会话控制与高频异步数据投递契约。
 * 高频操作全部使用受共享槽位自然背压限制的 oneway 事务，严禁传递媒体字节数组。
 */
interface IDecoderSession {
    /**
     * 异步提交位于只读输入共享内存池中的压缩包描述符。
     */
    oneway void submitInput(in InputBufferDescriptor descriptor) = 0;

    /**
     * 异步归还宿主已消费完成的输出槽位租约（须精确匹配 poolId、slotIndex、generation 与 leaseSeq）。
     */
    oneway void releaseOutput(int poolId, int slotIndex, long generation, long leaseSeq) = 1;

    /**
     * 异步触发会话刷新并推进 Seek 代次，完成后通过回调 onFlushCompleted 确认。
     */
    oneway void flush(long newGeneration) = 2;

    /**
     * 异步触发流尾排空，在吐出全部延迟帧后仅通过回调发送一次 onEndOfStream。
     */
    oneway void drain(long generation) = 3;

    /**
     * 幂等关闭解码会话，释放原生解码器上下文并解除共享内存映射。
     */
    void closeSession() = 4;

    /**
     * 同会话同步热替换输出共享内存池（用于视频运行期分辨率扩容或非紧密步长重配，保留当前解码上下文与暂存帧）。
     *
     * 返回 DecoderPluginContract.ERROR_NONE 表示切换成功且旧输出池已解绑；返回错误码表示不支持或参数非法。
     */
    int reconfigureOutputPool(
        int newOutputPoolId,
        int newOutputSlotCount,
        int newOutputSlotSizeBytes,
        in SharedMemory newOutputPool
    ) = 5;
}

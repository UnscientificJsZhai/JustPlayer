package com.unscientificjszhai.justplayer.plugin.protocol;

import com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo;
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor;

/**
 * JustPlayer 通用解码器插件协议 1.0 异步事件回调契约。
 * 所有方法均携带 sessionToken 与 generation 供宿主回调线程校验后串行入队。
 */
oneway interface IDecoderCallback {
    /**
     * 输入槽位已被插件消费完毕，宿主可按租约回收该输入槽。
     */
    void onInputConsumed(
        String sessionToken,
        int poolId,
        int slotIndex,
        long generation,
        long leaseSeq,
        int statusCode
    ) = 0;

    /**
     * 解码输出格式发生变化（如分辨率、位深、色彩属性或声道/采样率确认）。
     */
    void onOutputFormatChanged(
        String sessionToken,
        long generation,
        in DecodedFormatInfo formatInfo
    ) = 1;

    /**
     * 插件已将解码产出写入输出共享内存槽位，等待宿主消费后调用 releaseOutput 归还。
     */
    void onOutputReady(
        String sessionToken,
        in OutputBufferDescriptor descriptor
    ) = 2;

    /**
     * 对应代次的 Flush 已完成，插件内部队列已清空。
     */
    void onFlushCompleted(String sessionToken, long generation) = 3;

    /**
     * 对应代次的流尾排空完成（整个排空周期最多通知一次）。
     */
    void onEndOfStream(String sessionToken, long generation, long totalFrames) = 4;

    /**
     * 会话遇到可分类错误，宿主据此决定重试、切轨或隔离。
     */
    void onError(String sessionToken, long generation, int errorCode, String message) = 5;
}

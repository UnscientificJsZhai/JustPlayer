package com.unscientificjszhai.justplayer.plugin.protocol;

import android.os.SharedMemory;
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderCallback;
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession;
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig;
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities;
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeRequest;
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeResult;

/**
 * JustPlayer 通用解码器插件协议 1.0 顶层隔离服务契约。
 * 握手、能力查询与创建会话均在宿主独立工作线程带超时同步调用。
 */
interface IDecoderPlugin {
    /**
     * 首次握手：原子锁定调用方 UID，并协商协议主次版本、功能位与资源上限。
     */
    PluginHandshakeResult handshake(in PluginHandshakeRequest request) = 0;

    /**
     * 读取插件声明的不可变编解码能力清单，供宿主构建离线/在线能力快照。
     */
    PluginCapabilities getCapabilities() = 1;

    /**
     * 基于预先分配好的共享内存输入/输出池创建一条独立解码会话。
     */
    IDecoderSession createSession(
        in DecoderSessionConfig config,
        in SharedMemory inputPool,
        in SharedMemory outputPool,
        IDecoderCallback callback
    ) = 2;
}

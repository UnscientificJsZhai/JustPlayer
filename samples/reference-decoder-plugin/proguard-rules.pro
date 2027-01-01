# 保留公开协议 Binder 接口描述符（防止 -adaptclassstrings 改写 DESCRIPTOR 导致跨进程 enforceInterface 抛 SecurityException）
-keepnames interface com.unscientificjszhai.justplayer.plugin.protocol.IDecoder*

# 保留公开协议 Parcelable 的静态 CREATOR 入口
-keepclassmembers class com.unscientificjszhai.justplayer.plugin.protocol.** implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator CREATOR;
}

# 保留原生 JNI 桥接类与全部 native 方法签名（libreference_decoder_plugin.so 使用静态 JNI 符号命名）
-keep class com.unscientificjszhai.justplayer.plugin.reference.ReferenceNativeDecoder {
    native <methods>;
}

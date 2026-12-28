# 插件独立编译，Binder 接口描述符和自定义 Parcelable 的入口需与公开协议一致。
-keepnames interface com.unscientificjszhai.justplayer.plugin.protocol.IDecoder*
-keepclassmembers class com.unscientificjszhai.justplayer.plugin.protocol.** implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator CREATOR;
}

package com.unscientificjszhai.justplayer.di

import com.unscientificjszhai.justplayer.player.engine.ExoFfmpegPlayerEngine
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.components.ViewModelComponent
import dagger.hilt.android.scopes.ViewModelScoped

/** 为播放器 ViewModel 绑定作用域内的播放引擎。 */
@Module
@InstallIn(ViewModelComponent::class)
abstract class PlayerModule {
    /**
     * 将 ExoPlayer + FFmpeg 引擎实现绑定到播放器使用的接口。
     *
     * @param engine 由 Hilt 创建的 ExoPlayer + FFmpeg 播放引擎。
     * @return 在当前 ViewModel 作用域内使用的播放引擎。
     */
    @Binds
    @ViewModelScoped
    abstract fun bindEngine(engine: ExoFfmpegPlayerEngine): PlayerEngine
}

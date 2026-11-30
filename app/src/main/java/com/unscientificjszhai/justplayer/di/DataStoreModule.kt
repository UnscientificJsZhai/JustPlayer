package com.unscientificjszhai.justplayer.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import com.unscientificjszhai.justplayer.data.local.datastore.SettingsDataStore
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import javax.inject.Singleton

/** 将设置仓库接口绑定到 DataStore 实现并提供底层存储。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class DataStoreModule {
    /**
     * 为全局设置仓库接口选用 DataStore 实现。
     *
     * @param store 注入的持久化实现。
     * @return 供调用方注入的全局设置仓库。
     */
    @Binds
    abstract fun bindSettingsRepository(store: SettingsDataStore): SettingsRepository

    /** 构建进程内共享的设置偏好存储。 */
    companion object {
        /**
         * 为应用私有设置文件创建 Preferences DataStore。
         *
         * @param context 用于定位应用私有目录的上下文。
         * @param scope 负责 DataStore 读写的应用级作用域。
         * @return 保存全局设置的偏好存储。
         */
        @Provides
        @Singleton
        fun provideSettingsStore(
            @ApplicationContext context: Context,
            @ApplicationScope scope: CoroutineScope,
        ): DataStore<Preferences> = PreferenceDataStoreFactory.create(scope = scope) { context.preferencesDataStoreFile("settings") }
    }
}

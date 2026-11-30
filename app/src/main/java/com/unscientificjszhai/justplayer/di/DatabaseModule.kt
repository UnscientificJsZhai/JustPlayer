package com.unscientificjszhai.justplayer.di

import android.content.Context
import androidx.room.Room
import com.unscientificjszhai.justplayer.data.local.db.AuthorizedDirectoryDao
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** 向依赖注入容器提供共享的 Room 数据库与 DAO。 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    /**
     * 在应用私有目录打开共享的 Room 数据库。
     *
     * @param context 提供数据库目录的应用上下文。
     * @return 应用进程共享的数据库实例。
     */
    @Provides
    @Singleton
    fun database(
        @ApplicationContext context: Context,
    ): JustPlayerDatabase = Room.databaseBuilder(context, JustPlayerDatabase::class.java, "justplayer.db").build()

    /**
     * 从数据库取得 SAF 目录授权访问接口。
     *
     * @param db 应用数据库。
     * @return 持久化授权目录的 DAO。
     */
    @Provides
    fun directories(db: JustPlayerDatabase): AuthorizedDirectoryDao = db.authorizedDirectories()
}

package com.example.floatingdict

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [SavedWordEntity::class],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun wordDao(): WordDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        // 前台悬浮服务与 Activity 共用同一个 Room 实例，避免重复打开数据库。
        // 数据库文件名与旧版 word_book.db 区分开，避免旧表结构触发 schema 校验崩溃。
        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "floating_dict.db"
                ).build().also { instance = it }
            }
        }
    }
}

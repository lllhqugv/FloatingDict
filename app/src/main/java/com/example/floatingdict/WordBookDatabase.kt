package com.example.floatingdict

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [VocabEntity::class],
    version = 1,
    exportSchema = false
)
abstract class WordBookDatabase : RoomDatabase() {

    abstract fun vocabDao(): VocabDao

    companion object {
        @Volatile
        private var instance: WordBookDatabase? = null

        // 服务与 Activity 共用同一个 Room 实例，避免重复打开数据库。
        fun getInstance(context: Context): WordBookDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    WordBookDatabase::class.java,
                    "word_book.db"
                ).build().also { instance = it }
            }
        }
    }
}

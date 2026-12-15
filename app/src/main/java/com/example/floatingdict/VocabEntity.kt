package com.example.floatingdict

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 生词本条目。
 *
 * word 建唯一索引：同一单词/短语只保留一条，避免重复收藏；
 * proficiency 用 0..5 表示熟练度，reviewCount/lastReviewedAt 记录复习次数与时间。
 */
@Entity(
    tableName = "vocab",
    indices = [Index(value = ["word"], unique = true)]
)
data class VocabEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val word: String,
    val meaning: String,
    val phonetic: String = "",
    val synonyms: String = "",
    val sourceSentence: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val proficiency: Int = 0,
    val reviewCount: Int = 0,
    val lastReviewedAt: Long = 0L
)

/**
 * 词卡收藏时传给数据层的原始内容，避免 UI 直接依赖 Room 实体字段顺序。
 */
data class VocabSaveRequest(
    val word: String,
    val meaning: String,
    val phonetic: String = "",
    val synonyms: String = "",
    val sourceSentence: String = ""
)

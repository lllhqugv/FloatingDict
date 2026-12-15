package com.example.floatingdict

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * 生词本条目：完整保存双击词卡的双层释义与原句。
 * otherMeanings 是字符串列表，Room 没有内置 List 列类型，这里统一存成 JSON 数组字符串。
 */
@Entity(
    tableName = "saved_words",
    indices = [Index(value = ["word"], unique = true)]
)
data class SavedWordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val word: String,
    val phonetic: String,
    val contextMeaning: String,
    val otherMeanings: String,
    val simpleSynonym: String,
    val originalSentence: String,
    val createdAt: Long = System.currentTimeMillis()
)

private val meaningsGson = Gson()

fun encodeOtherMeanings(meanings: List<String>): String = meaningsGson.toJson(meanings)

fun decodeOtherMeanings(raw: String): List<String> {
    if (raw.isBlank()) return emptyList()
    return try {
        val type = object : TypeToken<List<String>>() {}.type
        meaningsGson.fromJson<List<String>>(raw, type) ?: emptyList()
    } catch (error: Exception) {
        emptyList()
    }
}

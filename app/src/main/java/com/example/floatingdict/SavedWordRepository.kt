package com.example.floatingdict

import android.content.Context
import kotlinx.coroutines.flow.Flow

/**
 * 生词本数据入口：悬浮词卡负责写入/更新，主界面负责搜索、展示与删除。
 * Room 的挂起方法已在内部切到 IO，无需调用方再包 withContext。
 */
class SavedWordRepository private constructor(private val dao: WordDao) {

    fun observeAll(): Flow<List<SavedWordEntity>> = dao.observeAll()

    fun search(query: String): Flow<List<SavedWordEntity>> = dao.search(query.trim())

    /**
     * 已收录则更新释义、原句并保留 id 与创建时间；未收录则新增。
     * @return true 表示新增成功，false 表示该词此前已收录并已更新。
     */
    suspend fun saveOrUpdate(detail: WordDetail, originalSentence: String): Boolean {
        val existing = dao.findByWord(detail.word)
        if (existing != null) {
            dao.update(
                existing.copy(
                    phonetic = detail.phonetic,
                    contextMeaning = detail.contextMeaning,
                    otherMeanings = encodeOtherMeanings(detail.otherMeanings),
                    simpleSynonym = detail.simpleSynonym,
                    originalSentence = originalSentence
                )
            )
            return false
        }
        val rowId = dao.insert(
            SavedWordEntity(
                word = detail.word,
                phonetic = detail.phonetic,
                contextMeaning = detail.contextMeaning,
                otherMeanings = encodeOtherMeanings(detail.otherMeanings),
                simpleSynonym = detail.simpleSynonym,
                originalSentence = originalSentence
            )
        )
        return rowId != -1L
    }

    suspend fun delete(entity: SavedWordEntity) {
        dao.deleteById(entity.id)
    }

    companion object {
        fun create(context: Context): SavedWordRepository {
            return SavedWordRepository(AppDatabase.getInstance(context).wordDao())
        }
    }
}

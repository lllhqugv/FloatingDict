package com.example.floatingdict

import android.content.Context
import kotlinx.coroutines.flow.Flow

/**
 * 生词本数据入口：悬浮词卡负责写入，主界面负责列表与复习。
 * Room 的挂起方法已在内部切到 IO，无需调用方再包 withContext。
 */
class VocabRepository private constructor(private val dao: VocabDao) {

    fun observeAll(): Flow<List<VocabEntity>> = dao.observeAll()

    /**
     * @return true 表示新增成功，false 表示该词已在生词本中。
     */
    suspend fun saveIfAbsent(request: VocabSaveRequest): Boolean {
        if (dao.findByWord(request.word) != null) return false
        val rowId = dao.insert(
            VocabEntity(
                word = request.word,
                meaning = request.meaning,
                phonetic = request.phonetic,
                synonyms = request.synonyms,
                sourceSentence = request.sourceSentence
            )
        )
        return rowId != -1L
    }

    suspend fun delete(entity: VocabEntity) {
        dao.deleteById(entity.id)
    }

    suspend fun markMastered(entity: VocabEntity) {
        dao.updateReview(
            id = entity.id,
            proficiency = (entity.proficiency + 1).coerceAtMost(MAX_PROFICIENCY),
            reviewCount = entity.reviewCount + 1,
            lastReviewedAt = System.currentTimeMillis()
        )
    }

    suspend fun markNeedsReview(entity: VocabEntity) {
        dao.updateReview(
            id = entity.id,
            proficiency = (entity.proficiency - 1).coerceAtLeast(0),
            reviewCount = entity.reviewCount + 1,
            lastReviewedAt = System.currentTimeMillis()
        )
    }

    companion object {
        const val MAX_PROFICIENCY = 5

        fun create(context: Context): VocabRepository {
            return VocabRepository(WordBookDatabase.getInstance(context).vocabDao())
        }
    }
}

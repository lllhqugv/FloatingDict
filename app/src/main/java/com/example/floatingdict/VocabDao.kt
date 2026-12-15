package com.example.floatingdict

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface VocabDao {

    @Query("SELECT * FROM vocab ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<VocabEntity>>

    @Query("SELECT * FROM vocab WHERE word = :word LIMIT 1")
    suspend fun findByWord(word: String): VocabEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: VocabEntity): Long

    @Query("DELETE FROM vocab WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query(
        "UPDATE vocab SET proficiency = :proficiency, reviewCount = :reviewCount, " +
            "lastReviewedAt = :lastReviewedAt WHERE id = :id"
    )
    suspend fun updateReview(
        id: Long,
        proficiency: Int,
        reviewCount: Int,
        lastReviewedAt: Long
    )
}

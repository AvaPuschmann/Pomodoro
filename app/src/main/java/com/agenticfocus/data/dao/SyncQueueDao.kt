package com.agenticfocus.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.agenticfocus.data.entity.SyncQueueEntity

@Dao
interface SyncQueueDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: SyncQueueEntity)

    @Query("SELECT * FROM sync_queue ORDER BY created_at ASC, rowid ASC")
    suspend fun getAll(): List<SyncQueueEntity>

    @Query("DELETE FROM sync_queue WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE sync_queue SET retry_count = retry_count + 1 WHERE id = :id")
    suspend fun incrementRetry(id: String)

    /** Retire les anciennes modifications en attente d'une ligne, remplacées par l'entrée [keepId]. */
    @Query("DELETE FROM sync_queue WHERE entity_id = :entityId AND entity_type = :entityType AND operation = 'UPSERT' AND id != :keepId")
    suspend fun deleteSupersededUpserts(entityId: String, entityType: String, keepId: String)

    @Query("DELETE FROM sync_queue WHERE entity_id = :entityId AND entity_type = :entityType")
    suspend fun deleteForEntity(entityId: String, entityType: String)
}

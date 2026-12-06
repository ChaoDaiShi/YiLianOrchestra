package com.yilian.orchestra

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "shared_snapshots", primaryKeys = ["profile", "id"])
data class SharedSnapshot(val profile: String, val id: String, val payload: String)

@Entity(tableName = "sync_outbox", indices = [Index(value = ["profile", "scope"], unique = true)])
data class PendingCommand(
    @PrimaryKey val id: String,
    val profile: String,
    val scope: String,
    val label: String,
    val path: String,
    val payload: String,
    val goalId: String? = null,
    val draftId: String? = null,
    val failure: String? = null,
    val createdAt: Long,
)

@Dao
interface SyncDao {
    @Query("SELECT * FROM shared_snapshots WHERE profile = :profile ORDER BY id")
    fun snapshots(profile: String): Flow<List<SharedSnapshot>>

    @Query("DELETE FROM shared_snapshots WHERE profile = :profile")
    suspend fun clearSnapshots(profile: String)

    @Upsert
    suspend fun saveSnapshots(rows: List<SharedSnapshot>)

    @Upsert
    suspend fun saveSnapshot(row: SharedSnapshot)

    @Query("SELECT * FROM shared_snapshots WHERE profile = :profile AND id = :id")
    suspend fun snapshot(profile: String, id: String): SharedSnapshot?

    @Query("SELECT * FROM sync_outbox WHERE profile = :profile ORDER BY createdAt, id")
    fun commands(profile: String): Flow<List<PendingCommand>>

    @Query("SELECT * FROM sync_outbox WHERE profile = :profile AND failure IS NULL ORDER BY createdAt, id")
    suspend fun waiting(profile: String): List<PendingCommand>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(item: PendingCommand): Long

    @Query("UPDATE sync_outbox SET failure = :message WHERE id = :id")
    suspend fun reject(id: String, message: String)

    @Query("DELETE FROM sync_outbox WHERE id = :id")
    suspend fun complete(id: String)

    @Query("DELETE FROM sync_outbox WHERE id = :id AND profile = :profile AND failure IS NOT NULL")
    suspend fun discardFailure(id: String, profile: String)

    @Query("DELETE FROM sync_outbox WHERE id = :id AND profile = :profile")
    suspend fun removeCommand(id: String, profile: String)
}

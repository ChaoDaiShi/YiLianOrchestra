package com.yilian.orchestra

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID
import java.time.OffsetDateTime
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "private_drafts")
data class PrivateDraft(
    @PrimaryKey val id: String,
    val original: String,
    val savedAt: Long,
    val sharedGoalId: String? = null,
)

@Entity(tableName = "private_schedule")
data class PrivateSchedule(
    @PrimaryKey val id: Int = 1,
    val startAt: String,
    val endAt: String,
) {
    val window: TimeWindow
        get() = TimeWindow(OffsetDateTime.parse(startAt), OffsetDateTime.parse(endAt))
}

@Dao
interface PrivateDao {
    @Query("SELECT * FROM private_drafts ORDER BY savedAt DESC")
    fun drafts(): Flow<List<PrivateDraft>>

    @Upsert
    suspend fun saveDraft(draft: PrivateDraft)

    @Query("UPDATE private_drafts SET original = :original, savedAt = :savedAt WHERE id = :draftId")
    suspend fun editDraft(draftId: String, original: String, savedAt: Long)

    @Query("UPDATE private_drafts SET sharedGoalId = :goalId WHERE id = :draftId")
    suspend fun linkSharedGoal(draftId: String, goalId: String)

    @Query("SELECT * FROM private_schedule WHERE id = 1")
    fun schedule(): Flow<PrivateSchedule?>

    @Upsert
    suspend fun saveSchedule(schedule: PrivateSchedule)

    @Query("DELETE FROM private_schedule WHERE id = 1")
    suspend fun clearSchedule()
}

@Database(
    entities = [PrivateDraft::class, PrivateSchedule::class, SharedSnapshot::class, PendingCommand::class, DeviceResult::class, LocalAgenda::class, AssistantEntry::class],
    version = 4,
    exportSchema = false,
)
abstract class PrivateDatabase : RoomDatabase() {
    abstract fun privateDao(): PrivateDao
    abstract fun syncDao(): SyncDao
    abstract fun fabricDao(): FabricDao
    abstract fun assistantDao(): AssistantDao

    companion object {
        fun open(context: Context): PrivateDatabase =
            Room.databaseBuilder(context, PrivateDatabase::class.java, "orchestra-private.db")
                .addMigrations(object : Migration(1, 2) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE shared_snapshots (profile TEXT NOT NULL, id TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(profile, id))",
                        )
                        db.execSQL(
                            """CREATE TABLE sync_outbox (
                                id TEXT NOT NULL PRIMARY KEY, profile TEXT NOT NULL, scope TEXT NOT NULL,
                                label TEXT NOT NULL, path TEXT NOT NULL, payload TEXT NOT NULL,
                                goalId TEXT, draftId TEXT, failure TEXT, createdAt INTEGER NOT NULL
                            )""",
                        )
                        db.execSQL("CREATE UNIQUE INDEX index_sync_outbox_profile_scope ON sync_outbox (profile, scope)")
                    }
                })
                .addMigrations(object : Migration(2, 3) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE fabric_device_journal (id TEXT NOT NULL PRIMARY KEY, profile TEXT NOT NULL, dispatch TEXT NOT NULL, output TEXT NOT NULL, observedAt TEXT NOT NULL, status TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE fabric_local_schedule (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, startAt TEXT NOT NULL, endAt TEXT NOT NULL)")
                    }
                })
                .addMigrations(object : Migration(3, 4) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE assistant_entries (id TEXT NOT NULL PRIMARY KEY, type TEXT NOT NULL, title TEXT NOT NULL, startAt TEXT, endAt TEXT, details TEXT NOT NULL, status TEXT NOT NULL)")
                    }
                })
                .build()
    }
}

class SessionStore(context: Context, endpoint: String) {
    private val storeName = if (endpoint == "http://10.0.2.2:8174") "orchestra-session"
    else "orchestra-session-${UUID.nameUUIDFromBytes(endpoint.toByteArray(Charsets.UTF_8))}"
    private val settings = context.getSharedPreferences(storeName, Context.MODE_PRIVATE)

    fun load(): Session? {
        val token = settings.getString("token", null) ?: return null
        val id = settings.getString("user_id", null) ?: return null
        val name = settings.getString("display_name", null) ?: return null
        return Session(id, name, token)
    }

    fun clear() { settings.edit().clear().apply() }

    fun save(session: Session) {
        settings.edit()
            .putString("user_id", session.userId)
            .putString("display_name", session.displayName)
            .putString("token", session.token)
            .apply()
    }
}

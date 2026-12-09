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
    entities = [
        PrivateDraft::class, PrivateSchedule::class, SharedSnapshot::class, PendingCommand::class,
        DeviceResult::class, LocalAgenda::class, AssistantEntry::class,
        LifeEventRow::class, LifeRecordRow::class, PersonalFabricRun::class, LifeAnalysisStamp::class,
        DailySource::class, DailyIntake::class, ObligationRevision::class, ObligationWorkspaceRow::class, ObligationProof::class,
    ],
    version = 9,
    exportSchema = false,
)
abstract class PrivateDatabase : RoomDatabase() {
    abstract fun privateDao(): PrivateDao
    abstract fun syncDao(): SyncDao
    abstract fun fabricDao(): FabricDao
    abstract fun assistantDao(): AssistantDao
    abstract fun lifeTwinDao(): LifeTwinDao
    abstract fun personalFabricDao(): PersonalFabricDao
    internal abstract fun dailyDao(): DailyDao
    internal abstract fun obligationDao(): ObligationDao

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
                .addMigrations(object : Migration(4, 5) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        createLifeTwinTables(db)
                        createPersonalFabricTable(db)
                    }
                })
                .addMigrations(object : Migration(5, 6) {
                    override fun migrate(db: SupportSQLiteDatabase) = createLifeTwinAnalysisTable(db)
                })
                .addMigrations(object : Migration(6, 7) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("ALTER TABLE assistant_entries ADD COLUMN profile TEXT NOT NULL DEFAULT 'device-local'")
                        db.execSQL("ALTER TABLE assistant_entries ADD COLUMN provenance TEXT NOT NULL DEFAULT 'UNKNOWN_PROVENANCE'")
                    }
                })
                .addMigrations(object : Migration(7, 8) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("""CREATE TABLE daily_sources (
                            profile TEXT NOT NULL, sourcePackage TEXT NOT NULL, label TEXT NOT NULL,
                            enabledAt INTEGER, retentionDays INTEGER NOT NULL, PRIMARY KEY(profile, sourcePackage)
                        )""")
                        db.execSQL("""CREATE TABLE daily_intake (
                            id TEXT NOT NULL PRIMARY KEY, profile TEXT NOT NULL, sourceApp TEXT NOT NULL,
                            sourcePackage TEXT NOT NULL, notificationKey TEXT, receivedAt INTEGER,
                            capturedAt INTEGER NOT NULL, expiresAt INTEGER NOT NULL,
                            contentAvailable INTEGER NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL,
                            sourceReference TEXT NOT NULL, contentDigest TEXT NOT NULL,
                            privacyScope TEXT NOT NULL, provenance TEXT NOT NULL, processingStatus TEXT NOT NULL,
                            sourceStatus TEXT NOT NULL, payload TEXT NOT NULL, revision INTEGER NOT NULL,
                            entryId TEXT, candidateKey TEXT NOT NULL, updatedAt INTEGER NOT NULL
                        )""")
                        db.execSQL("CREATE INDEX index_daily_intake_profile_sourcePackage_sourceReference ON daily_intake (profile, sourcePackage, sourceReference)")
                        db.execSQL("CREATE INDEX index_daily_intake_profile_candidateKey ON daily_intake (profile, candidateKey)")
                        db.execSQL("CREATE INDEX index_daily_intake_profile_entryId ON daily_intake (profile, entryId)")
                    }
                })
                .addMigrations(object : Migration(8, 9) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("""CREATE TABLE obligation_revisions (
                            obligationId TEXT NOT NULL, revision INTEGER NOT NULL, changedAt INTEGER NOT NULL,
                            origin TEXT NOT NULL, evidenceId TEXT, `before` TEXT NOT NULL, `after` TEXT NOT NULL,
                            PRIMARY KEY(obligationId, revision),
                            FOREIGN KEY(obligationId) REFERENCES assistant_entries(id) ON UPDATE NO ACTION ON DELETE CASCADE
                        )""")
                        db.execSQL("""CREATE TABLE obligation_workspaces (
                            obligationId TEXT NOT NULL PRIMARY KEY, payload TEXT NOT NULL,
                            FOREIGN KEY(obligationId) REFERENCES assistant_entries(id) ON UPDATE NO ACTION ON DELETE CASCADE
                        )""")
                        db.execSQL("""CREATE TABLE obligation_proofs (
                            id TEXT NOT NULL PRIMARY KEY, obligationId TEXT NOT NULL, label TEXT NOT NULL,
                            digest TEXT, source TEXT NOT NULL, recordedAt INTEGER NOT NULL, entryStatus TEXT NOT NULL,
                            FOREIGN KEY(obligationId) REFERENCES assistant_entries(id) ON UPDATE NO ACTION ON DELETE CASCADE
                        )""")
                        db.execSQL("CREATE INDEX index_obligation_proofs_obligationId ON obligation_proofs (obligationId)")
                    }
                })
                .build()
    }
}

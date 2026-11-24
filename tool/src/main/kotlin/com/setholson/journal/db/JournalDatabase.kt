package com.setholson.journal.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(
    tableName = "journal_entries",
    indices = [
        Index(value = ["month", "dayOfMonth"]),
        Index(value = ["createdAtEpochMs"]),
        Index(value = ["externalId"]),
    ],
)
data class JournalEntryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val externalId: String = "",
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val year: Int,
    val month: Int,
    val dayOfMonth: Int,
    val title: String = "",
    val body: String = "",
    val promptUsed: String = "",
    val mood: String = "NONE",
    val tagsCsv: String = "",
    val locationName: String = "",
    val weatherSummary: String = "",
    val circumstances: String = "",
    val photoPathsJson: String = "[]",
    @ColumnInfo(defaultValue = "'[]'")
    val audioPathsJson: String = "[]",
    val starred: Boolean = false,
    val sourceApp: String = "Light Journal",
)

@Entity(tableName = "wellness_sessions")
data class WellnessSessionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val completedAtEpochMs: Long,
    val dateIso: String,
    val type: String, // "Meditation" or "Breathing"
    val durationSeconds: Int,
    val notes: String = "",
)

@Entity(tableName = "journal_settings")
data class JournalSettingEntity(
    @PrimaryKey
    val key: String,
    val value: String,
)

@Entity(
    tableName = "pending_transcriptions",
    indices = [Index(value = ["createdAtEpochMs"])],
)
data class PendingTranscriptionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val photoFileName: String,
    val originalFileName: String = "",
    val status: String = "QUEUED",
    val detectedDateIso: String = "",
    val title: String = "",
    val transcribedText: String = "",
    val errorMessage: String = "",
    val createdAtEpochMs: Long,
)

@Dao
interface JournalDao {
    @Query("SELECT * FROM journal_entries ORDER BY createdAtEpochMs DESC")
    suspend fun getAllEntriesDesc(): List<JournalEntryEntity>

    @Query("SELECT * FROM journal_entries WHERE id = :id LIMIT 1")
    suspend fun getEntryById(id: Long): JournalEntryEntity?

    @Query("SELECT * FROM journal_entries WHERE externalId = :externalId AND externalId != '' LIMIT 1")
    suspend fun getEntryByExternalId(externalId: String): JournalEntryEntity?

    @Query(
        "SELECT * FROM journal_entries " +
            "WHERE month = :month AND dayOfMonth = :dayOfMonth AND year < :currentYear " +
            "ORDER BY year DESC, createdAtEpochMs DESC"
    )
    suspend fun getOnThisDayEntries(month: Int, dayOfMonth: Int, currentYear: Int): List<JournalEntryEntity>

    @Query(
        "SELECT * FROM journal_entries " +
            "WHERE year = :year AND month = :month AND dayOfMonth = :dayOfMonth " +
            "ORDER BY createdAtEpochMs DESC"
    )
    suspend fun getEntriesForDate(year: Int, month: Int, dayOfMonth: Int): List<JournalEntryEntity>

    @Query("SELECT * FROM journal_entries WHERE starred = 1 ORDER BY createdAtEpochMs DESC")
    suspend fun getStarredEntries(): List<JournalEntryEntity>

    @Query("SELECT * FROM journal_entries WHERE photoPathsJson != '[]' AND photoPathsJson != '' ORDER BY createdAtEpochMs DESC")
    suspend fun getEntriesWithPhotos(): List<JournalEntryEntity>

    @Query("SELECT * FROM journal_entries WHERE audioPathsJson != '[]' AND audioPathsJson != '' ORDER BY createdAtEpochMs DESC")
    suspend fun getEntriesWithAudio(): List<JournalEntryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntry(entry: JournalEntryEntity): Long

    @Query("DELETE FROM journal_entries WHERE id = :id")
    suspend fun deleteEntry(id: Long)

    @Query("SELECT * FROM wellness_sessions ORDER BY completedAtEpochMs DESC")
    suspend fun getAllWellnessSessions(): List<WellnessSessionEntity>

    @Query("SELECT COUNT(*) FROM wellness_sessions WHERE dateIso = :dateIso")
    suspend fun countWellnessSessionsOnDate(dateIso: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertWellnessSession(session: WellnessSessionEntity): Long

    @Query("SELECT value FROM journal_settings WHERE key = :key LIMIT 1")
    suspend fun getSetting(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putSetting(setting: JournalSettingEntity)

    @Query("SELECT * FROM pending_transcriptions ORDER BY createdAtEpochMs ASC, id ASC")
    suspend fun getAllPendingTranscriptions(): List<PendingTranscriptionEntity>

    @Query("SELECT * FROM pending_transcriptions WHERE id = :id LIMIT 1")
    suspend fun getPendingTranscriptionById(id: Long): PendingTranscriptionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPendingTranscription(entity: PendingTranscriptionEntity): Long

    @Query("DELETE FROM pending_transcriptions WHERE id = :id")
    suspend fun deletePendingTranscription(id: Long)
}

@Database(
    entities = [
        JournalEntryEntity::class,
        WellnessSessionEntity::class,
        JournalSettingEntity::class,
        PendingTranscriptionEntity::class,
    ],
    version = 3,
    exportSchema = false,
)
abstract class JournalDatabase : RoomDatabase() {
    abstract fun journalDao(): JournalDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE journal_entries ADD COLUMN audioPathsJson TEXT NOT NULL DEFAULT '[]'")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS pending_transcriptions (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        photoFileName TEXT NOT NULL,
                        originalFileName TEXT NOT NULL,
                        status TEXT NOT NULL,
                        detectedDateIso TEXT NOT NULL,
                        title TEXT NOT NULL,
                        transcribedText TEXT NOT NULL,
                        errorMessage TEXT NOT NULL,
                        createdAtEpochMs INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_pending_transcriptions_createdAtEpochMs ON pending_transcriptions (createdAtEpochMs)",
                )
            }
        }
    }
}

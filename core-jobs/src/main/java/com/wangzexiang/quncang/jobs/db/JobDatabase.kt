package com.wangzexiang.quncang.jobs.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.wangzexiang.quncang.jobs.db.dao.DownloadItemDao
import com.wangzexiang.quncang.jobs.db.dao.ExportJobDao
import com.wangzexiang.quncang.jobs.db.dao.JobEventDao
import com.wangzexiang.quncang.jobs.db.dao.MessageItemDao
import com.wangzexiang.quncang.jobs.db.dao.OutputArtifactDao
import com.wangzexiang.quncang.jobs.db.dao.ArtifactCleanupIntentDao
import com.wangzexiang.quncang.jobs.db.dao.JobExecutionDao
import com.wangzexiang.quncang.jobs.db.dao.JobResultDao
import com.wangzexiang.quncang.jobs.db.dao.FailedItemRetryDao
import com.wangzexiang.quncang.jobs.db.dao.TempCleanupDao
import com.wangzexiang.quncang.jobs.db.dao.QuickSaveRequestDao
import com.wangzexiang.quncang.jobs.db.dao.ArchiveSeriesDao
import com.wangzexiang.quncang.jobs.db.dao.ArchiveVolumeDao
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.JobEventEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.db.entity.ArtifactCleanupIntentEntity
import com.wangzexiang.quncang.jobs.db.entity.QuickSaveRequestEntity
import com.wangzexiang.quncang.jobs.db.entity.ArchiveSeriesEntity
import com.wangzexiang.quncang.jobs.db.entity.SeriesAnchorEntity
import com.wangzexiang.quncang.jobs.db.entity.ArchiveVolumeEntity

@Database(
    entities = [
        ExportJobEntity::class,
        AccountEntity::class,
        JobSenderSelectionEntity::class,
        MessageItemEntity::class,
        DownloadItemEntity::class,
        JobEventEntity::class,
        OutputArtifactEntity::class,
        ArtifactCleanupIntentEntity::class,
        QuickSaveRequestEntity::class,
        ArchiveSeriesEntity::class,
        SeriesAnchorEntity::class,
        ArchiveVolumeEntity::class,
    ],
    version = 12,
    exportSchema = true,
)
@TypeConverters(JobTypeConverters::class)
abstract class JobDatabase : RoomDatabase() {
    abstract fun exportJobDao(): ExportJobDao
    abstract fun messageItemDao(): MessageItemDao
    abstract fun downloadItemDao(): DownloadItemDao
    abstract fun jobEventDao(): JobEventDao
    abstract fun outputArtifactDao(): OutputArtifactDao
    abstract fun artifactCleanupIntentDao(): ArtifactCleanupIntentDao
    abstract fun jobExecutionDao(): JobExecutionDao
    abstract fun jobResultDao(): JobResultDao
    abstract fun failedItemRetryDao(): FailedItemRetryDao
    abstract fun tempCleanupDao(): TempCleanupDao
    abstract fun quickSaveRequestDao(): QuickSaveRequestDao
    abstract fun archiveSeriesDao(): ArchiveSeriesDao
    abstract fun archiveVolumeDao(): ArchiveVolumeDao

    companion object {
        const val DATABASE_NAME = "telegram-archiver-jobs.db"

        fun create(context: Context): JobDatabase =
            Room.databaseBuilder(context.applicationContext, JobDatabase::class.java, DATABASE_NAME)
                .addMigrations(
                    MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                    MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                )
                .build()
    }
}

val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN archiveVolumePlanCount INTEGER")
        // v11 stored the immutable count redundantly on each volume row. Backfill only when the
        // rows themselves prove a complete, continuous 1..N plan. Empty and malformed legacy
        // plans deliberately remain NULL so the v12 reducer fails closed; a genuine zero-volume
        // plan will be recorded lazily by the generator on its next verified execution.
        database.execSQL(
            """
            UPDATE export_jobs
            SET archiveVolumePlanCount = (
                SELECT COUNT(*) FROM archive_volumes v WHERE v.jobId = export_jobs.jobId
            )
            WHERE zipPackagingPolicy = 'INDEPENDENT_VOLUMES'
              AND (SELECT COUNT(*) FROM archive_volumes v WHERE v.jobId = export_jobs.jobId) > 0
              AND (SELECT MIN(v.volumeIndex) FROM archive_volumes v WHERE v.jobId = export_jobs.jobId) = 1
              AND (SELECT MAX(v.volumeIndex) FROM archive_volumes v WHERE v.jobId = export_jobs.jobId) =
                  (SELECT COUNT(*) FROM archive_volumes v WHERE v.jobId = export_jobs.jobId)
              AND NOT EXISTS (
                  SELECT 1 FROM archive_volumes v
                  WHERE v.jobId = export_jobs.jobId
                    AND v.expectedVolumeCount != (
                        SELECT COUNT(*) FROM archive_volumes all_v
                        WHERE all_v.jobId = export_jobs.jobId
                    )
              )
            """.trimIndent(),
        )
    }
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(database: SupportSQLiteDatabase) {
        // Rebuild the FK graph from leaf to root. Temporary copies prevent ON DELETE CASCADE
        // from discarding v1 rows while export_jobs gains its account foreign key.
        listOf("job_events", "download_items", "message_items", "job_sender_selections", "export_jobs")
            .forEach { table -> database.execSQL("CREATE TEMP TABLE v1_$table AS SELECT * FROM $table") }
        listOf("job_events", "download_items", "message_items", "job_sender_selections", "export_jobs")
            .forEach(database::execSQLDropTable)

        database.execSQL("""CREATE TABLE IF NOT EXISTS `accounts` (`accountLocalId` TEXT NOT NULL, `encryptedDisplayName` BLOB, `encryptedPhoneNumber` BLOB, `lastAuthenticatedAtEpochMillis` INTEGER, `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`accountLocalId`))""")
        database.execSQL("""INSERT INTO accounts(accountLocalId, createdAtEpochMillis, updatedAtEpochMillis) SELECT accountLocalId, MIN(createdAtEpochMillis), MAX(updatedAtEpochMillis) FROM v1_export_jobs GROUP BY accountLocalId""")
        database.execSQL("""CREATE TABLE IF NOT EXISTS `export_jobs` (`jobId` TEXT NOT NULL, `parentJobId` TEXT, `accountLocalId` TEXT NOT NULL, `chatId` INTEGER NOT NULL, `encryptedChatTitle` BLOB, `rangeStartEpochSeconds` INTEGER, `rangeEndEpochSeconds` INTEGER, `includedTypeFlags` INTEGER NOT NULL, `encryptedTargetTreeUri` BLOB NOT NULL, `state` TEXT NOT NULL, `resumeFromState` TEXT, `ownerRunToken` TEXT, `ownerLeaseUntilEpochMillis` INTEGER, `scanNextFromMessageId` INTEGER, `checkpointVersion` INTEGER NOT NULL, `expectedItems` INTEGER NOT NULL, `scannedItems` INTEGER NOT NULL, `downloadedItems` INTEGER NOT NULL, `verifiedItems` INTEGER NOT NULL, `copiedItems` INTEGER NOT NULL, `failedItems` INTEGER NOT NULL, `expectedBytes` INTEGER NOT NULL, `copiedBytes` INTEGER NOT NULL, `retryAtEpochMillis` INTEGER, `lastFailureCode` TEXT, `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`jobId`), FOREIGN KEY(`accountLocalId`) REFERENCES `accounts`(`accountLocalId`) ON UPDATE NO ACTION ON DELETE CASCADE )""")
        database.execSQL("""INSERT INTO export_jobs(jobId,parentJobId,accountLocalId,chatId,encryptedChatTitle,rangeStartEpochSeconds,rangeEndEpochSeconds,includedTypeFlags,encryptedTargetTreeUri,state,resumeFromState,ownerRunToken,ownerLeaseUntilEpochMillis,scanNextFromMessageId,checkpointVersion,expectedItems,scannedItems,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,retryAtEpochMillis,lastFailureCode,createdAtEpochMillis,updatedAtEpochMillis) SELECT jobId,parentJobId,accountLocalId,chatId,encryptedChatTitle,rangeStartEpochSeconds,rangeEndEpochSeconds,includedTypeFlags,encryptedTargetTreeUri,CASE WHEN state IN ('SCANNING','PROBING','DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP') THEN 'INTERRUPTED' ELSE state END,CASE WHEN state IN ('SCANNING','PROBING','DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING','VERIFYING_ZIP') THEN state ELSE resumeFromState END,NULL,NULL,scanNextFromMessageId,checkpointVersion,MAX(expectedItems,scannedItems),scannedItems,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,retryAtEpochMillis,lastFailureCode,createdAtEpochMillis,updatedAtEpochMillis FROM v1_export_jobs""")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_export_jobs_state_updatedAtEpochMillis` ON `export_jobs` (`state`, `updatedAtEpochMillis`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_export_jobs_accountLocalId` ON `export_jobs` (`accountLocalId`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_export_jobs_parentJobId` ON `export_jobs` (`parentJobId`)")

        database.execSQL("""CREATE TABLE IF NOT EXISTS `job_sender_selections` (`jobId` TEXT NOT NULL, `senderId` INTEGER NOT NULL, `senderKind` TEXT NOT NULL, `encryptedDisplayName` BLOB, PRIMARY KEY(`jobId`, `senderId`, `senderKind`), FOREIGN KEY(`jobId`) REFERENCES `export_jobs`(`jobId`) ON UPDATE NO ACTION ON DELETE CASCADE )""")
        database.execSQL("INSERT INTO job_sender_selections SELECT * FROM v1_job_sender_selections")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_job_sender_selections_jobId` ON `job_sender_selections` (`jobId`)")
        database.execSQL("""CREATE TABLE IF NOT EXISTS `message_items` (`jobId` TEXT NOT NULL, `chatId` INTEGER NOT NULL, `messageId` INTEGER NOT NULL, `ordinal` INTEGER NOT NULL, `senderId` INTEGER NOT NULL, `senderKind` TEXT NOT NULL, `sentAtEpochSeconds` INTEGER NOT NULL, `messageType` TEXT NOT NULL, `albumId` INTEGER, `encryptedContentPayload` BLOB, `encryptedMediaReference` BLOB, `status` TEXT NOT NULL, `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`jobId`, `chatId`, `messageId`), FOREIGN KEY(`jobId`) REFERENCES `export_jobs`(`jobId`) ON UPDATE NO ACTION ON DELETE CASCADE )""")
        database.execSQL("INSERT INTO message_items SELECT * FROM v1_message_items")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_message_items_jobId` ON `message_items` (`jobId`)")
        database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_message_items_jobId_ordinal` ON `message_items` (`jobId`, `ordinal`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_message_items_jobId_status` ON `message_items` (`jobId`, `status`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_message_items_jobId_senderId` ON `message_items` (`jobId`, `senderId`)")
        database.execSQL("""CREATE TABLE IF NOT EXISTS `download_items` (`jobId` TEXT NOT NULL, `chatId` INTEGER NOT NULL, `messageId` INTEGER NOT NULL, `tdlibFileId` INTEGER, `mediaKind` TEXT NOT NULL, `mimeType` TEXT, `expectedBytes` INTEGER, `downloadedBytes` INTEGER NOT NULL, `actualBytes` INTEGER, `sha256` TEXT, `decodedWidth` INTEGER, `decodedHeight` INTEGER, `durationMillis` INTEGER, `tailSampleTimeMillis` INTEGER, `decodedTailFrame` INTEGER, `tempRelativeName` TEXT, `targetRelativeName` TEXT NOT NULL, `encryptedTargetDocumentUri` BLOB, `status` TEXT NOT NULL, `attemptCount` INTEGER NOT NULL, `attemptGeneration` INTEGER NOT NULL, `downloadedMilestone` INTEGER NOT NULL, `verifiedMilestone` INTEGER NOT NULL, `copiedMilestone` INTEGER NOT NULL, `failedMilestone` INTEGER NOT NULL, `retryAtEpochMillis` INTEGER, `failureCode` TEXT, `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`jobId`, `chatId`, `messageId`), FOREIGN KEY(`jobId`, `chatId`, `messageId`) REFERENCES `message_items`(`jobId`, `chatId`, `messageId`) ON UPDATE NO ACTION ON DELETE CASCADE )""")
        // v1 had no durable output-artifact journal or attempt generation. Even a row labelled
        // VERIFIED/COPIED/PACKED cannot prove that its private temp file or SAF result still
        // matches its evidence. Active jobs restart those rows; terminal jobs expose them as
        // retryable PARTIAL items instead of claiming success. Failure rows remain failures.
        database.execSQL(
            """INSERT INTO download_items(jobId,chatId,messageId,tdlibFileId,mediaKind,mimeType,expectedBytes,downloadedBytes,actualBytes,sha256,decodedWidth,decodedHeight,durationMillis,tailSampleTimeMillis,decodedTailFrame,tempRelativeName,targetRelativeName,encryptedTargetDocumentUri,status,attemptCount,attemptGeneration,downloadedMilestone,verifiedMilestone,copiedMilestone,failedMilestone,retryAtEpochMillis,failureCode,createdAtEpochMillis,updatedAtEpochMillis)
               SELECT d.jobId,d.chatId,d.messageId,NULL,d.mediaKind,d.mimeType,d.expectedBytes,
                 0,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,d.targetRelativeName,NULL,
                 CASE
                   WHEN d.status IN ('FAILED','MISSING','PARTIAL') THEN d.status
                   WHEN j.state IN ('COMPLETED','PARTIAL','FAILED','CANCELLED') THEN 'PARTIAL'
                   WHEN d.status='RETRY_WAIT' THEN 'RETRY_WAIT'
                   ELSE 'PENDING'
                 END,
                 CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL','RETRY_WAIT')
                   THEN d.attemptCount ELSE 0 END,
                 0,0,0,0,
                 CASE WHEN d.status IN ('FAILED','MISSING','PARTIAL')
                   OR (j.state IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
                     AND d.status NOT IN ('FAILED','MISSING','PARTIAL')) THEN 1 ELSE 0 END,
                 CASE WHEN j.state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')
                   AND d.status='RETRY_WAIT' THEN d.retryAtEpochMillis ELSE NULL END,
                 CASE
                   WHEN d.status IN ('FAILED','MISSING','PARTIAL','RETRY_WAIT') THEN d.failureCode
                   WHEN j.state IN ('COMPLETED','PARTIAL','FAILED','CANCELLED') THEN 'INTEGRITY_FAILED'
                   ELSE NULL
                 END,
                 d.createdAtEpochMillis,d.updatedAtEpochMillis
               FROM v1_download_items d JOIN v1_export_jobs j ON j.jobId=d.jobId""",
        )
        // Counters must describe the conservative rows above, not legacy labels that no longer
        // carry sufficient evidence under the v2+ checkpoint contract.
        database.execSQL(
            """UPDATE export_jobs SET
                 downloadedItems=(SELECT COUNT(*) FROM download_items d
                   WHERE d.jobId=export_jobs.jobId AND d.downloadedMilestone=1),
                 verifiedItems=(SELECT COUNT(*) FROM download_items d
                   WHERE d.jobId=export_jobs.jobId AND d.verifiedMilestone=1),
                 copiedItems=(SELECT COUNT(*) FROM download_items d
                   WHERE d.jobId=export_jobs.jobId AND d.copiedMilestone=1),
                 failedItems=(SELECT COUNT(*) FROM download_items d
                   WHERE d.jobId=export_jobs.jobId AND d.failedMilestone=1),
                 copiedBytes=COALESCE((SELECT SUM(CASE WHEN d.copiedMilestone=1
                   THEN COALESCE(d.actualBytes,0) ELSE 0 END) FROM download_items d
                   WHERE d.jobId=export_jobs.jobId),0)""",
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_download_items_jobId_chatId_messageId` ON `download_items` (`jobId`, `chatId`, `messageId`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_download_items_jobId_status_retryAtEpochMillis` ON `download_items` (`jobId`, `status`, `retryAtEpochMillis`)")
        database.execSQL("""CREATE TABLE IF NOT EXISTS `job_events` (`eventId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `jobId` TEXT NOT NULL, `eventType` TEXT NOT NULL, `failureCode` TEXT, `itemOrdinal` INTEGER, `occurredAtEpochMillis` INTEGER NOT NULL, FOREIGN KEY(`jobId`) REFERENCES `export_jobs`(`jobId`) ON UPDATE NO ACTION ON DELETE CASCADE )""")
        database.execSQL("INSERT INTO job_events SELECT * FROM v1_job_events")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_job_events_jobId_occurredAtEpochMillis` ON `job_events` (`jobId`, `occurredAtEpochMillis`)")
        listOf("job_events", "download_items", "message_items", "job_sender_selections", "export_jobs")
            .forEach { database.execSQL("DROP TABLE v1_$it") }
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN scanVisitedItems INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN textItems INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN photoItems INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN videoItems INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN documentItems INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN otherItems INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN unknownSizeItems INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN sizeKnowledge TEXT NOT NULL DEFAULT 'UNVERIFIED'")
        database.execSQL("UPDATE export_jobs SET scanVisitedItems = scannedItems")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """CREATE TABLE IF NOT EXISTS `output_artifacts` (`jobId` TEXT NOT NULL, `artifactKey` TEXT NOT NULL, `attemptGeneration` INTEGER NOT NULL, `kind` TEXT NOT NULL, `encryptedRequestedDisplayName` BLOB NOT NULL, `encryptedActualDisplayName` BLOB, `encryptedStagingDocumentUri` BLOB NOT NULL, `encryptedDocumentUri` BLOB, `sourceBytes` INTEGER NOT NULL, `sourceSha256` TEXT NOT NULL, `targetBytes` INTEGER, `targetSha256` TEXT, `phase` TEXT NOT NULL, `renameCapability` TEXT NOT NULL, `failureCode` TEXT, `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`jobId`, `artifactKey`, `attemptGeneration`), FOREIGN KEY(`jobId`) REFERENCES `export_jobs`(`jobId`) ON UPDATE NO ACTION ON DELETE CASCADE )""",
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_output_artifacts_jobId` ON `output_artifacts` (`jobId`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_output_artifacts_jobId_phase` ON `output_artifacts` (`jobId`, `phase`)")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("""CREATE TABLE IF NOT EXISTS `artifact_cleanup_intents` (`intentId` TEXT NOT NULL, `jobId` TEXT NOT NULL, `artifactKey` TEXT NOT NULL, `attemptGeneration` INTEGER NOT NULL, `candidateToken` TEXT NOT NULL, `encryptedParentUri` BLOB NOT NULL, `encryptedDocumentUri` BLOB, `reason` TEXT NOT NULL, `state` TEXT NOT NULL, `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`intentId`), FOREIGN KEY(`jobId`) REFERENCES `export_jobs`(`jobId`) ON UPDATE NO ACTION ON DELETE CASCADE )""")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_artifact_cleanup_intents_jobId` ON `artifact_cleanup_intents` (`jobId`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_artifact_cleanup_intents_jobId_state` ON `artifact_cleanup_intents` (`jobId`, `state`)")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(database: SupportSQLiteDatabase) {
        // Nullable by design: v5 PRECREATE rows have no trustworthy source evidence and
        // must remain pending for explicit recovery instead of being guessed/deleted.
        database.execSQL("ALTER TABLE artifact_cleanup_intents ADD COLUMN expectedSourceBytes INTEGER")
        database.execSQL("ALTER TABLE artifact_cleanup_intents ADD COLUMN encryptedExpectedSourceSha256 BLOB")
    }
}

val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN executionGeneration INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN executionBackend TEXT NOT NULL DEFAULT 'NONE'")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN requestedAction TEXT NOT NULL DEFAULT 'NONE'")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN requestedActionGeneration INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN networkPolicy TEXT NOT NULL DEFAULT 'UNMETERED'")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN requiresCharging INTEGER NOT NULL DEFAULT 1")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN resourcePauseReason TEXT")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN lastStopReason TEXT")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN protectedObserved INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN protectedGateStatus TEXT NOT NULL DEFAULT 'NOT_REQUIRED'")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN gateEvidenceEpochMillis INTEGER")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN gateEvidenceVersion INTEGER NOT NULL DEFAULT 0")
        // Preserve v6 behavior (which always produced ZIP) when the user's prior choice was not
        // persisted. New jobs record the actual UI choice.
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN outputMode TEXT NOT NULL DEFAULT 'FOLDER_AND_ZIP'")
        database.execSQL("ALTER TABLE message_items ADD COLUMN editDateEpochSeconds INTEGER NOT NULL DEFAULT 0")
        database.execSQL("ALTER TABLE message_items ADD COLUMN replyToMessageId INTEGER")
        // v6 never persisted whether a task encountered protected content. Existing prepared or
        // resumable tasks therefore cannot honestly inherit NOT_REQUIRED. Fail closed and require
        // the user to run Gate again (or create a fresh task) before any background download.
        database.execSQL(
            """UPDATE export_jobs SET state='PAUSED_RESOURCE', resumeFromState='PROBING',
               protectedObserved=1, protectedGateStatus='REQUIRED', gateEvidenceEpochMillis=NULL,
               gateEvidenceVersion=1, resourcePauseReason='GATE_EVIDENCE_EXPIRED',
               lastStopReason='CONSTRAINTS', ownerRunToken=NULL, ownerLeaseUntilEpochMillis=NULL
               WHERE state IN ('READY','DOWNLOADING','VERIFYING','WRITING_OUTPUT','ZIPPING',
                 'VERIFYING_ZIP','PAUSED_USER','PAUSED_PERMISSION','PAUSED_RESOURCE','INTERRUPTED')""",
        )
    }
}

val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN tempCleanupOwnerToken TEXT")
        database.execSQL("ALTER TABLE export_jobs ADD COLUMN tempCleanupLeaseUntilEpochMillis INTEGER")
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS index_export_jobs_accountLocalId_createdAtEpochMillis " +
                "ON export_jobs(accountLocalId, createdAtEpochMillis)",
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS index_export_jobs_accountLocalId_parentJobId " +
                "ON export_jobs(accountLocalId, parentJobId)",
        )
    }
}

val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "ALTER TABLE export_jobs ADD COLUMN jobPurpose TEXT NOT NULL DEFAULT 'ARCHIVE'",
        )
    }
}

val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """CREATE TABLE IF NOT EXISTS `quick_save_requests` (`accountLocalId` TEXT NOT NULL, `requestFingerprint` TEXT NOT NULL, `jobId` TEXT NOT NULL, `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`accountLocalId`, `requestFingerprint`), FOREIGN KEY(`accountLocalId`) REFERENCES `accounts`(`accountLocalId`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`jobId`) REFERENCES `export_jobs`(`jobId`) ON UPDATE NO ACTION ON DELETE CASCADE )""",
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_quick_save_requests_accountLocalId` " +
                "ON `quick_save_requests` (`accountLocalId`)",
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_quick_save_requests_jobId` " +
                "ON `quick_save_requests` (`jobId`)",
        )
    }
}

val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """CREATE TABLE IF NOT EXISTS `archive_series` (
              `seriesId` TEXT NOT NULL, `accountLocalId` TEXT NOT NULL, `chatId` INTEGER NOT NULL,
              `encryptedChatTitle` BLOB, `senderId` INTEGER, `senderKind` TEXT,
              `includedTypeFlags` INTEGER NOT NULL, `baselineRangeStartEpochSeconds` INTEGER,
              `baselineRangeEndEpochSeconds` INTEGER, `encryptedTargetTreeUri` BLOB NOT NULL,
              `outputMode` TEXT NOT NULL, `zipPackagingPolicy` TEXT NOT NULL,
              `zipVolumeLimitBytes` INTEGER, `networkPolicy` TEXT NOT NULL,
              `requiresCharging` INTEGER NOT NULL, `committedHighWaterMessageId` INTEGER,
              `pendingJobId` TEXT, `version` INTEGER NOT NULL DEFAULT 0,
              `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL,
              PRIMARY KEY(`seriesId`), FOREIGN KEY(`accountLocalId`) REFERENCES `accounts`(`accountLocalId`)
                ON UPDATE NO ACTION ON DELETE CASCADE)""",
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_archive_series_accountLocalId` ON `archive_series` (`accountLocalId`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_archive_series_accountLocalId_chatId` ON `archive_series` (`accountLocalId`, `chatId`)")
        database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_archive_series_pendingJobId` ON `archive_series` (`pendingJobId`)")
        database.execSQL(
            """CREATE TABLE IF NOT EXISTS `series_anchors` (
              `seriesId` TEXT NOT NULL, `position` INTEGER NOT NULL, `messageId` INTEGER NOT NULL,
              PRIMARY KEY(`seriesId`, `position`),
              FOREIGN KEY(`seriesId`) REFERENCES `archive_series`(`seriesId`)
                ON UPDATE NO ACTION ON DELETE CASCADE)""",
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_series_anchors_seriesId` ON `series_anchors` (`seriesId`)")
        database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_series_anchors_seriesId_messageId` ON `series_anchors` (`seriesId`, `messageId`)")

        database.execSQL("ALTER TABLE `export_jobs` ADD COLUMN `seriesId` TEXT")
        database.execSQL("ALTER TABLE `export_jobs` ADD COLUMN `zipPackagingPolicy` TEXT NOT NULL DEFAULT 'SINGLE_ZIP'")
        database.execSQL("ALTER TABLE `export_jobs` ADD COLUMN `zipVolumeLimitBytes` INTEGER")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_export_jobs_seriesId` ON `export_jobs` (`seriesId`)")

        database.execSQL(
            """CREATE TABLE IF NOT EXISTS `archive_volumes` (
              `jobId` TEXT NOT NULL, `volumeIndex` INTEGER NOT NULL,
              `expectedVolumeCount` INTEGER NOT NULL, `archiveArtifactKey` TEXT NOT NULL,
              `planSha256` TEXT NOT NULL, `payloadBytes` INTEGER NOT NULL,
              `estimatedArchiveBytes` INTEGER NOT NULL, `entryCount` INTEGER NOT NULL,
              `state` TEXT NOT NULL, `encryptedDocumentUri` BLOB,
              `verifiedArchiveBytes` INTEGER, `verifiedArchiveSha256` TEXT,
              `createdAtEpochMillis` INTEGER NOT NULL, `updatedAtEpochMillis` INTEGER NOT NULL,
              PRIMARY KEY(`jobId`, `volumeIndex`),
              FOREIGN KEY(`jobId`) REFERENCES `export_jobs`(`jobId`)
                ON UPDATE NO ACTION ON DELETE CASCADE)""",
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_archive_volumes_jobId` ON `archive_volumes` (`jobId`)")
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_archive_volumes_jobId_state` ON `archive_volumes` (`jobId`, `state`)")
    }
}

private fun SupportSQLiteDatabase.execSQLDropTable(table: String) {
    execSQL("DROP TABLE $table")
}

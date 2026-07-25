package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.MIGRATION_1_2
import com.wangzexiang.quncang.jobs.db.MIGRATION_2_3
import com.wangzexiang.quncang.jobs.db.MIGRATION_3_4
import com.wangzexiang.quncang.jobs.db.MIGRATION_4_5
import com.wangzexiang.quncang.jobs.db.MIGRATION_5_6
import com.wangzexiang.quncang.jobs.db.MIGRATION_6_7
import com.wangzexiang.quncang.jobs.db.MIGRATION_7_8
import com.wangzexiang.quncang.jobs.db.MIGRATION_8_9
import com.wangzexiang.quncang.jobs.db.MIGRATION_9_10
import com.wangzexiang.quncang.jobs.db.MIGRATION_10_11
import com.wangzexiang.quncang.jobs.db.MIGRATION_11_12
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.JobPurpose
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JobDatabaseSchemaInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), JobDatabase::class.java,
    )

    @After fun cleanUp() { context.deleteDatabase(TEST_DATABASE) }

    @Test fun migrationOneToTwoPreservesJobAndCreatesAccount() {
        helper.createDatabase(TEST_DATABASE, 1).apply {
            execSQL(
                """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,ownerRunToken,checkpointVersion,expectedItems,scannedItems,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-1','account-1',100,3,X'0102','DOWNLOADING','legacy-run',0,0,1,1,1,0,0,0,0,1,2)""",
            )
            execSQL("""INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,ownerRunToken,checkpointVersion,expectedItems,scannedItems,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-ready','account-1',101,3,X'01','READY','legacy-run',0,0,0,0,0,0,0,0,0,1,2)""")
            execSQL("""INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,resumeFromState,ownerRunToken,checkpointVersion,expectedItems,scannedItems,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-paused','account-1',102,3,X'01','PAUSED_USER','SCANNING','legacy-run',0,0,0,0,0,0,0,0,0,1,2)""")
            execSQL("""INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,ownerRunToken,checkpointVersion,expectedItems,scannedItems,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-retry','account-1',103,3,X'01','READY','legacy-run',0,1,1,1,1,0,0,0,0,1,2)""")
            execSQL("""INSERT INTO message_items(jobId,chatId,messageId,ordinal,senderId,senderKind,sentAtEpochSeconds,messageType,status,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-1',100,10,0,5,'USER',1,'PHOTO','INDEXED',1,2)""")
            execSQL("""INSERT INTO download_items(jobId,chatId,messageId,mediaKind,targetRelativeName,status,attemptCount,downloadedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-1',100,10,'photo','10.jpg','VERIFIED',2,10,1,2)""")
            execSQL("""INSERT INTO message_items(jobId,chatId,messageId,ordinal,senderId,senderKind,sentAtEpochSeconds,messageType,status,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-1',100,11,1,5,'USER',1,'PHOTO','INDEXED',1,2)""")
            execSQL("""INSERT INTO download_items(jobId,chatId,messageId,tdlibFileId,mediaKind,downloadedBytes,actualBytes,sha256,decodedWidth,tempRelativeName,targetRelativeName,encryptedTargetDocumentUri,status,attemptCount,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-1',100,11,99,'photo',5,5,'abc',10,'11.part','11.jpg',X'0102','DOWNLOADING',2,1,2)""")
            execSQL("""INSERT INTO message_items(jobId,chatId,messageId,ordinal,senderId,senderKind,sentAtEpochSeconds,messageType,status,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-retry',103,20,0,5,'USER',1,'PHOTO','INDEXED',1,2)""")
            execSQL("""INSERT INTO download_items(jobId,chatId,messageId,mediaKind,targetRelativeName,status,attemptCount,downloadedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-retry',103,20,'photo','20.jpg','RETRY_WAIT',2,4,1,2)""")
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 2, true, MIGRATION_1_2).use { migrated ->
            migrated.query("SELECT COUNT(*) FROM export_jobs WHERE jobId='job-1'").use {
                it.moveToFirst(); assertEquals(1, it.getInt(0))
            }
            migrated.query("SELECT COUNT(*) FROM accounts WHERE accountLocalId='account-1'").use {
                it.moveToFirst(); assertEquals(1, it.getInt(0))
            }
            migrated.query("SELECT state,resumeFromState,ownerRunToken,ownerLeaseUntilEpochMillis,expectedItems FROM export_jobs WHERE jobId='job-1'").use {
                it.moveToFirst()
                assertEquals("INTERRUPTED", it.getString(0))
                assertEquals("DOWNLOADING", it.getString(1))
                assertEquals(null, it.getString(2))
                assertEquals(null, it.getString(3))
                assertEquals(1, it.getInt(4))
            }
            migrated.query("SELECT state,ownerRunToken,ownerLeaseUntilEpochMillis FROM export_jobs WHERE jobId IN ('job-ready','job-paused') ORDER BY jobId").use {
                val expectedStates = listOf("PAUSED_USER", "READY")
                var index = 0
                while (it.moveToNext()) {
                    assertEquals(expectedStates[index++], it.getString(0))
                    assertEquals(null, it.getString(1))
                    assertEquals(null, it.getString(2))
                }
                assertEquals(2, index)
            }
            migrated.query("SELECT status,attemptGeneration,downloadedMilestone,verifiedMilestone,copiedMilestone,actualBytes,sha256,tempRelativeName FROM download_items WHERE messageId=10").use {
                it.moveToFirst()
                assertEquals("PENDING", it.getString(0))
                assertEquals(0, it.getInt(1))
                assertEquals(0, it.getInt(2))
                assertEquals(0, it.getInt(3))
                assertEquals(0, it.getInt(4))
                for (column in 5..7) assertTrue(it.isNull(column))
            }
            migrated.query("SELECT downloadedMilestone,verifiedMilestone,copiedMilestone FROM download_items WHERE jobId='job-retry'").use {
                it.moveToFirst()
                assertEquals(0, it.getInt(0))
                assertEquals(0, it.getInt(1))
                assertEquals(0, it.getInt(2))
            }
            migrated.query("SELECT downloadedItems,verifiedItems,copiedItems,failedItems,copiedBytes FROM export_jobs WHERE jobId='job-1'").use {
                it.moveToFirst()
                for (column in 0..4) assertEquals(0, it.getInt(column))
            }
            migrated.query("SELECT status,tdlibFileId,downloadedBytes,actualBytes,sha256,decodedWidth,tempRelativeName,encryptedTargetDocumentUri FROM download_items WHERE jobId='job-1' AND messageId=11").use {
                it.moveToFirst()
                assertEquals("PENDING", it.getString(0))
                assertEquals(null, it.getString(1))
                assertEquals(0, it.getInt(2))
                for (column in 3..7) assertEquals(null, it.getString(column))
            }
        }
    }

    @Test fun populatedVersionOneDownloadStatesMigrateConservativelyThroughEight() {
        val states = listOf(
            "PENDING", "DOWNLOADING", "DOWNLOADED", "VERIFIED", "COPIED", "PACKED",
            "RETRY_WAIT", "PARTIAL", "MISSING", "FAILED",
        )
        helper.createDatabase(TEST_DATABASE, 1).apply {
            for ((jobId, state) in listOf("active" to "READY", "terminal" to "COMPLETED")) {
                execSQL(
                    """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,
                       encryptedTargetTreeUri,state,checkpointVersion,expectedItems,scannedItems,
                       downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,
                       createdAtEpochMillis,updatedAtEpochMillis)
                       VALUES('$jobId','account-$jobId',100,3,X'01','$state',4,10,10,8,6,4,3,100,40,1,2)""",
                )
                states.forEachIndexed { index, downloadState ->
                    val messageId = (if (jobId == "active") 100 else 200) + index
                    execSQL(
                        """INSERT INTO message_items(jobId,chatId,messageId,ordinal,senderId,
                           senderKind,sentAtEpochSeconds,messageType,encryptedContentPayload,
                           encryptedMediaReference,status,createdAtEpochMillis,updatedAtEpochMillis)
                           VALUES('$jobId',100,$messageId,$index,5,'USER',$messageId,'PHOTO',
                             X'03',X'04','INDEXED',1,2)""",
                    )
                    execSQL(
                        """INSERT INTO download_items(jobId,chatId,messageId,tdlibFileId,mediaKind,
                           expectedBytes,downloadedBytes,actualBytes,sha256,tempRelativeName,
                           targetRelativeName,encryptedTargetDocumentUri,status,attemptCount,
                           retryAtEpochMillis,failureCode,createdAtEpochMillis,updatedAtEpochMillis)
                           VALUES('$jobId',100,$messageId,7,'photo',10,10,10,
                             '${"a".repeat(64)}','$messageId.part','$messageId.jpg',X'05',
                             '$downloadState',3,99,'NETWORK',1,2)""",
                    )
                }
            }
            close()
        }

        helper.runMigrationsAndValidate(
            TEST_DATABASE, 8, true,
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
            MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8,
        ).use { migrated ->
            fun expected(original: String, terminal: Boolean): String = when {
                original in setOf("FAILED", "MISSING", "PARTIAL") -> original
                terminal -> "PARTIAL"
                original == "RETRY_WAIT" -> "RETRY_WAIT"
                else -> "PENDING"
            }
            for ((jobId, terminal) in listOf("active" to false, "terminal" to true)) {
                migrated.query(
                    """SELECT status,tdlibFileId,downloadedBytes,actualBytes,sha256,tempRelativeName,
                       encryptedTargetDocumentUri,downloadedMilestone,verifiedMilestone,
                       copiedMilestone,failedMilestone,retryAtEpochMillis
                       FROM download_items WHERE jobId='$jobId' ORDER BY messageId""",
                ).use { rows ->
                    var index = 0
                    while (rows.moveToNext()) {
                        val original = states[index++]
                        assertEquals(expected(original, terminal), rows.getString(0))
                        assertTrue(rows.isNull(1)); assertEquals(0L, rows.getLong(2))
                        for (column in 3..6) assertTrue(rows.isNull(column))
                        assertEquals(0, rows.getInt(7)); assertEquals(0, rows.getInt(8))
                        assertEquals(0, rows.getInt(9))
                        assertEquals(if (expected(original, terminal) in setOf("FAILED", "MISSING", "PARTIAL")) 1 else 0, rows.getInt(10))
                        if (!terminal && original == "RETRY_WAIT") {
                            assertEquals(99L, rows.getLong(11))
                        } else {
                            assertTrue(rows.isNull(11))
                        }
                    }
                    assertEquals(states.size, index)
                }
            }
            migrated.query(
                "SELECT state,downloadedItems,verifiedItems,copiedItems,failedItems,copiedBytes FROM export_jobs WHERE jobId='active'",
            ).use {
                assertTrue(it.moveToFirst()); assertEquals("PAUSED_RESOURCE", it.getString(0))
                assertEquals(0L, it.getLong(1)); assertEquals(0L, it.getLong(2))
                assertEquals(0L, it.getLong(3)); assertEquals(3L, it.getLong(4)); assertEquals(0L, it.getLong(5))
            }
            migrated.query(
                "SELECT state,downloadedItems,verifiedItems,copiedItems,failedItems,copiedBytes FROM export_jobs WHERE jobId='terminal'",
            ).use {
                assertTrue(it.moveToFirst()); assertEquals("COMPLETED", it.getString(0))
                assertEquals(0L, it.getLong(1)); assertEquals(0L, it.getLong(2))
                assertEquals(0L, it.getLong(3)); assertEquals(10L, it.getLong(4)); assertEquals(0L, it.getLong(5))
            }
            migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }

        // Reopen through Room and prove that a migrated task which the foreground recovery flow
        // has advanced to a durable download checkpoint can pass a renewed Gate, resume, acquire
        // a new execution generation, and expose every item for re-download. PROBING itself is
        // intentionally not accepted by the background resume DAO.
        val reopened = Room.databaseBuilder(context, JobDatabase::class.java, TEST_DATABASE)
            .addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12,
            )
            .build()
        try {
            reopened.openHelper.writableDatabase.execSQL(
                    """UPDATE export_jobs SET protectedGateStatus='APPROVED', resumeFromState='DOWNLOADING',
                       gateEvidenceEpochMillis=100,gateEvidenceVersion=2 WHERE jobId='active'""",
            )
            runBlocking {
                val background = BackgroundJobStore(reopened, gateEvidenceMaxAgeMillis = 1_000)
                assertTrue(background.resumeToReady("account-active", "active", 0, 100))
                val owned = requireNotNull(background.claimReady(
                    "account-active", "active", ExecutionBackend.USER_INITIATED_JOB,
                    "post-migration", 100, 0, 1_000,
                ))
                val page = background.runnableDownloads(
                    owned, DownloadPageCursor(), 100, states.size + 1,
                )
                assertEquals(states.size - 3, page.size)
                assertTrue(page.all { it.item.status.name in setOf("PENDING", "RETRY_WAIT") })
            }
        } finally {
            reopened.close()
        }
    }

    @Test fun migrationTwoToThreePreservesRowsAndMarksLegacySizesUnverified() {
        helper.createDatabase(TEST_DATABASE, 2).apply {
            execSQL("""INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-2',1,2)""")
            execSQL(
                """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,checkpointVersion,expectedItems,scannedItems,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-v2','account-2',200,3,X'0102','SCANNING',7,4,4,0,0,0,0,123,0,1,2)""",
            )
            execSQL("""INSERT INTO message_items(jobId,chatId,messageId,ordinal,senderId,senderKind,sentAtEpochSeconds,messageType,status,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-v2',200,10,0,5,'USER',1,'PHOTO','INDEXED',1,2)""")
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 3, true, MIGRATION_2_3).use { migrated ->
            migrated.query(
                "SELECT checkpointVersion,expectedItems,scannedItems,scanVisitedItems,expectedBytes,sizeKnowledge,unknownSizeItems FROM export_jobs WHERE jobId='job-v2'",
            ).use {
                it.moveToFirst()
                assertEquals(7, it.getInt(0))
                assertEquals(4, it.getInt(1))
                assertEquals(4, it.getInt(2))
                assertEquals(4, it.getInt(3))
                assertEquals(123, it.getInt(4))
                assertEquals("UNVERIFIED", it.getString(5))
                assertEquals(0, it.getInt(6))
            }
            migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test fun migrationThreeToFourPreservesJobsAndCreatesArtifactJournal() {
        helper.createDatabase(TEST_DATABASE, 3).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v3',1,2)")
            execSQL(
                """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,checkpointVersion,expectedItems,scannedItems,scanVisitedItems,textItems,photoItems,videoItems,documentItems,otherItems,unknownSizeItems,sizeKnowledge,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-v3','account-v3',300,3,X'0102','WRITING_OUTPUT',7,1,1,1,0,1,0,0,0,0,'EXACT',1,1,0,0,12,0,1,2)""",
            )
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 4, true, MIGRATION_3_4).use { migrated ->
            migrated.query("SELECT state,checkpointVersion FROM export_jobs WHERE jobId='job-v3'").use {
                it.moveToFirst()
                assertEquals("WRITING_OUTPUT", it.getString(0))
                assertEquals(7, it.getInt(1))
            }
            migrated.execSQL(
                """INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,sourceBytes,sourceSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-v3','media-1',0,'MEDIA',X'0304',X'0102',12,'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa','CLOSED','UNKNOWN',3,3)""",
            )
            migrated.query("SELECT COUNT(*) FROM output_artifacts WHERE jobId='job-v3'").use {
                it.moveToFirst(); assertEquals(1, it.getInt(0))
            }
            migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test fun migrationFourToFivePreservesArtifactAndCreatesCleanupJournal() {
        helper.createDatabase(TEST_DATABASE, 4).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v4',1,2)")
            execSQL("""INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,checkpointVersion,expectedItems,scannedItems,scanVisitedItems,textItems,photoItems,videoItems,documentItems,otherItems,unknownSizeItems,sizeKnowledge,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-v4','account-v4',400,3,X'0102','WRITING_OUTPUT',7,1,1,1,0,1,0,0,0,0,'EXACT',1,1,0,0,12,0,1,2)""")
            execSQL("""INSERT INTO output_artifacts(jobId,artifactKey,attemptGeneration,kind,encryptedRequestedDisplayName,encryptedStagingDocumentUri,sourceBytes,sourceSha256,phase,renameCapability,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-v4','media-1',0,'MEDIA',X'0304',X'0102',12,'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa','CLOSED','UNKNOWN',3,3)""")
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 5, true, MIGRATION_4_5).use { migrated ->
            migrated.query("SELECT COUNT(*) FROM output_artifacts WHERE jobId='job-v4'").use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
            migrated.query("SELECT COUNT(*) FROM artifact_cleanup_intents").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
            migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test fun migrationFiveToSixPreservesLegacyCleanupAsNonAutomatable() {
        helper.createDatabase(TEST_DATABASE, 5).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v5',1,2)")
            execSQL("""INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,checkpointVersion,expectedItems,scannedItems,scanVisitedItems,textItems,photoItems,videoItems,documentItems,otherItems,unknownSizeItems,sizeKnowledge,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-v5','account-v5',500,3,X'0102','WRITING_OUTPUT',7,0,0,0,0,0,0,0,0,0,'UNVERIFIED',0,0,0,0,0,0,1,2)""")
            execSQL("""INSERT INTO artifact_cleanup_intents(intentId,jobId,artifactKey,attemptGeneration,candidateToken,encryptedParentUri,reason,state,createdAtEpochMillis,updatedAtEpochMillis) VALUES('legacy','job-v5','media',2,'00112233445566778899aabb',X'0102','PRECREATE','PRECREATE',3,3)""")
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 6, true, MIGRATION_5_6).use { migrated ->
            migrated.query("SELECT expectedSourceBytes, encryptedExpectedSourceSha256 FROM artifact_cleanup_intents WHERE intentId='legacy'").use {
                assertTrue(it.moveToFirst())
                assertTrue(it.isNull(0))
                assertTrue(it.isNull(1))
            }
            migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test fun migrationSixToSevenAddsDurableExecutionAndGateDefaults() {
        helper.createDatabase(TEST_DATABASE, 6).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v6',1,2)")
            execSQL("""INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,encryptedTargetTreeUri,state,checkpointVersion,expectedItems,scannedItems,scanVisitedItems,textItems,photoItems,videoItems,documentItems,otherItems,unknownSizeItems,sizeKnowledge,downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis) VALUES('job-v6','account-v6',600,3,X'0102','READY',7,0,0,0,0,0,0,0,0,0,'UNVERIFIED',0,0,0,0,0,0,1,2)""")
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 7, true, MIGRATION_6_7).use { migrated ->
            migrated.query("SELECT executionGeneration,executionBackend,requestedAction,networkPolicy,requiresCharging,protectedObserved,protectedGateStatus,gateEvidenceVersion,state,resourcePauseReason,outputMode FROM export_jobs WHERE jobId='job-v6'").use {
                assertTrue(it.moveToFirst())
                assertEquals(0L, it.getLong(0)); assertEquals("NONE", it.getString(1))
                assertEquals("NONE", it.getString(2)); assertEquals("UNMETERED", it.getString(3))
                assertEquals(1, it.getInt(4)); assertEquals(1, it.getInt(5))
                assertEquals("REQUIRED", it.getString(6)); assertEquals(1L, it.getLong(7))
                assertEquals("PAUSED_RESOURCE", it.getString(8))
                assertEquals("GATE_EVIDENCE_EXPIRED", it.getString(9))
                assertEquals("FOLDER_AND_ZIP", it.getString(10))
            }
        }
    }

    @Test fun everyHistoricalSchemaMigratesToEight() {
        val all = arrayOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
            MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8,
        )
        for (sourceVersion in 1..7) {
            context.deleteDatabase(TEST_DATABASE)
            helper.createDatabase(TEST_DATABASE, sourceVersion).close()
            helper.runMigrationsAndValidate(TEST_DATABASE, 8, true, *all).use { migrated ->
                migrated.query("PRAGMA table_info(export_jobs)").use { columns ->
                    val names = mutableSetOf<String>()
                    while (columns.moveToNext()) names += columns.getString(1)
                    assertTrue(names.contains("tempCleanupOwnerToken"))
                    assertTrue(names.contains("tempCleanupLeaseUntilEpochMillis"))
                }
                migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
            }
        }
    }

    @Test fun populatedVersionOneMigratesThroughEveryStepToEightWithoutDataLoss() {
        helper.createDatabase(TEST_DATABASE, 1).apply {
            execSQL(
                """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,
                   encryptedTargetTreeUri,state,ownerRunToken,checkpointVersion,expectedItems,
                   scannedItems,downloadedItems,verifiedItems,copiedItems,failedItems,
                   expectedBytes,copiedBytes,createdAtEpochMillis,updatedAtEpochMillis)
                   VALUES('chain-job','chain-account',900,3,X'0102','DOWNLOADING','dead',4,
                     1,1,1,0,0,0,10,0,1,2)""",
            )
            execSQL(
                """INSERT INTO message_items(jobId,chatId,messageId,ordinal,senderId,senderKind,
                   sentAtEpochSeconds,messageType,encryptedContentPayload,encryptedMediaReference,
                   status,createdAtEpochMillis,updatedAtEpochMillis)
                   VALUES('chain-job',900,91,0,5,'USER',1,'PHOTO',X'03',X'04','INDEXED',1,2)""",
            )
            execSQL(
                """INSERT INTO download_items(jobId,chatId,messageId,tdlibFileId,mediaKind,
                   downloadedBytes,actualBytes,sha256,tempRelativeName,targetRelativeName,
                   encryptedTargetDocumentUri,status,attemptCount,createdAtEpochMillis,
                   updatedAtEpochMillis)
                   VALUES('chain-job',900,91,7,'photo',5,5,
                     'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',
                     '91.part','91.jpg',X'05','DOWNLOADING',2,1,2)""",
            )
            close()
        }
        helper.runMigrationsAndValidate(
            TEST_DATABASE, 8, true,
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
            MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8,
        ).use { migrated ->
            migrated.query(
                """SELECT state,resumeFromState,checkpointVersion,expectedItems,scannedItems,
                   protectedObserved,protectedGateStatus,gateEvidenceVersion,outputMode,
                   tempCleanupOwnerToken,tempCleanupLeaseUntilEpochMillis
                   FROM export_jobs WHERE jobId='chain-job'""",
            ).use {
                assertTrue(it.moveToFirst())
                assertEquals("PAUSED_RESOURCE", it.getString(0))
                assertEquals("PROBING", it.getString(1))
                assertEquals(4L, it.getLong(2)); assertEquals(1L, it.getLong(3))
                assertEquals(1L, it.getLong(4)); assertEquals(1, it.getInt(5))
                assertEquals("REQUIRED", it.getString(6)); assertEquals(1L, it.getLong(7))
                assertEquals("FOLDER_AND_ZIP", it.getString(8))
                assertTrue(it.isNull(9)); assertTrue(it.isNull(10))
            }
            migrated.query(
                "SELECT encryptedContentPayload,encryptedMediaReference,editDateEpochSeconds,replyToMessageId FROM message_items WHERE jobId='chain-job' AND messageId=91",
            ).use {
                assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(2)); assertTrue(it.isNull(3))
            }
            migrated.query(
                "SELECT status,tdlibFileId,downloadedBytes,actualBytes,sha256,tempRelativeName,encryptedTargetDocumentUri,attemptGeneration FROM download_items WHERE jobId='chain-job' AND messageId=91",
            ).use {
                assertTrue(it.moveToFirst())
                assertEquals("PENDING", it.getString(0)); assertTrue(it.isNull(1))
                assertEquals(0L, it.getLong(2))
                for (column in 3..6) assertTrue(it.isNull(column))
                assertEquals(0L, it.getLong(7))
            }
            migrated.query("SELECT COUNT(*) FROM accounts WHERE accountLocalId='chain-account'").use {
                assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
            }
            migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test fun migrationSevenToEightPreservesJobAndAddsCleanupAndHistoryIndexes() {
        helper.createDatabase(TEST_DATABASE, 7).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v7',1,2)")
            execSQL(
                """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,
                   encryptedTargetTreeUri,outputMode,state,checkpointVersion,expectedItems,
                   scannedItems,scanVisitedItems,textItems,photoItems,videoItems,documentItems,
                   otherItems,unknownSizeItems,sizeKnowledge,downloadedItems,verifiedItems,
                   copiedItems,failedItems,expectedBytes,copiedBytes,executionGeneration,
                   executionBackend,requestedAction,requestedActionGeneration,networkPolicy,
                   requiresCharging,protectedObserved,protectedGateStatus,gateEvidenceVersion,
                   createdAtEpochMillis,updatedAtEpochMillis)
                   VALUES('job-v7','account-v7',700,3,X'0102','FOLDER_ONLY','COMPLETED',4,
                     1,1,1,0,1,0,0,0,0,'VERIFIED',1,1,1,0,12,12,2,'NONE','NONE',2,
                     'UNMETERED',1,0,'NOT_REQUIRED',0,1,9)""",
            )
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 8, true, MIGRATION_7_8).use { migrated ->
            migrated.query(
                "SELECT state,outputMode,tempCleanupOwnerToken,tempCleanupLeaseUntilEpochMillis " +
                    "FROM export_jobs WHERE jobId='job-v7'",
            ).use {
                assertTrue(it.moveToFirst())
                assertEquals("COMPLETED", it.getString(0))
                assertEquals("FOLDER_ONLY", it.getString(1))
                assertTrue(it.isNull(2)); assertTrue(it.isNull(3))
            }
            migrated.query("PRAGMA index_list(export_jobs)").use { indexes ->
                val names = mutableSetOf<String>()
                while (indexes.moveToNext()) names += indexes.getString(1)
                assertTrue(names.contains("index_export_jobs_accountLocalId_createdAtEpochMillis"))
                assertTrue(names.contains("index_export_jobs_accountLocalId_parentJobId"))
            }
        }
    }

    @Test fun migrationEightToNineDefaultsExistingJobsToArchiveAndRoundTripsQuickSave() {
        helper.createDatabase(TEST_DATABASE, 8).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v8',1,2)")
            execSQL(
                """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,
                   encryptedTargetTreeUri,outputMode,state,checkpointVersion,expectedItems,
                   scannedItems,scanVisitedItems,textItems,photoItems,videoItems,documentItems,
                   otherItems,unknownSizeItems,sizeKnowledge,downloadedItems,verifiedItems,
                   copiedItems,failedItems,expectedBytes,copiedBytes,executionGeneration,
                   executionBackend,requestedAction,requestedActionGeneration,networkPolicy,
                   requiresCharging,protectedObserved,protectedGateStatus,gateEvidenceVersion,
                   createdAtEpochMillis,updatedAtEpochMillis)
                   VALUES('job-v8','account-v8',800,3,X'0102','FOLDER_ONLY','COMPLETED',4,
                     1,1,1,0,1,0,0,0,0,'VERIFIED',1,1,1,0,12,12,2,'NONE','NONE',2,
                     'UNMETERED',1,0,'NOT_REQUIRED',0,1,9)""",
            )
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 9, true, MIGRATION_8_9).use { migrated ->
            migrated.query("SELECT jobPurpose FROM export_jobs WHERE jobId='job-v8'").use {
                assertTrue(it.moveToFirst())
                assertEquals("ARCHIVE", it.getString(0))
            }
            migrated.execSQL(
                "UPDATE export_jobs SET jobPurpose='QUICK_SAVE' WHERE jobId='job-v8'",
            )
        }
        val reopened = Room.databaseBuilder(context, JobDatabase::class.java, TEST_DATABASE)
            .addMigrations(MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12)
            .build()
        try {
            val job = runBlocking { reopened.exportJobDao().getJob("job-v8") }
            assertEquals(JobPurpose.QUICK_SAVE, job?.jobPurpose)
        } finally {
            reopened.close()
        }
    }

    @Test fun migrationNineToTenAddsAccountScopedQuickSaveReservation() {
        helper.createDatabase(TEST_DATABASE, 9).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v9',1,2)")
            execSQL(
                """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,
                   encryptedTargetTreeUri,jobPurpose,outputMode,state,checkpointVersion,expectedItems,
                   scannedItems,scanVisitedItems,textItems,photoItems,videoItems,documentItems,
                   otherItems,unknownSizeItems,sizeKnowledge,downloadedItems,verifiedItems,
                   copiedItems,failedItems,expectedBytes,copiedBytes,executionGeneration,
                   executionBackend,requestedAction,requestedActionGeneration,networkPolicy,
                   requiresCharging,protectedObserved,protectedGateStatus,gateEvidenceVersion,
                   createdAtEpochMillis,updatedAtEpochMillis)
                   VALUES('job-v9','account-v9',900,3,X'0102','QUICK_SAVE','FOLDER_ONLY','READY',4,
                     1,1,1,0,1,0,0,0,0,'VERIFIED',0,0,0,0,12,0,0,'NONE','NONE',0,
                     'ANY',0,0,'NOT_REQUIRED',0,1,9)""",
            )
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 10, true, MIGRATION_9_10).use { migrated ->
            migrated.execSQL(
                "INSERT INTO quick_save_requests(accountLocalId,requestFingerprint,jobId," +
                    "createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v9'," +
                    "'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa','job-v9',1,2)",
            )
            migrated.query("SELECT jobId FROM quick_save_requests WHERE accountLocalId='account-v9'").use {
                assertTrue(it.moveToFirst())
                assertEquals("job-v9", it.getString(0))
            }
            migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test fun migrationTenToElevenPreservesLegacyJobAndAddsIncrementalArchiveTables() {
        helper.createDatabase(TEST_DATABASE, 10).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v10',1,2)")
            execSQL(
                """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,
                   encryptedTargetTreeUri,jobPurpose,outputMode,state,checkpointVersion,expectedItems,
                   scannedItems,scanVisitedItems,textItems,photoItems,videoItems,documentItems,
                   otherItems,unknownSizeItems,sizeKnowledge,downloadedItems,verifiedItems,
                   copiedItems,failedItems,expectedBytes,copiedBytes,executionGeneration,
                   executionBackend,requestedAction,requestedActionGeneration,networkPolicy,
                   requiresCharging,protectedObserved,protectedGateStatus,gateEvidenceVersion,
                   createdAtEpochMillis,updatedAtEpochMillis)
                   VALUES('job-v10','account-v10',1000,3,X'0102','ARCHIVE','FOLDER_AND_ZIP','COMPLETED',4,
                     1,1,1,0,1,0,0,0,0,'VERIFIED',1,1,1,0,12,12,2,'NONE','NONE',2,
                     'UNMETERED',1,0,'NOT_REQUIRED',0,1,9)""",
            )
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 11, true, MIGRATION_10_11).use { migrated ->
            migrated.query(
                "SELECT seriesId,zipPackagingPolicy,zipVolumeLimitBytes,state FROM export_jobs WHERE jobId='job-v10'",
            ).use {
                assertTrue(it.moveToFirst())
                assertTrue(it.isNull(0))
                assertEquals("SINGLE_ZIP", it.getString(1))
                assertTrue(it.isNull(2))
                assertEquals("COMPLETED", it.getString(3))
            }
            migrated.execSQL(
                """INSERT INTO archive_series(seriesId,accountLocalId,chatId,includedTypeFlags,
                   encryptedTargetTreeUri,outputMode,zipPackagingPolicy,networkPolicy,
                   requiresCharging,createdAtEpochMillis,updatedAtEpochMillis)
                   VALUES('series-v11','account-v10',1000,3,X'0102','FOLDER_AND_ZIP',
                     'SINGLE_ZIP','UNMETERED',1,10,10)""",
            )
            migrated.query("SELECT COUNT(*) FROM archive_series WHERE seriesId='series-v11'").use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.getInt(0))
            }
            migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test fun migrationElevenToTwelveBackfillsOnlyCompleteNonEmptyVolumePlans() {
        helper.createDatabase(TEST_DATABASE, 11).apply {
            execSQL("INSERT INTO accounts(accountLocalId,createdAtEpochMillis,updatedAtEpochMillis) VALUES('account-v11',1,1)")
            insertV11IndependentJob("filled")
            insertV11IndependentJob("zero")
            insertV11IndependentJob("invalid")
            insertV11Volume("filled", 1, 2)
            insertV11Volume("filled", 2, 2)
            insertV11Volume("invalid", 1, 3)
            insertV11Volume("invalid", 2, 3)
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 12, true, MIGRATION_11_12).use { migrated ->
            migrated.query(
                "SELECT jobId,archiveVolumePlanCount FROM export_jobs ORDER BY jobId",
            ).use { rows ->
                val values = mutableMapOf<String, Int?>()
                while (rows.moveToNext()) values[rows.getString(0)] =
                    if (rows.isNull(1)) null else rows.getInt(1)
                assertEquals(2, values["filled"])
                assertNull(values["zero"])
                assertNull(values["invalid"])
            }
        }
    }

    @Test fun schemasEightAndNineReachTwelveThroughRegisteredChain() {
        val migrations = arrayOf(MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12)
        for (source in 8..9) {
            context.deleteDatabase(TEST_DATABASE)
            helper.createDatabase(TEST_DATABASE, source).close()
            helper.runMigrationsAndValidate(TEST_DATABASE, 12, true, *migrations).use { migrated ->
                migrated.query("PRAGMA table_info(export_jobs)").use { columns ->
                    var found = false
                    while (columns.moveToNext()) found = found || columns.getString(1) == "archiveVolumePlanCount"
                    assertTrue(found)
                }
                migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
            }
        }
    }

    @Test fun everyHistoricalSchemaMigratesToElevenWithArchivePurpose() {
        val all = arrayOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
            MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10,
            MIGRATION_10_11,
        )
        for (sourceVersion in 1..10) {
            context.deleteDatabase(TEST_DATABASE)
            helper.createDatabase(TEST_DATABASE, sourceVersion).close()
            helper.runMigrationsAndValidate(TEST_DATABASE, 11, true, *all).use { migrated ->
                migrated.query("PRAGMA table_info(export_jobs)").use { columns ->
                    var purposeDefault: String? = null
                    while (columns.moveToNext()) {
                        if (columns.getString(1) == "jobPurpose") purposeDefault = columns.getString(4)
                    }
                    assertEquals("'ARCHIVE'", purposeDefault)
                }
                migrated.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
                migrated.query("PRAGMA table_info(quick_save_requests)").use { assertTrue(it.count > 0) }
                migrated.query("PRAGMA table_info(archive_series)").use { assertTrue(it.count > 0) }
                migrated.query("PRAGMA table_info(archive_volumes)").use { assertTrue(it.count > 0) }
            }
        }
    }

    private companion object { const val TEST_DATABASE = "jobs-schema-test.db" }

    private fun SupportSQLiteDatabase.insertV11IndependentJob(jobId: String) {
        execSQL(
            """INSERT INTO export_jobs(jobId,accountLocalId,chatId,includedTypeFlags,
               encryptedTargetTreeUri,jobPurpose,outputMode,zipPackagingPolicy,state,
               checkpointVersion,expectedItems,scannedItems,scanVisitedItems,textItems,
               photoItems,videoItems,documentItems,otherItems,unknownSizeItems,sizeKnowledge,
               downloadedItems,verifiedItems,copiedItems,failedItems,expectedBytes,copiedBytes,
               executionGeneration,executionBackend,requestedAction,requestedActionGeneration,
               networkPolicy,requiresCharging,protectedObserved,protectedGateStatus,
               gateEvidenceVersion,createdAtEpochMillis,updatedAtEpochMillis)
               VALUES('$jobId','account-v11',100,1,X'01','ARCHIVE','FOLDER_AND_ZIP',
                 'INDEPENDENT_VOLUMES','COMPLETED',0,0,0,0,0,0,0,0,0,0,'VERIFIED',
                 0,0,0,0,0,0,0,'NONE','NONE',0,'UNMETERED',1,0,'NOT_REQUIRED',0,1,1)""",
        )
    }

    private fun SupportSQLiteDatabase.insertV11Volume(jobId: String, index: Int, count: Int) {
        execSQL(
            """INSERT INTO archive_volumes(jobId,volumeIndex,expectedVolumeCount,
               archiveArtifactKey,planSha256,payloadBytes,estimatedArchiveBytes,entryCount,state,
               createdAtEpochMillis,updatedAtEpochMillis)
               VALUES('$jobId',$index,$count,'archive:zip64:$index','${"a".repeat(64)}',
                 1,2,1,'PLANNED',1,1)""",
        )
    }
}

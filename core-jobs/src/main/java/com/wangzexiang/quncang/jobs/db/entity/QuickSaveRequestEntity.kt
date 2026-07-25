package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * Durable, account-scoped pointer to the newest equivalent quick-save request.
 *
 * The fingerprint is a SHA-256 digest of the account, Telegram target and selected media
 * identities. Raw Telegram identifiers are deliberately not duplicated in this table.
 */
@Entity(
    tableName = "quick_save_requests",
    primaryKeys = ["accountLocalId", "requestFingerprint"],
    foreignKeys = [
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["accountLocalId"],
            childColumns = ["accountLocalId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ExportJobEntity::class,
            parentColumns = ["jobId"],
            childColumns = ["jobId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["accountLocalId"]),
        Index(value = ["jobId"], unique = true),
    ],
)
data class QuickSaveRequestEntity(
    val accountLocalId: String,
    val requestFingerprint: String,
    val jobId: String,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    init {
        require(accountLocalId.isNotBlank())
        require(requestFingerprint.matches(Regex("[0-9a-f]{64}")))
        require(jobId.isNotBlank())
    }
}

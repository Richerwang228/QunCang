package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.wangzexiang.quncang.jobs.security.EncryptedValue

@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey val accountLocalId: String,
    val encryptedDisplayName: EncryptedValue? = null,
    val encryptedPhoneNumber: EncryptedValue? = null,
    val lastAuthenticatedAtEpochMillis: Long? = null,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
)

package com.wangzexiang.quncang.background

import android.content.Context
import com.wangzexiang.quncang.jobs.db.JobDatabase

/** One Room instance per process; logout closes it before deleting account-bound storage. */
object AppJobDatabaseRuntime {
    @Volatile private var database: JobDatabase? = null

    fun get(context: Context): JobDatabase = database ?: synchronized(this) {
        database ?: JobDatabase.create(context.applicationContext).also { database = it }
    }

    fun closeAndDelete(context: Context): Boolean = synchronized(this) {
        database?.close()
        database = null
        val app = context.applicationContext
        !app.getDatabasePath(JobDatabase.DATABASE_NAME).exists() || app.deleteDatabase(JobDatabase.DATABASE_NAME)
    }
}

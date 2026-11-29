package com.tonyodev.fetch2.database.migration

import androidx.sqlite.db.SupportSQLiteDatabase

class MigrationSevenToEight : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE requests ADD COLUMN _etag TEXT")
    }
}

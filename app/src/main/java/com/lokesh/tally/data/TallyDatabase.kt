package com.lokesh.tally.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        CurrencyProfile::class,
        Account::class,
        VirtualFund::class,
        Investment::class,
        IncomeStream::class,
        Category::class,
        Person::class,
        EmiLoan::class,
        ImportBatch::class,
        LedgerEntry::class,
        EntryLineItem::class,
        EntrySplit::class,
        RecurringRule::class,
        PendingSmsItem::class,
        TimelineEvent::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class TallyDatabase : RoomDatabase() {
    abstract fun dao(): TallyDao

    companion object {
        const val DB_NAME = "tally.db"

        @Volatile
        private var INSTANCE: TallyDatabase? = null

        fun getInstance(context: Context): TallyDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    TallyDatabase::class.java,
                    DB_NAME
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addCallback(object : Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            super.onOpen(db)
                            // INVARIANT: Enforce SQLite foreign key constraints & fast WAL durability on every connection
                            db.execSQL("PRAGMA foreign_keys = ON")
                            db.execSQL("PRAGMA synchronous = NORMAL")
                        }
                    })
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

package com.uconnection.cellcon.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        SmsMessageEntity::class,
        CallLogEntity::class,
        ContactEntity::class,
        DeviceEntity::class,
        SyncOutboxEntity::class,
    ],
    version = 2,
    exportSchema = false,
)
abstract class CellConDatabase : RoomDatabase() {
    abstract fun smsDao(): SmsDao
    abstract fun callLogDao(): CallLogDao
    abstract fun contactDao(): ContactDao
    abstract fun deviceDao(): DeviceDao
    abstract fun syncOutboxDao(): SyncOutboxDao

    companion object {
        @Volatile
        private var instance: CellConDatabase? = null

        fun getInstance(context: Context): CellConDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    CellConDatabase::class.java,
                    "cellcon_vault.db",
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
        }
    }
}

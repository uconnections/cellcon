package com.cellcon.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        SmsMessageEntity::class,
        CallLogEntity::class,
        AnnotationEntity::class,
        RemoteCommandEntity::class,
        DeviceEntity::class,
        SyncOutboxEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class CellConDatabase : RoomDatabase() {
    abstract fun smsDao(): SmsDao
    abstract fun callLogDao(): CallLogDao
    abstract fun annotationDao(): AnnotationDao
    abstract fun remoteCommandDao(): RemoteCommandDao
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
                    "cellcon_local.db",
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
        }
    }
}

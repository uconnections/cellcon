package com.cellcon.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SmsDao {
    @Query("SELECT * FROM sms_messages WHERE deleted = 0 ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<SmsMessageEntity>>

    @Query("SELECT * FROM sms_messages WHERE deleted = 0 ORDER BY timestamp ASC")
    suspend fun getAllOnce(): List<SmsMessageEntity>

    @Query("SELECT * FROM sms_messages WHERE deleted = 0 AND normalizedAddress = :normalized ORDER BY timestamp ASC")
    fun observeThread(normalized: String): Flow<List<SmsMessageEntity>>

    @Query("SELECT * FROM sms_messages WHERE itemId = :itemId LIMIT 1")
    suspend fun getById(itemId: String): SmsMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SmsMessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<SmsMessageEntity>)

    @Query("UPDATE sms_messages SET isRead = 1 WHERE normalizedAddress = :normalized")
    suspend fun markThreadRead(normalized: String)

    @Query("DELETE FROM sms_messages")
    suspend fun clearAll()
}

@Dao
interface CallLogDao {
    @Query("SELECT * FROM call_logs WHERE deleted = 0 ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<CallLogEntity>>

    @Query("SELECT * FROM call_logs WHERE deleted = 0 ORDER BY timestamp ASC")
    suspend fun getAllOnce(): List<CallLogEntity>

    @Query("SELECT * FROM call_logs WHERE deleted = 0 AND normalizedNumber = :normalized ORDER BY timestamp DESC")
    fun observeThread(normalized: String): Flow<List<CallLogEntity>>

    @Query("SELECT * FROM call_logs WHERE itemId = :itemId LIMIT 1")
    suspend fun getById(itemId: String): CallLogEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: CallLogEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<CallLogEntity>)

    @Query("UPDATE call_logs SET isRead = 1 WHERE normalizedNumber = :normalized")
    suspend fun markThreadRead(normalized: String)

    @Query("DELETE FROM call_logs")
    suspend fun clearAll()
}

@Dao
interface AnnotationDao {
    @Query("SELECT * FROM thread_annotations")
    fun observeAll(): Flow<List<AnnotationEntity>>

    @Query("SELECT * FROM thread_annotations")
    suspend fun getAllOnce(): List<AnnotationEntity>

    @Query("SELECT * FROM thread_annotations WHERE targetKey = :targetKey LIMIT 1")
    suspend fun getByKey(targetKey: String): AnnotationEntity?

    @Query("SELECT * FROM thread_annotations WHERE targetKey = :targetKey LIMIT 1")
    fun observeByKey(targetKey: String): Flow<AnnotationEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: AnnotationEntity)

    @Query("DELETE FROM thread_annotations")
    suspend fun clearAll()
}

@Dao
interface RemoteCommandDao {
    @Query("SELECT * FROM remote_commands ORDER BY createdAt DESC LIMIT 150")
    fun observeAll(): Flow<List<RemoteCommandEntity>>

    @Query("SELECT * FROM remote_commands WHERE commandId = :commandId LIMIT 1")
    suspend fun getById(commandId: String): RemoteCommandEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: RemoteCommandEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<RemoteCommandEntity>)

    @Query("DELETE FROM remote_commands")
    suspend fun clearAll()
}

@Dao
interface DeviceDao {
    @Query("SELECT * FROM devices ORDER BY isCurrent DESC, online DESC, lastSeenAt DESC")
    fun observeAll(): Flow<List<DeviceEntity>>

    @Query("DELETE FROM devices")
    suspend fun clearAll()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(devices: List<DeviceEntity>)
}

@Dao
interface SyncOutboxDao {
    @Query("SELECT * FROM sync_outbox ORDER BY queuedAt ASC LIMIT :limit")
    suspend fun getBatch(limit: Int = 100): List<SyncOutboxEntity>

    @Query("SELECT COUNT(*) FROM sync_outbox")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueue(item: SyncOutboxEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueueAll(items: List<SyncOutboxEntity>)

    @Query("DELETE FROM sync_outbox WHERE itemId IN (:itemIds)")
    suspend fun deleteByIds(itemIds: List<String>)

    @Query("DELETE FROM sync_outbox")
    suspend fun clearAll()
}

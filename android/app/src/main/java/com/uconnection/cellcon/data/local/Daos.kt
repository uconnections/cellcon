package com.uconnection.cellcon.data.local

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

    @Query("SELECT * FROM sms_messages WHERE itemId = :itemId LIMIT 1")
    suspend fun getById(itemId: String): SmsMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SmsMessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<SmsMessageEntity>)
}

@Dao
interface CallLogDao {
    @Query("SELECT * FROM call_logs WHERE deleted = 0 ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<CallLogEntity>>

    @Query("SELECT * FROM call_logs WHERE deleted = 0 ORDER BY timestamp ASC")
    suspend fun getAllOnce(): List<CallLogEntity>

    @Query("SELECT * FROM call_logs WHERE itemId = :itemId LIMIT 1")
    suspend fun getById(itemId: String): CallLogEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: CallLogEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<CallLogEntity>)
}

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts WHERE deleted = 0 ORDER BY displayName COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts WHERE deleted = 0 ORDER BY displayName COLLATE NOCASE ASC")
    suspend fun getAllOnce(): List<ContactEntity>

    @Query("SELECT * FROM contacts WHERE itemId = :itemId LIMIT 1")
    suspend fun getById(itemId: String): ContactEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: ContactEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<ContactEntity>)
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
    suspend fun getBatch(limit: Int = 200): List<SyncOutboxEntity>

    @Query("SELECT COUNT(*) FROM sync_outbox")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueueAll(items: List<SyncOutboxEntity>)

    @Query("DELETE FROM sync_outbox WHERE itemId IN (:itemIds)")
    suspend fun deleteByIds(itemIds: List<String>)

    @Query("DELETE FROM sync_outbox")
    suspend fun clearAll()
}

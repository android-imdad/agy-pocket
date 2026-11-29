package io.github.androidimdad.agypocket.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File

/**
 * Paired Macs, persisted with DataStore in `files/datastore/macs.json`. One instance per
 * file and process. JVM tests pass their own file.
 */
class MacStore(produceFile: () -> File) {
    constructor(context: Context) : this({ context.applicationContext.dataStoreFile("macs.json") })

    private val dataStore: DataStore<StoredState> = DataStoreFactory.create(
        serializer = StoredStateSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { error ->
            // An unreadable store cannot be repaired; the user pairs again.
            Log.e(TAG, "Mac store was corrupt and has been reset", error)
            StoredState()
        },
        produceFile = produceFile,
    )

    val records: Flow<List<MacRecord>> = dataStore.data.map { it.macs }.distinctUntilChanged()

    suspend fun snapshot(): List<MacRecord> = records.first()

    suspend fun get(macId: String): MacRecord? = snapshot().firstOrNull { it.macId == macId }

    /** Adds [record], replacing any record with the same `mac_id` (re-pairing). */
    suspend fun upsert(record: MacRecord) {
        dataStore.updateData { state ->
            val others = state.macs.filterNot { it.macId == record.macId }
            state.copy(macs = others + record)
        }
    }

    suspend fun remove(macId: String) {
        dataStore.updateData { state -> state.copy(macs = state.macs.filterNot { it.macId == macId }) }
    }

    /** Applies [transform] to the record for [macId], if it exists and the result differs. */
    suspend fun update(macId: String, transform: (MacRecord) -> MacRecord) {
        dataStore.updateData { state ->
            var changed = false
            val macs = state.macs.map { record ->
                if (record.macId != macId) return@map record
                transform(record).also { if (it != record) changed = true }
            }
            if (changed) state.copy(macs = macs) else state
        }
    }

    private companion object {
        const val TAG = "MacStore"
    }
}

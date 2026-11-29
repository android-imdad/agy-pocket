package io.github.androidimdad.agypocket.update

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** The update check's settings and what it last found. */
@Serializable
data class UpdatePrefs(
    /** "Check for updates automatically" in the Macs screen's menu. */
    @SerialName("auto_check") val autoCheck: Boolean = true,
    /** Wall-clock time of the last check, automatic or not; 0 before the first. */
    @SerialName("last_check_at") val lastCheckAt: Long = 0,
    /** The newer release the last successful check found, if any. */
    @SerialName("available_version") val availableVersion: String? = null,
    @SerialName("available_url") val availableUrl: String? = null,
    /** The version the "Updates" notification was last posted for. */
    @SerialName("notified_version") val notifiedVersion: String? = null,
)

/** [UpdatePrefs] in `files/datastore/updates.json`. JVM tests pass their own file. */
class UpdateStore(produceFile: () -> File) {
    constructor(context: Context) : this({ context.applicationContext.dataStoreFile("updates.json") })

    private val dataStore: DataStore<UpdatePrefs> = DataStoreFactory.create(
        serializer = PrefsSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { UpdatePrefs() },
        produceFile = produceFile,
    )

    val prefs: Flow<UpdatePrefs> = dataStore.data.distinctUntilChanged()

    suspend fun snapshot(): UpdatePrefs = prefs.first()

    suspend fun update(transform: (UpdatePrefs) -> UpdatePrefs) {
        dataStore.updateData(transform)
    }

    private object PrefsSerializer : Serializer<UpdatePrefs> {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        override val defaultValue = UpdatePrefs()

        override suspend fun readFrom(input: InputStream): UpdatePrefs {
            val text = input.readBytes().toString(Charsets.UTF_8)
            if (text.isBlank()) return defaultValue
            return try {
                json.decodeFromString(UpdatePrefs.serializer(), text)
            } catch (e: SerializationException) {
                throw CorruptionException("unreadable update settings", e)
            } catch (e: IllegalArgumentException) {
                throw CorruptionException("unreadable update settings", e)
            }
        }

        override suspend fun writeTo(t: UpdatePrefs, output: OutputStream) {
            output.write(json.encodeToString(UpdatePrefs.serializer(), t).toByteArray(Charsets.UTF_8))
        }
    }
}

package dev.lusalhi.lumynoid.app.connector

import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The phone could not store a connector or its sign-in. */
internal class ConnectorStoreException(cause: Exception) : IOException(cause)

/**
 * The connectors of the user (AD-38): one file for what they are and what they may do, and the secret store for their sign-ins. The
 * list is read once and kept in memory, because the agent's tools look at it for every call.
 */
internal class ConnectorStore(private val file: File, private val secrets: SecretPort) {
    @Serializable
    private data class Saved(val version: Int = 1, val connectors: List<Connector> = emptyList())

    private val lock = Any()
    private val _connectors = MutableStateFlow<List<Connector>?>(null)

    /** Null until the first [current]. */
    val connectors: StateFlow<List<Connector>?> = _connectors.asStateFlow()

    /** The connectors, read from the file the first time. Not for the main thread before that. */
    fun current(): List<Connector> = _connectors.value ?: synchronized(lock) {
        _connectors.value ?: read().also { _connectors.value = it }
    }

    fun find(id: String): Connector? = current().firstOrNull { it.id == id }

    /** Stores what [change] makes of the list. Throws [ConnectorStoreException] when it could not, and then nothing has changed. */
    fun update(change: (List<Connector>) -> List<Connector>) {
        synchronized(lock) {
            val before = current()
            val after = change(before)
            if (after == before) return
            try {
                write(after)
            } catch (e: IOException) {
                throw ConnectorStoreException(e)
            }
            _connectors.value = after
        }
    }

    suspend fun secret(id: String): ConnectorSecret? = secrets.get(secretRef(id))?.let { text ->
        try {
            json.decodeFromString(ConnectorSecret.serializer(), text)
        } catch (_: SerializationException) {
            null
        }
    }

    suspend fun putSecret(id: String, secret: ConnectorSecret) =
        storing { secrets.put(secretRef(id), json.encodeToString(ConnectorSecret.serializer(), secret)) }

    suspend fun deleteSecret(id: String) = storing { secrets.delete(secretRef(id)) }

    /** The secret store fails with more than I/O errors: the phone's key store has its own. */
    private suspend fun storing(action: suspend () -> Unit) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ConnectorStoreException(e)
        }
    }

    private fun read(): List<Connector> = try {
        json.decodeFromString(Saved.serializer(), file.readText()).connectors
    } catch (_: IOException) {
        emptyList()
    } catch (_: SerializationException) {
        emptyList()
    }

    private fun write(connectors: List<Connector>) {
        val next = File(file.path + ".new")
        FileOutputStream(next).use { out ->
            out.write(json.encodeToString(Saved.serializer(), Saved(connectors = connectors)).toByteArray())
            out.fd.sync()
        }
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun secretRef(id: String) = SecretRef("connector-$id")

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

package dev.lusalhi.lumynoid.userland.skill

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import dev.lusalhi.lumynoid.core.CliSkillPackage
import dev.lusalhi.lumynoid.core.SkillApprovalExpiredException
import dev.lusalhi.lumynoid.core.SkillInput
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class SkillWorkerResult(val exitCode: Int, val output: String)

/** Each invocation owns its streams, process, descriptor set, and single-flight broker. */
class IsolatedSkillWorker(context: Context) {
    private val application = context.applicationContext

    val supported: Boolean
        get() {
            if (Build.VERSION.SDK_INT < 29 || !Process.is64Bit() || "arm64-v8a" !in Build.SUPPORTED_ABIS) return false
            val directory = application.applicationInfo.nativeLibraryDir
            return RUNTIME_LIBRARIES.all { File(directory, it).isFile }
        }

    suspend fun install(archive: InputStream, packageName: String, entrypoint: String): SkillWorkerResult =
        invoke(archive, packageName, entrypoint, emptyList(), input = null, broker = null)

    suspend fun run(
        archive: InputStream,
        packageName: String,
        entrypoint: String,
        args: List<String>,
        input: InputStream?,
        broker: suspend (String) -> String,
        beforeLaunch: () -> Unit = {},
    ): SkillWorkerResult = invoke(archive, packageName, entrypoint, args, input, broker, beforeLaunch)

    private suspend fun invoke(
        archive: InputStream,
        packageName: String,
        entrypoint: String,
        args: List<String>,
        input: InputStream?,
        broker: (suspend (String) -> String)?,
        beforeLaunch: () -> Unit = {},
    ): SkillWorkerResult = SkillDescriptors().use { files ->
        try {
            val invocation = currentCoroutineContext()
            val payload = withContext(Dispatchers.IO + NonCancellable) {
                // The worker owns the streams even if cancellation wins before staging is dispatched.
                archive.use { source ->
                    input.use { selected ->
                        invocation.ensureActive()
                        if (!supported) throw SkillWorkerFailure("Isolated skills require the packaged Android arm64 runtime")
                        val spec = invocationSpec(packageName, entrypoint, args, selected != null, install = broker == null)
                        val cache = application.cacheDir
                        val archiveFd = files.stage(cache, source, CliSkillPackage.MAX_ARCHIVE_BYTES, "Package archive", invocation)
                        val inputFd = files.stage(cache, selected, SkillInput.MAX_BYTES, "Selected input", invocation)
                        val npmFd = application.assets.open(NPM_TREE_ASSET).use { tree ->
                            files.stage(cache, tree, MAX_NPM_TREE, "Packaged npm tree", invocation)
                        }
                        Payload(spec, inputFd, npmFd, archiveFd)
                    }
                }
            }
            withContext(Dispatchers.IO) { bindAndRun(files, payload, broker, beforeLaunch) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expired: SkillApprovalExpiredException) {
            throw expired
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            SkillWorkerResult(-1, (failure as? SkillWorkerFailure)?.message ?: "Isolated skill worker I/O failed")
        }
    }

    private suspend fun bindAndRun(
        files: SkillDescriptors,
        payload: Payload,
        broker: (suspend (String) -> String)?,
        beforeLaunch: () -> Unit,
    ): SkillWorkerResult {
        val (brokerReplyRead, brokerReplyWrite) = files.pipe()
        val (outputRead, outputWrite) = files.pipe()
        val (brokerRequestRead, brokerRequestWrite) = files.pipe()
        val (cancelRead, cancelWrite) = files.pipe()
        val descriptors = listOf(
            brokerReplyRead, outputWrite, payload.input, payload.npmTree, payload.archive, brokerRequestWrite, cancelRead,
        )
        val connection = WorkerConnection()
        try {
            if (!application.bindIsolatedService(
                    Intent(application, SkillRuntimeService::class.java),
                    Context.BIND_AUTO_CREATE,
                    UUID.randomUUID().toString().replace("-", ""),
                    application.mainExecutor,
                    connection,
                )
            ) throw SkillWorkerFailure("Could not bind the isolated skill worker")

            val binder = withTimeoutOrNull(BIND_TIMEOUT_MS) {
                select<IBinder> {
                    connection.lost.onAwait { throw it }
                    connection.connected.onAwait { it }
                }
            } ?: throw SkillWorkerFailure("Isolated skill worker did not bind in time")

            return withTimeoutOrNull(SUPERVISION_TIMEOUT_MS) {
                coroutineScope {
                    val execution = CompletableDeferred<SkillWorkerResult>()
                    beforeLaunch()
                    requestSkillLaunch(binder, payload.spec, descriptors, execution)
                    val output = async { captureSkillOutput(SkillPipe(outputRead)) }
                    val relay = launch {
                        relaySkillRequests(SkillPipe(brokerRequestRead), SkillPipe(brokerReplyWrite), broker)
                    }
                    val result = try {
                        select {
                            connection.lost.onAwait { throw it }
                            execution.onAwait { it }
                        }
                    } finally {
                        // Closing the only write end wakes native supervision before this scope joins Binder.
                        cancelWrite.closeQuietly()
                        relay.cancel()
                    }
                    result.copy(output = combineOutput(output.await(), result.output))
                }
            } ?: throw SkillWorkerFailure("Isolated skill worker exceeded its runtime deadline")
        } finally {
            cancelWrite.closeQuietly()
            // A rejected bind may still have registered the framework's ServiceDispatcher.
            try {
                application.unbindService(connection)
            } catch (_: IllegalArgumentException) {
                // Registration never completed.
            }
        }
    }
}

private data class Payload(
    val spec: String,
    val input: ParcelFileDescriptor,
    val npmTree: ParcelFileDescriptor,
    val archive: ParcelFileDescriptor,
)

private class WorkerConnection : ServiceConnection {
    val connected = CompletableDeferred<IBinder>()
    val lost = CompletableDeferred<SkillWorkerFailure>()

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        connected.complete(service)
    }

    override fun onServiceDisconnected(name: ComponentName) = fail("Isolated skill worker disconnected")
    override fun onBindingDied(name: ComponentName) = fail("Isolated skill worker binding died")
    override fun onNullBinding(name: ComponentName) = fail("Isolated skill worker returned no binding")

    private fun fail(message: String) {
        lost.complete(SkillWorkerFailure(message))
    }
}

private fun invocationSpec(packageName: String, entrypoint: String, args: List<String>, hasInput: Boolean, install: Boolean): String {
    val json = JSONObject()
        .put("mode", if (install) "install" else "run")
        .put("packageName", packageName)
        .put("entrypoint", entrypoint)
        .put("args", JSONArray(args))
        .put("hasInput", hasInput)
        .toString()
    // JSON escapes preserve exact UTF-16 arguments through exec's UTF-8 argv (including non-BMP characters).
    val firstNonAscii = json.indexOfFirst { it > '\u007f' }
    val spec = if (firstNonAscii < 0) json else buildString(json.length) {
        append(json, 0, firstNonAscii)
        for (index in firstNonAscii until json.length) {
            val char = json[index]
            if (char <= '\u007f') append(char) else append("\\u").append(char.code.toString(16).padStart(4, '0'))
        }
    }
    if (spec.length > MAX_SPEC) throw SkillWorkerFailure("Isolated skill invocation arguments exceed 32 KiB")
    return spec
}

private fun combineOutput(captured: String, detail: String): String = when {
    detail.isEmpty() -> captured
    captured.isEmpty() -> detail
    else -> "$detail\n$captured"
}

private const val MAX_NPM_TREE = 64 * 1024 * 1024
private const val BIND_TIMEOUT_MS = 10_000L
private const val SUPERVISION_TIMEOUT_MS = 65_000L
private const val NPM_TREE_ASSET = "skill-runtime/npm-tree.bin"
private val RUNTIME_LIBRARIES = listOf(SKILL_LAUNCHER, SKILL_GUARD, SKILL_NODE)

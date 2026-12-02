package dev.lusalhi.lumynoid.userland.skill

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.Process
import android.os.RemoteException
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred

/** The Binder thread supervises one native launch; the service main thread never runs skill code. */
class SkillRuntimeService : Service() {
    private val launched = AtomicBoolean()

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != LAUNCH_TRANSACTION || flags and IBinder.FLAG_ONEWAY == 0) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(SKILL_BINDER_INTERFACE)
            val callback = data.readStrongBinder() ?: return false
            val result = if (launched.compareAndSet(false, true)) receiveLaunch(data)
            else SkillWorkerResult(-1, "Isolated skill worker already used")
            sendResult(callback, result)
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder? = endpoint.takeIf { Process.isIsolated() }

    override fun onUnbind(intent: Intent): Boolean {
        // If the caller timed out or died before native supervision, do not keep this isolated UID alive.
        if (Process.isIsolated()) Process.killProcess(Process.myPid())
        return false
    }

    private fun receiveLaunch(data: Parcel): SkillWorkerResult = SkillDescriptors().use { files ->
        try {
            val spec = data.readString() ?: throw SkillWorkerFailure("Missing isolated skill launch spec")
            if (spec.length > MAX_SPEC) throw SkillWorkerFailure("Isolated skill launch spec is too large")
            val fds = IntArray(BINDER_FD_COUNT) {
                files.own(data.readTypedObject(ParcelFileDescriptor.CREATOR)
                    ?: throw SkillWorkerFailure("Missing isolated skill launch descriptor")).fd
            }
            if (data.dataAvail() != 0) throw SkillWorkerFailure("Unexpected isolated skill launch data")
            val bootstrap = readBootstrap()
            System.loadLibrary("skill_launcher")
            val libraries = File(applicationInfo.nativeLibraryDir)
            // Binder transfers the combined output descriptor once; native dup2's it to BOTH stdout and stderr.
            val exit = launch(
                File(libraries, SKILL_GUARD).absolutePath,
                File(libraries, SKILL_NODE).absolutePath,
                bootstrap,
                spec,
                intArrayOf(fds[0], fds[1], fds[1], fds[2], fds[3], fds[4], fds[5], fds[6]),
            )
            SkillWorkerResult(exit, nativeFailure(exit))
        } catch (failure: SkillWorkerFailure) {
            SkillWorkerResult(-1, failure.message.orEmpty())
        } catch (_: IOException) {
            SkillWorkerResult(-1, "Could not read the packaged skill runtime")
        } catch (_: RuntimeException) {
            SkillWorkerResult(-1, "Isolated skill launch failed")
        } catch (_: LinkageError) {
            SkillWorkerResult(-1, "Could not load the packaged skill launcher")
        }
    }

    private fun readBootstrap(): String = assets.open(BOOTSTRAP_ASSET).use { input ->
        val bytes = ByteArray(MAX_BOOTSTRAP + 1)
        var length = 0
        while (length < bytes.size) {
            val read = input.read(bytes, length, bytes.size - length)
            if (read < 0) break
            if (read == 0) throw SkillWorkerFailure("Could not read the packaged skill bootstrap")
            length += read
        }
        if (length == 0 || length > MAX_BOOTSTRAP) throw SkillWorkerFailure("Invalid packaged skill bootstrap size")
        String(bytes, 0, length, Charsets.UTF_8)
    }

    private external fun launch(guard: String, node: String, bootstrap: String, spec: String, descriptors: IntArray): Int
}

internal fun requestSkillLaunch(
    binder: IBinder,
    spec: String,
    descriptors: List<ParcelFileDescriptor>,
    result: CompletableDeferred<SkillWorkerResult>,
) {
    val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != RESULT_TRANSACTION) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(SKILL_RESULT_INTERFACE)
            result.complete(SkillWorkerResult(data.readInt(), data.readString().orEmpty()))
            return true
        }
    }
    val request = Parcel.obtain()
    try {
        request.writeInterfaceToken(SKILL_BINDER_INTERFACE)
        request.writeStrongBinder(callback)
        request.writeString(spec)
        // The Parcel owns the marshalled copies; release the app's copies of the worker ends now.
        for (descriptor in descriptors) request.writeTypedObject(descriptor, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
        if (!binder.transact(LAUNCH_TRANSACTION, request, null, IBinder.FLAG_ONEWAY)) {
            throw SkillWorkerFailure("Isolated skill worker rejected launch")
        }
    } catch (_: DeadObjectException) {
        throw SkillWorkerFailure("Isolated skill worker disconnected")
    } finally {
        request.recycle()
    }
}

private fun sendResult(callback: IBinder, result: SkillWorkerResult) {
    val reply = Parcel.obtain()
    try {
        reply.writeInterfaceToken(SKILL_RESULT_INTERFACE)
        reply.writeInt(result.exitCode)
        reply.writeString(result.output)
        callback.transact(RESULT_TRANSACTION, reply, null, IBinder.FLAG_ONEWAY)
    } catch (_: RemoteException) {
        // The app abandoned this unique invocation.
    } finally {
        reply.recycle()
    }
}

private fun nativeFailure(exit: Int): String = when {
    exit == -OsConstants.ECANCELED -> "Isolated skill worker was cancelled"
    exit == -OsConstants.ETIMEDOUT -> "Isolated skill worker exceeded its runtime deadline"
    exit < 0 -> "Native skill launch failed ($exit)"
    else -> ""
}

internal const val SKILL_LAUNCHER = "libskill_launcher.so"
internal const val SKILL_GUARD = "libskill_guard.so"
internal const val SKILL_NODE = "libskill_node.so"
internal const val MAX_SPEC = 32 * 1024
private const val SKILL_BINDER_INTERFACE = "dev.lusalhi.lumynoid.userland.skill.SkillRuntimeService"
private const val SKILL_RESULT_INTERFACE = "$SKILL_BINDER_INTERFACE.Result"
private const val LAUNCH_TRANSACTION = IBinder.FIRST_CALL_TRANSACTION
private const val RESULT_TRANSACTION = IBinder.FIRST_CALL_TRANSACTION
private const val BINDER_FD_COUNT = 7
private const val BOOTSTRAP_ASSET = "skill-runtime/bootstrap.cjs"
private const val MAX_BOOTSTRAP = 64 * 1024

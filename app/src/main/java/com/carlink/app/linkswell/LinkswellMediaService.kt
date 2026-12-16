package com.carlink.app.linkswell

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Explicit, scoped access to the installed and independently inspected Linkswell firmware. */
internal object LinkswellMediaService {
    internal const val PACKAGE = "com.szchoiceway.eventcenter"
    internal val COMPONENT = ComponentName(PACKAGE, "$PACKAGE.EventService")
    internal const val DESCRIPTOR = "$PACKAGE.IEventService"
    internal const val APK_BYTES = 9_206_381L
    internal const val APK_SHA256 = "2b0ecfa043427c0d4556fcba9188f39891373f4486dbe8378a9aecb6aa1030c5"

    data class Snapshot(val mode: Int, val reversing: Boolean, val bluetoothState: Int)

    /** No service is started. The caller owns all foreground/playback/call guards and any UI. */
    suspend fun <T> withService(context: Context, block: suspend Session.() -> T): T =
        Client().withService(context, block)

    internal class Client(
        private val verify: suspend (Context) -> Unit = { verifyInstalledApk(it) },
        private val timeoutMillis: Long = 1_500L,
    ) {
        suspend fun <T> withService(context: Context, block: suspend Session.() -> T): T {
            val app = context.applicationContext
            withContext(Dispatchers.IO) { verify(app) }
            currentCoroutineContext().ensureActive()
            val binding = Binding(app)
            try {
                val binder = withTimeout(timeoutMillis) { binding.await() }
                withContext(Dispatchers.IO) {
                    if (binder.interfaceDescriptor != DESCRIPTOR) throw IOException("Unexpected Linkswell service interface")
                    binding.watchDeath(binder)
                }
                currentCoroutineContext().ensureActive()
                return Session(binder, binding).block()
            } finally {
                binding.close()
            }
        }
    }

    class Session internal constructor(
        private val binder: IBinder,
        private val binding: Binding,
    ) {
        /** Three synchronous, read-only OEM getters; no default values on failure. */
        suspend fun snapshot(): Snapshot = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val mode = readInt(46)
            val reversing = readInt(90)
            val bluetooth = readInt(91)
            if (mode !in 0..255 || reversing !in 0..1 || bluetooth !in 0..7) {
                throw IOException("Invalid Linkswell status response")
            }
            Snapshot(mode, reversing == 1, bluetooth)
        }

        /**
         * The OEM's exported source-selection API, restricted here to its third-party source.
         * Reads fresh native status and checks the caller's thread-safe guard on IO immediately
         * before dispatch. [dispatched] records a possible transmission, even if the remote call
         * later throws. Acceptance is not proof of key delivery. No automatic invocation/retry.
         */
        suspend fun requestHandoff(eligible: (Snapshot) -> Boolean, dispatched: () -> Unit): Boolean = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            binding.requireOpen()
            val latest = snapshot()
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeInt(99) // SRC_NULL: never expose arbitrary OEM mode selection.
                currentCoroutineContext().ensureActive()
                binding.requireOpen()
                if (!eligible(latest)) return@withContext false
                currentCoroutineContext().ensureActive()
                binding.requireOpen()
                dispatched()
                if (!binder.transact(125, data, reply, 0)) throw IOException("Linkswell source request was not accepted")
                if (reply.dataAvail() < 4) throw IOException("Incomplete Linkswell source response")
                reply.readException()
                true
            } finally {
                reply.recycle()
                data.recycle()
            }
        }

        private suspend fun readInt(code: Int): Int {
            currentCoroutineContext().ensureActive()
            binding.requireOpen()
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                if (!binder.transact(code, data, reply, 0)) throw IOException("Linkswell status is unavailable")
                reply.readException()
                if (reply.dataAvail() < 4) throw IOException("Incomplete Linkswell status response")
                val value = reply.readInt()
                currentCoroutineContext().ensureActive()
                binding.requireOpen()
                return value
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }

    /** The pin arguments are internal only so tests can verify actual streamed fixture bytes. */
    internal suspend fun verifyInstalledApk(
        context: Context,
        sdk: Int = Build.VERSION.SDK_INT,
        manufacturer: String = Build.MANUFACTURER,
        model: String = Build.MODEL,
        bytes: Long = APK_BYTES,
        sha256: String = APK_SHA256,
    ) {
        if (sdk != 27 || !manufacturer.equals("rockchip", ignoreCase = true) ||
            !model.equals("rk3399", ignoreCase = true)) {
            throw UnsupportedOperationException("This head unit is not supported")
        }
        val info = context.packageManager.getApplicationInfo(PACKAGE, 0)
        val service = context.packageManager.getServiceInfo(COMPONENT, 0)
        if (!info.enabled || info.flags and ApplicationInfo.FLAG_SYSTEM == 0 ||
            !info.splitSourceDirs.isNullOrEmpty() || !service.enabled || !service.exported ||
            !service.permission.isNullOrEmpty()) {
            throw UnsupportedOperationException("This Linkswell system service is not supported")
        }
        val apk = File(info.sourceDir ?: throw IOException("Linkswell software is unavailable"))
        if (!apk.isFile || apk.length() != bytes) throw UnsupportedOperationException("This Linkswell software version is not supported")
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        apk.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                count += read
                if (count > bytes) throw UnsupportedOperationException("This Linkswell software version is not supported")
                digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (count != bytes || actual != sha256) throw UnsupportedOperationException("This Linkswell software version is not supported")
    }

    /** One bind attempt, with release deferred until bindService itself has returned. */
    internal class Binding(private val context: Context) : ServiceConnection, AutoCloseable {
        private val lock = Any()
        private var pending: CancellableContinuation<IBinder>? = null
        private var closed = false
        private var attempted = false
        private var bindReturned = false
        private var unbound = false
        private var deathBinder: IBinder? = null
        private val death = IBinder.DeathRecipient { close() }

        suspend fun await(): IBinder = suspendCancellableCoroutine { continuation ->
            synchronized(lock) { pending = continuation }
            continuation.invokeOnCancellation { close() }
            val shouldBind = synchronized(lock) {
                if (closed) false else { attempted = true; true }
            }
            if (shouldBind) {
                try {
                    // Deliberately no BIND_AUTO_CREATE: inspect the already-running OEM service.
                    if (!context.bindService(Intent().setComponent(COMPONENT), this, 0)) {
                        fail(IOException("The Linkswell service is not running"))
                    }
                } catch (error: Exception) {
                    fail(error)
                } finally {
                    synchronized(lock) { bindReturned = true }
                    releaseBinding()
                }
            }
        }

        fun watchDeath(binder: IBinder) {
            requireOpen()
            binder.linkToDeath(death, 0)
            val release = synchronized(lock) {
                if (closed) true else { deathBinder = binder; false }
            }
            if (release) {
                unlinkDeath(binder)
                throw IOException("The Linkswell service disconnected")
            }
            requireOpen()
        }

        fun requireOpen() {
            if (synchronized(lock) { closed }) throw IOException("The Linkswell service disconnected")
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val continuation = synchronized(lock) {
                if (closed) null else pending.also { pending = null }
            }
            continuation?.resume(service)
        }

        override fun onServiceDisconnected(name: ComponentName) = close()
        override fun onBindingDied(name: ComponentName) = close()
        override fun onNullBinding(name: ComponentName) = close()

        private fun fail(error: Exception) {
            val continuation = synchronized(lock) { pending.also { pending = null } }
            continuation?.resumeWithException(error)
        }

        override fun close() {
            val binder = synchronized(lock) {
                closed = true
                deathBinder.also { deathBinder = null }
            }
            fail(IOException("The Linkswell service disconnected"))
            if (binder != null) unlinkDeath(binder)
            releaseBinding()
        }

        private fun unlinkDeath(binder: IBinder) {
            try { binder.unlinkToDeath(death, 0) } catch (_: java.util.NoSuchElementException) { }
        }

        private fun releaseBinding() {
            val release = synchronized(lock) {
                if (closed && attempted && bindReturned && !unbound) { unbound = true; true } else false
            }
            if (release) {
                try { context.unbindService(this) } catch (_: IllegalArgumentException) { }
            }
        }
    }
}

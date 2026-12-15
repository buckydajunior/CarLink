package com.carlink.app.linkswell

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.RemoteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 33], application = Application::class)
class LinkswellMediaServiceTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private fun client(timeout: Long = 1_500L) = LinkswellMediaService.Client(verify = {}, timeoutMillis = timeout)

    @Test fun snapshotUsesOnlyTheThreeExactReadOnlyTransactionsAndReleasesBinding(): Unit = runBlocking {
        val context = ServiceContext(app)
        val result = client().withService(context) { snapshot() }
        assertEquals(LinkswellMediaService.Snapshot(11, false, 3), result)
        assertEquals(listOf(46, 90, 91), context.binder.protocol.calls)
        assertTrue(context.binder.protocol.offMain)
        assertEquals(LinkswellMediaService.COMPONENT, context.intent!!.component)
        assertEquals(0, context.flags) // No AUTO_CREATE or other start/rebind request.
        assertEquals(1, context.binds)
        assertEquals(1, context.unbinds)
        assertEquals(1, context.binder.links)
        assertEquals(1, context.binder.unlinks)
        assertTrue(context.broadcasts.isEmpty())
    }

    @Test fun explicitHandoffUsesFixedSourceTransactionOffMainEvenWhenOemBroadcastIsProtected(): Unit = runBlocking {
        val context = ServiceContext(app)
        var attempted = false
        var eligibilityChecked = false
        context.binder.protocol.onHandoff = { assertTrue(attempted) }
        client().withService(context) {
            snapshot()
            assertTrue(context.broadcasts.isEmpty())
            assertEquals(listOf(46, 90, 91), context.binder.protocol.calls)
            assertTrue(requestHandoff(eligible = { latest ->
                assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                assertEquals(LinkswellMediaService.Snapshot(11, false, 3), latest)
                eligibilityChecked = true
                true
            }, dispatched = {
                assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                assertTrue(eligibilityChecked)
                attempted = true
            }))
        }
        assertEquals(listOf(46, 90, 91, 46, 90, 91, 125), context.binder.protocol.calls)
        assertEquals(listOf(99), context.binder.protocol.handoffArguments)
        assertTrue(context.binder.protocol.offMain)
        assertTrue(context.broadcasts.isEmpty()) // Protected OEM broadcast is never attempted.
        assertEquals(1, context.unbinds)
    }

    @Test fun freshNativeStateReachesTheFinalGuardAndFalseEligibilityNeverDispatches(): Unit = runBlocking {
        val context = ServiceContext(app)
        var attempted = false
        var checked: LinkswellMediaService.Snapshot? = null
        client().withService(context) {
            assertEquals(LinkswellMediaService.Snapshot(11, false, 3), snapshot())
            // The native call/reverse state changed after the coordinator's earlier snapshot.
            context.binder.protocol.values.putAll(mapOf(46 to 1, 90 to 1, 91 to 5))
            assertFalse(requestHandoff(eligible = {
                checked = it
                !it.reversing && it.bluetoothState < 4
            }, dispatched = { attempted = true }))
        }
        assertEquals(LinkswellMediaService.Snapshot(1, true, 5), checked)
        assertFalse(attempted)
        assertEquals(listOf(46, 90, 91, 46, 90, 91), context.binder.protocol.calls)
        assertTrue(context.binder.protocol.handoffArguments.isEmpty())
        assertTrue(context.broadcasts.isEmpty())
        assertEquals(1, context.unbinds)
    }

    @Test fun deniedRejectedOrIncompleteHandoffReplyFailsWithoutFallbackOrLosingAttemptStatus() {
        for (failure in listOf("denied", "rejected", "incomplete")) {
            val context = ServiceContext(app)
            context.binder.protocol.handoffFailure = failure
            var attempted = false
            val error = assertThrows(Exception::class.java) {
                runBlocking {
                    client().withService(context) {
                        requestHandoff(eligible = { true }, dispatched = { attempted = true })
                    }
                }
            }
            if (failure == "denied") assertTrue(error is SecurityException) else assertTrue(error is IOException)
            assertTrue(attempted)
            assertEquals(listOf(46, 90, 91, 125), context.binder.protocol.calls)
            assertEquals(listOf(99), context.binder.protocol.handoffArguments)
            assertEquals(1, context.unbinds)
            assertTrue(context.broadcasts.isEmpty())
        }
    }

    @Test fun remoteFailureAfterSideEffectsStillRecordsAnAttemptAndNeverRetries() {
        val context = ServiceContext(app)
        context.binder.failAfterHandoff = true
        var attempted = false
        assertThrows(RemoteException::class.java) {
            runBlocking {
                client().withService(context) {
                    requestHandoff(eligible = { true }, dispatched = { attempted = true })
                }
            }
        }
        assertTrue(attempted)
        assertEquals(0, context.binder.protocol.values[46]) // Fake service already changed mode.
        assertEquals(listOf(46, 90, 91, 125), context.binder.protocol.calls)
        assertEquals(listOf(99), context.binder.protocol.handoffArguments)
        assertEquals(1, context.unbinds)
        assertTrue(context.broadcasts.isEmpty())
    }

    @Test fun failedFreshStatusReadCannotRunEligibilityOrMarkAHandoffAttempt() {
        val context = ServiceContext(app)
        context.binder.protocol.denyRead = true
        var checked = false
        var attempted = false
        assertThrows(SecurityException::class.java) {
            runBlocking {
                client().withService(context) {
                    requestHandoff(eligible = { checked = true; true }, dispatched = { attempted = true })
                }
            }
        }
        assertFalse(checked)
        assertFalse(attempted)
        assertEquals(listOf(46), context.binder.protocol.calls)
        assertTrue(context.binder.protocol.handoffArguments.isEmpty())
        assertEquals(1, context.unbinds)
    }

    @Test fun verificationRunsOffMainAndFailureDoesNotBindOrBroadcast() {
        val context = ServiceContext(app)
        var offMain = false
        val client = LinkswellMediaService.Client(verify = {
            offMain = Looper.myLooper() != Looper.getMainLooper()
            throw UnsupportedOperationException("Unknown firmware")
        })
        assertThrows(UnsupportedOperationException::class.java) {
            runBlocking { client.withService(context) { requestAllowed() } }
        }
        assertTrue(offMain)
        assertEquals(0, context.binds)
        assertEquals(0, context.unbinds)
        assertTrue(context.broadcasts.isEmpty())
    }

    @Test fun wrongBinderDescriptorIsRejectedWithoutAnyGetterOrBroadcast() {
        val context = ServiceContext(app, StatusBinder(Protocol("different.IEventService")))
        assertThrows(IOException::class.java) { runBlocking { client().withService(context) { snapshot() } } }
        assertTrue(context.binder.protocol.calls.isEmpty())
        assertTrue(context.broadcasts.isEmpty())
        assertEquals(1, context.unbinds)
    }

    @Test fun deniedBindingAndDeniedReadPropagateRatherThanReturningSafeDefaults() {
        val context = ServiceContext(app).apply { denyBinding = true }
        assertThrows(SecurityException::class.java) { runBlocking { client().withService(context) { snapshot() } } }
        assertEquals(1, context.unbinds)
        context.denyBinding = false
        context.binder.protocol.denyRead = true
        assertThrows(SecurityException::class.java) { runBlocking { client().withService(context) { snapshot() } } }
        assertEquals(listOf(46), context.binder.protocol.calls)
        assertEquals(2, context.unbinds)
        assertTrue(context.broadcasts.isEmpty())
    }

    @Test fun rejectedBindingAndUnsupportedOrIncompleteGettersAreErrors() {
        val rejected = ServiceContext(app).apply { accepted = false; deliverImmediately = false }
        assertThrows(IOException::class.java) { runBlocking { client().withService(rejected) { snapshot() } } }
        assertEquals(1, rejected.unbinds)
        for (incomplete in listOf(false, true)) {
            val context = ServiceContext(app)
            context.binder.protocol.rejectRead = !incomplete
            context.binder.protocol.incomplete = incomplete
            assertThrows(IOException::class.java) { runBlocking { client().withService(context) { snapshot() } } }
            assertEquals(1, context.unbinds)
            assertTrue(context.broadcasts.isEmpty())
        }
    }

    @Test fun invalidBooleanOrCallStateCannotMasqueradeAsNotReversingOrNotInACall() {
        for ((code, value) in listOf(90 to 2, 91 to -1, 91 to 8)) {
            val context = ServiceContext(app)
            context.binder.protocol.values[code] = value
            assertThrows(IOException::class.java) { runBlocking { client().withService(context) { snapshot() } } }
            assertEquals(1, context.unbinds)
        }
    }

    @Test fun timeoutUnbindsAndAnInFlightLateCallbackCannotRunTheBlock() {
        val context = ServiceContext(app).apply { deliverImmediately = false }
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking { client(timeout = 40).withService(context) { requestAllowed() } }
        }
        assertEquals(1, context.unbinds)
        context.connection!!.onServiceConnected(LinkswellMediaService.COMPONENT, context.binder)
        assertEquals(0, context.binder.links)
        assertTrue(context.broadcasts.isEmpty())
    }

    @Test fun cancellationUnbindsAndDiscardsCapturedLateServiceDelivery(): Unit = runBlocking {
        val context = ServiceContext(app).apply { deliverImmediately = false }
        val job = launch(Dispatchers.Default) { client().withService(context) { requestAllowed() } }
        assertTrue(context.attempted.await(3, TimeUnit.SECONDS))
        val captured = context.connection!!
        job.cancelAndJoin()
        captured.onServiceConnected(LinkswellMediaService.COMPONENT, context.binder)
        assertEquals(1, context.unbinds)
        assertTrue(context.broadcasts.isEmpty())
        assertTrue(context.binder.protocol.calls.isEmpty())
    }

    @Test fun cancellationDuringBindReleasesExactlyOnceAfterBindReturns(): Unit = runBlocking {
        val release = CountDownLatch(1)
        val context = ServiceContext(app).apply { holdBind = release; deliverImmediately = false }
        val job = launch(Dispatchers.Default) { client().withService(context) { requestAllowed() } }
        try {
            assertTrue(context.attempted.await(3, TimeUnit.SECONDS))
            job.cancel()
            assertEquals(0, context.unbinds)
        } finally {
            release.countDown()
            job.join()
        }
        assertEquals(1, context.unbinds)
        context.connection!!.onServiceConnected(LinkswellMediaService.COMPONENT, context.binder)
        assertTrue(context.broadcasts.isEmpty())
    }

    @Test fun aDisconnectedOrNullBindingCannotBeRevivedByALateConnectedCallback(): Unit = runBlocking {
        for (nullBinding in listOf(false, true)) {
            val context = ServiceContext(app).apply { deliverImmediately = false }
            val job = launch(Dispatchers.Default) {
                assertThrows(IOException::class.java) {
                    runBlocking { client().withService(context) { requestAllowed() } }
                }
            }
            assertTrue(context.attempted.await(3, TimeUnit.SECONDS))
            val captured = context.connection!!
            if (nullBinding) (captured as LinkswellMediaService.Binding).onNullBinding(LinkswellMediaService.COMPONENT)
            else captured.onServiceDisconnected(LinkswellMediaService.COMPONENT)
            job.join()
            captured.onServiceConnected(LinkswellMediaService.COMPONENT, context.binder)
            assertEquals(1, context.unbinds)
            assertTrue(context.broadcasts.isEmpty())
        }
    }

    @Test fun binderDeathAndScopeExitInvalidateRetainedSessions(): Unit = runBlocking {
        val context = ServiceContext(app)
        lateinit var escaped: LinkswellMediaService.Session
        client().withService(context) {
            escaped = this
            snapshot()
            context.binder.die()
            assertThrows(IOException::class.java) { runBlocking { snapshot() } }
            assertThrows(IOException::class.java) { runBlocking { requestAllowed() } }
        }
        assertEquals(1, context.unbinds)
        assertEquals(1, context.binder.unlinks)
        assertThrows(IOException::class.java) { runBlocking { escaped.requestAllowed() } }
        assertTrue(context.broadcasts.isEmpty())
    }

    @Test fun normalScopeExitAndBlockFailureAlsoInvalidateSessionAndUnbind(): Unit = runBlocking {
        val context = ServiceContext(app)
        lateinit var escaped: LinkswellMediaService.Session
        client().withService(context) { escaped = this }
        assertThrows(IOException::class.java) { runBlocking { escaped.snapshot() } }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { client().withService(context) { throw IllegalStateException("Caller failed") } }
        }
        assertEquals(2, context.unbinds)
        assertTrue(context.broadcasts.isEmpty())
    }

    @Test fun exactSystemApkFixtureIsAcceptedButSameSizeCorruptionAndDifferentSizeAreRejected(): Unit = runBlocking {
        val file = installFixture()
        val hash = sha256(file)
        verifyFixture(file, hash)
        file.writeBytes(ByteArray(file.length().toInt()) { 7 })
        assertThrows(UnsupportedOperationException::class.java) { runBlocking { verifyFixture(file, hash) } }
        file.appendText("extra")
        assertThrows(UnsupportedOperationException::class.java) {
            runBlocking { LinkswellMediaService.verifyInstalledApk(app, 27, "rockchip", "rk3399", 37, hash) }
        }
    }

    @Test fun ordinaryUserPackagesAndDisabledOrProtectedServicesAreRejected(): Unit = runBlocking {
        for (case in listOf("user", "disabledApp", "disabledService", "privateService", "permission", "split")) {
            val file = installFixture(case)
            val failure = assertThrows(Exception::class.java) { runBlocking { verifyFixture(file, sha256(file)) } }
            // PM flags=0 may hide disabled components entirely; either outcome fails closed.
            assertTrue("$case: $failure", failure is UnsupportedOperationException || failure is PackageManager.NameNotFoundException)
        }
    }

    @Test fun onlyTheInspectedApiAndDeviceAreEligibleEvenWithMatchingApkBytes(): Unit = runBlocking {
        val file = installFixture()
        for ((sdk, maker, model) in listOf(Triple(26, "rockchip", "rk3399"), Triple(33, "rockchip", "rk3399"),
            Triple(27, "other", "rk3399"), Triple(27, "rockchip", "px6"))) {
            assertThrows(UnsupportedOperationException::class.java) {
                runBlocking { LinkswellMediaService.verifyInstalledApk(app, sdk, maker, model, file.length(), sha256(file)) }
            }
        }
        // Production's real pin rejects the small fixture even on the inspected device.
        assertThrows(UnsupportedOperationException::class.java) {
            runBlocking { LinkswellMediaService.verifyInstalledApk(app, 27, "rockchip", "rk3399") }
        }
    }

    private suspend fun verifyFixture(file: File, hash: String) =
        LinkswellMediaService.verifyInstalledApk(app, 27, "rockchip", "rk3399", file.length(), hash)

    private suspend fun LinkswellMediaService.Session.requestAllowed(): Boolean =
        requestHandoff(eligible = { true }, dispatched = {})

    private fun installFixture(case: String = "valid"): File {
        val file = File.createTempFile("eventcenter-", ".apk", app.cacheDir)
        file.writeBytes(ByteArray(37) { it.toByte() })
        val info = ApplicationInfo().apply {
            packageName = LinkswellMediaService.PACKAGE
            enabled = case != "disabledApp"
            flags = if (case == "user") 0 else ApplicationInfo.FLAG_SYSTEM
            sourceDir = file.absolutePath
            if (case == "split") splitSourceDirs = arrayOf("unexpected-split.apk")
        }
        val service = ServiceInfo().apply {
            name = LinkswellMediaService.COMPONENT.className
            packageName = LinkswellMediaService.PACKAGE
            applicationInfo = info
            enabled = case != "disabledService"
            exported = case != "privateService"
            if (case == "permission") permission = "vendor.permission.BIND"
        }
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = LinkswellMediaService.PACKAGE
            applicationInfo = info
            services = arrayOf(service)
        })
        return file
    }

    private fun sha256(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        .joinToString("") { "%02x".format(it) }

    private class ServiceContext(base: Context, val binder: StatusBinder = StatusBinder()) : ContextWrapper(base) {
        var intent: Intent? = null
        var flags = -1
        @Volatile var connection: ServiceConnection? = null
        var binds = 0
        @Volatile var unbinds = 0
        var accepted = true
        var deliverImmediately = true
        var denyBinding = false
        var holdBind: CountDownLatch? = null
        val attempted = CountDownLatch(1)
        val broadcasts = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            intent = Intent(service)
            this.flags = flags
            connection = conn
            binds++
            attempted.countDown()
            holdBind?.let { check(it.await(3, TimeUnit.SECONDS)) }
            if (denyBinding) throw SecurityException("Binding denied")
            if (deliverImmediately) conn.onServiceConnected(LinkswellMediaService.COMPONENT, binder)
            return accepted
        }
        override fun unbindService(conn: ServiceConnection) { assertSame(connection, conn); unbinds++ }
        override fun sendBroadcast(intent: Intent) {
            broadcasts += Intent(intent)
            throw SecurityException("The OEM music-start broadcast is protected")
        }
    }

    private class StatusBinder(val protocol: Protocol = Protocol()) : IBinder by protocol {
        var links = 0
        var unlinks = 0
        var failAfterHandoff = false
        private var recipient: IBinder.DeathRecipient? = null
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val accepted = protocol.transact(code, data, reply, flags)
            if (code == 125 && failAfterHandoff) throw RemoteException("Failure after source selection")
            return accepted
        }
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { links++; this.recipient = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            assertSame(this.recipient, recipient)
            unlinks++
            this.recipient = null
            return true
        }
        fun die() { recipient!!.binderDied() }
    }

    private class Protocol(descriptor: String = LinkswellMediaService.DESCRIPTOR) : Binder() {
        val calls = mutableListOf<Int>()
        val handoffArguments = mutableListOf<Int>()
        val values = mutableMapOf(46 to 11, 90 to 0, 91 to 3)
        var handoffFailure: String? = null
        var onHandoff: () -> Unit = {}
        var denyRead = false
        var rejectRead = false
        var incomplete = false
        var offMain = true
        init { attachInterface(null, descriptor) }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface("com.szchoiceway.eventcenter.IEventService")
            assertEquals(0, flags)
            assertTrue(code in setOf(46, 90, 91, 125))
            calls += code
            offMain = offMain && Looper.myLooper() != Looper.getMainLooper()
            if (code == 125) {
                val mode = data.readInt()
                handoffArguments += mode
                assertEquals(99, mode)
                assertEquals(0, data.dataAvail()) // The sole allowed mutator has one fixed argument.
                onHandoff()
                when (handoffFailure) {
                    "rejected" -> return false
                    "incomplete" -> return true
                    "denied" -> { reply!!.writeException(SecurityException("Source request denied")); return true }
                }
                values[46] = 0
                reply!!.writeNoException()
                return true
            }
            assertEquals(0, data.dataAvail()) // All other calls are argument-free getters.
            if (rejectRead) return false
            if (denyRead) { reply!!.writeException(SecurityException("Status denied")); return true }
            reply!!.writeNoException()
            if (!incomplete) reply.writeInt(values.getValue(code))
            return true
        }
    }
}

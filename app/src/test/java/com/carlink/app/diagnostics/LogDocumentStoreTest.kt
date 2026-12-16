package com.carlink.app.diagnostics

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.carlink.core.diagnostics.EventLog
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 33], application = Application::class, shadows = [LogDocumentStoreTest.RecordingOs::class])
class LogDocumentStoreTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val destination = Uri.parse("content://log.documents/document/report")
    private lateinit var provider: Documents

    @Before fun setUp() {
        EventLog.clear()
        RecordingOs.regular = true
        RecordingOs.syncCalls = 0
        RecordingOs.syncError = 0
        provider = Documents().apply { file = File.createTempFile("destination-", ".txt", this@LogDocumentStoreTest.context.cacheDir) }
        provider.attachInfo(context, ProviderInfo().apply {
            authority = destination.authority
            exported = true
            applicationInfo = context.applicationInfo
        })
        ShadowContentResolver.registerProviderInternal(destination.authority!!, provider)
    }

    @After fun clearEvents() { EventLog.clear() }

    @Test fun preparationProducesUniqueCompleteSnapshotsRestorableByFilename() {
        val first = LogDocumentStore.prepare(context, "First report · USB")
        val bytes = stored(first).readBytes()
        val second = LogDocumentStore.prepare(context, "Second report")
        assertTrue(first.filename != second.filename)
        assertFalse(first.filename.contains('/'))
        assertTrue(first.bytes > 0L)
        assertEquals(bytes.size.toLong(), first.bytes)
        assertEquals(first, LogDocumentStore.require(context, first.filename))
        ConnectionLog.export(context, "A later Share")
        assertArrayEquals(bytes, stored(first).readBytes())
        assertTrue(stored(second).readText().startsWith("Second report"))
        assertEquals(0, provider.writes)
        assertEquals(0, provider.reads)
    }

    @Test fun exactRoundtripUsesFreshReadbackAndTheActualDuplicateName() {
        val prepared = LogDocumentStore.prepare(context, "F-150 · تقرير")
        val result = LogDocumentStore.save(context, prepared.filename, destination)
        assertEquals(provider.name, result.displayName)
        assertEquals(prepared.bytes, result.bytes)
        assertEquals(1, provider.writes)
        assertEquals(1, provider.reads)
        assertEquals(1, RecordingOs.syncCalls)
        assertArrayEquals(stored(prepared).readBytes(), provider.file.readBytes())
        assertEquals(prepared, LogDocumentStore.require(context, prepared.filename))
    }

    @Test fun aProviderThatAcceptsWritesButReopensEmptyMustNotReportSuccess() {
        val prepared = LogDocumentStore.prepare(context, "F-150")
        provider.discardWrites = true
        val failure = assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        assertTrue(failure.message!!, failure.message!!.contains("empty file"))
        assertEquals(1, provider.reads)
        assertEquals(0L, provider.file.length())
        assertEquals(prepared, LogDocumentStore.require(context, prepared.filename))
    }

    @Test fun sameSizeCorruptionCannotPassVerification() {
        val prepared = LogDocumentStore.prepare(context, "F-150")
        provider.corruptOnRead = true
        val failure = assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        assertTrue(failure.message!!, failure.message!!.contains("does not match"))
        assertEquals(prepared.bytes, provider.file.length())
        assertEquals(prepared, LogDocumentStore.require(context, prepared.filename))
    }

    @Test fun shorterAndLongerReadbackAreRejected() {
        val prepared = LogDocumentStore.prepare(context, "F-150")
        for (delta in listOf(-1L, 1L)) {
            provider.resizeOnRead = delta
            val failure = assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
            assertTrue(failure.message!!, failure.message!!.contains("does not match"))
            assertEquals(prepared, LogDocumentStore.require(context, prepared.filename))
        }
    }

    @Test fun writeOrReadbackFailurePreservesTheSameSnapshotForRetry() {
        val prepared = LogDocumentStore.prepare(context, "Original snapshot")
        val original = stored(prepared).readBytes()
        provider.failWrite = true
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        provider.failWrite = false
        provider.denyRead = true
        assertThrows(SecurityException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        provider.denyRead = false
        assertEquals(prepared.bytes, LogDocumentStore.save(context, prepared.filename, destination).bytes)
        assertArrayEquals(original, stored(prepared).readBytes())
    }

    @Test fun shareFallbackKeepsTheExactRedactedPrePickerSnapshot() {
        EventLog.add("Test", "Original phone AA:BB:01:23:45:67 password=PRIVATE_SECRET")
        val prepared = LogDocumentStore.prepare(context, "F-150")
        val snapshot = stored(prepared).readBytes()
        provider.failWrite = true
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        EventLog.add("Test", "LATER_EVENT_MUST_NOT_REPLACE_SNAPSHOT")
        val first = LogDocumentStore.sharePrepared(context, prepared.filename)
        val second = LogDocumentStore.sharePrepared(context, prepared.filename)
        ConnectionLog.export(context, "Another ordinary Share")
        assertTrue(first.parentFile == File(context.cacheDir, CarLinkFileProvider.SHARED_DIR))
        assertTrue(first.name != second.name)
        assertArrayEquals(snapshot, first.readBytes())
        assertArrayEquals(snapshot, second.readBytes())
        assertArrayEquals(snapshot, stored(prepared).readBytes())
        assertFalse(first.readText().contains("LATER_EVENT_MUST_NOT_REPLACE_SNAPSHOT"))
        assertFalse(first.readText().contains("AA:BB:01:23:45:67"))
        assertFalse(first.readText().contains("PRIVATE_SECRET"))
    }

    @Test fun invalidMissingPartialOrEmptySourceDoesNotOpenTheDestination() {
        for (filename in listOf("../outside.txt", "/tmp/outside.txt", ".log-partial.part", "")) {
            assertThrows(IOException::class.java) { LogDocumentStore.require(context, filename) }
        }
        val prepared = LogDocumentStore.prepare(context, "F-150")
        stored(prepared).delete()
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        stored(prepared).writeText("")
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        assertEquals(0, provider.writes)
        assertEquals(0, provider.reads)
    }

    @Test fun aSymlinkCannotTurnAValidFilenameIntoAnUnrelatedPrivateFile() {
        val prepared = LogDocumentStore.prepare(context, "F-150")
        val unrelated = File(context.cacheDir, "unrelated.txt").apply { writeText("PRIVATE_OTHER_DATA") }
        stored(prepared).delete()
        Files.createSymbolicLink(stored(prepared).toPath(), unrelated.toPath())
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        assertEquals(0, provider.writes)
        assertEquals("PRIVATE_OTHER_DATA", unrelated.readText())
    }

    @Test fun regularSyncFailureDoesNotClaimSuccessAndUnsupportedSyncStillVerifies() {
        val prepared = LogDocumentStore.prepare(context, "F-150")
        RecordingOs.syncError = OsConstants.EIO
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        assertEquals(0, provider.reads)
        RecordingOs.syncError = OsConstants.EINVAL
        assertEquals(prepared.bytes, LogDocumentStore.save(context, prepared.filename, destination).bytes)
        provider.discardWrites = true
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
        assertEquals(prepared, LogDocumentStore.require(context, prepared.filename))
    }

    @Test fun nonregularDescriptorsSkipSyncButNeverSkipReadback() {
        val prepared = LogDocumentStore.prepare(context, "F-150")
        RecordingOs.regular = false
        val pipe = ParcelFileDescriptor.createPipe()
        pipe[0].use { pipe[1].use { LogDocumentStore.syncIfRegular(it) } }
        assertEquals(0, RecordingOs.syncCalls)
        assertEquals(prepared.bytes, LogDocumentStore.save(context, prepared.filename, destination).bytes)
        assertEquals(1, provider.reads)
        assertEquals(0, RecordingOs.syncCalls)
        provider.discardWrites = true
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, destination) }
    }

    @Test fun missingDisplayNameFallsBackToPreparedNameAndProviderTextIsBounded() {
        val prepared = LogDocumentStore.prepare(context, "F-150")
        provider.name = null
        assertEquals(prepared.filename, LogDocumentStore.save(context, prepared.filename, destination).displayName)
        provider.name = "\n" + "a".repeat(200) + "\r"
        val name = LogDocumentStore.save(context, prepared.filename, destination).displayName
        assertEquals("a".repeat(160), name)
    }

    @Test fun aFileUriIsNotTreatedAsPermissionToWriteAnArbitraryPath() {
        val prepared = LogDocumentStore.prepare(context, "F-150")
        val unrelated = File(context.cacheDir, "unrelated.txt").apply { writeText("Keep") }
        assertThrows(IOException::class.java) { LogDocumentStore.save(context, prepared.filename, Uri.fromFile(unrelated)) }
        assertEquals("Keep", unrelated.readText())
        assertEquals(0, provider.writes)
    }

    private fun stored(log: PreparedLog) = File(context.cacheDir, "pending-logs/${log.filename}")

    class Documents : ContentProvider() {
        lateinit var file: File
        var name: String? = "carlink-connection-log (1).txt"
        var writes = 0
        var reads = 0
        var failWrite = false
        var denyRead = false
        var discardWrites = false
        var corruptOnRead = false
        var resizeOnRead = 0L

        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (mode == "r") {
                reads++
                if (denyRead) throw SecurityException("Fixture denied readback")
                assertTrue("Write handle must be synced before fresh readback", !RecordingOs.regular || RecordingOs.syncCalls > 0)
                if (corruptOnRead) RandomAccessFile(file, "rw").use { output ->
                    val first = output.read()
                    output.seek(0)
                    output.write(first xor 1)
                }
                if (resizeOnRead != 0L) RandomAccessFile(file, "rw").use { it.setLength(file.length() + resizeOnRead) }
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            assertEquals("wt", mode)
            writes++
            if (failWrite) throw FileNotFoundException("Fixture refused write")
            val actual = if (discardWrites) File.createTempFile("discarded-", ".tmp", file.parentFile) else file
            if (discardWrites) file.writeText("")
            return ParcelFileDescriptor.open(actual,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE)
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
            assertEquals(listOf(OpenableColumns.DISPLAY_NAME), projection?.toList())
            return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf<Any?>(name)) }
        }
        override fun getType(uri: Uri) = "text/plain"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("No insert")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("No delete")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("No update")
    }

    /** ShadowLinux loses fstat's real descriptor mode; model regular/pipe syscall results explicitly. */
    @Implements(Os::class)
    class RecordingOs {
        companion object {
            var regular = true
            var syncCalls = 0
            var syncError = 0

            @JvmStatic @Implementation
            fun fstat(descriptor: FileDescriptor) = StructStat(0, 0,
                (if (regular) OsConstants.S_IFREG else OsConstants.S_IFIFO) or 0b110000000,
                1, 0, 0, 0, 0, 0, 0, 0, 4096, 0)

            @JvmStatic @Implementation
            fun fsync(descriptor: FileDescriptor) {
                syncCalls++
                if (syncError != 0) throw ErrnoException("fsync", syncError)
                descriptor.sync()
            }
        }
    }
}

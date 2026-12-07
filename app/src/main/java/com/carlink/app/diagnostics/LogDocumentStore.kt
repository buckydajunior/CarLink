package com.carlink.app.diagnostics

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Only this private filename, never an absolute path, belongs in saved UI state. */
data class PreparedLog(val filename: String, val bytes: Long)

/** Returned only after a newly opened destination handle matches the prepared report. */
data class SavedLog(val displayName: String, val bytes: Long)

/** One-shot document saving. All methods do file work and must run on an IO worker. */
object LogDocumentStore {
    private const val DIRECTORY = "pending-logs"
    private const val COPY_BYTES = 16 * 1024
    private val filenamePattern = Regex("carlink-connection-log-\\d{8}-\\d{6}-[a-f0-9]{32}\\.txt")

    /** Complete and sync a unique private snapshot before asking Android to create a document. */
    fun prepare(context: Context, header: String): PreparedLog {
        val text = ConnectionLog.captureSnapshot(context, header)
        val directory = directory(context)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("The connection log could not be prepared.")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val filename = "carlink-connection-log-$stamp-${UUID.randomUUID().toString().replace("-", "")}.txt"
        val complete = File(directory, filename)
        val temporary = File.createTempFile(".log-", ".part", directory)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (temporary.length() == 0L || !temporary.setReadOnly() || complete.exists() || !temporary.renameTo(complete)) {
                throw IOException("The connection log could not be prepared.")
            }
            return require(context, filename)
        } catch (error: Exception) {
            temporary.delete()
            complete.delete()
            throw error
        }
    }

    /** Resolve only a completed private report; a lost cache file must be prepared again. */
    fun require(context: Context, filename: String): PreparedLog {
        val file = source(context, filename)
        return PreparedLog(filename, file.length())
    }

    /** Share fallback uses the exact pre-picker snapshot, never a recapture of newer events. */
    fun sharePrepared(context: Context, filename: String): File {
        val prepared = require(context, filename)
        val source = source(context, filename)
        val shared = File(context.cacheDir, CarLinkFileProvider.SHARED_DIR)
        if (!shared.isDirectory && !shared.mkdirs()) throw IOException("The connection log could not be shared.")
        val target = File(shared, "${filename.removeSuffix(".txt")}-${UUID.randomUUID()}.txt")
        try {
            source.inputStream().use { input ->
                FileOutputStream(target).use { output ->
                    val copied = input.copyTo(output)
                    if (copied != prepared.bytes) throw IOException("The prepared connection log changed. Prepare a new log.")
                    output.fd.sync()
                }
            }
            if (!target.setReadOnly()) throw IOException("The connection log could not be shared.")
            return target
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    /**
     * Copy to the exact URI Android granted, close it, then verify fresh-handle bytes and SHA-256.
     * A failed or unverifiable destination never removes the good private source, so Save can retry.
     */
    fun save(context: Context, filename: String, uri: Uri): SavedLog {
        val prepared = require(context, filename)
        val file = source(context, filename)
        if (uri.scheme != "content" || uri.authority.isNullOrEmpty()) {
            throw IOException("Android did not provide a document save location.")
        }
        checkInterrupted()
        val resolver = context.contentResolver
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(COPY_BYTES)
        val descriptor = resolver.openFileDescriptor(uri, "wt")
            ?: throw IOException("The save location could not be opened.")
        var copied = 0L
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            file.inputStream().use { input ->
                while (true) {
                    checkInterrupted()
                    val count = input.read(buffer)
                    if (count < 0) break
                    copied += count
                    if (copied > prepared.bytes) throw IOException("The prepared connection log changed. Prepare a new log.")
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
            if (copied != prepared.bytes || copied == 0L) throw IOException("The prepared connection log is incomplete. Prepare a new log.")
            checkInterrupted()
            output.flush()
            syncIfRegular(descriptor)
        }
        checkInterrupted()
        val expectedHash = digest.digest()
        val savedHash = MessageDigest.getInstance("SHA-256")
        var readBack = 0L
        val reopened = resolver.openFileDescriptor(uri, "r")
            ?: throw IOException("The saved file could not be reopened for verification. The prepared log is kept.")
        ParcelFileDescriptor.AutoCloseInputStream(reopened).use { input ->
            while (true) {
                checkInterrupted()
                val count = input.read(buffer)
                if (count < 0) break
                readBack += count
                if (readBack > prepared.bytes) throw mismatch()
                savedHash.update(buffer, 0, count)
            }
        }
        if (readBack == 0L) throw IOException("The save location returned an empty file. The prepared log is kept; try another location.")
        if (readBack != prepared.bytes || !savedHash.digest().contentEquals(expectedHash)) throw mismatch()
        checkInterrupted()
        return SavedLog(displayName(context, uri, filename), readBack)
    }

    /** A pipe/cloud provider may not support sync; readback remains mandatory in every case. */
    internal fun syncIfRegular(descriptor: ParcelFileDescriptor) {
        val regular = try {
            OsConstants.S_ISREG(Os.fstat(descriptor.fileDescriptor).st_mode)
        } catch (_: ErrnoException) { false }
        if (!regular) return
        try {
            Os.fsync(descriptor.fileDescriptor)
        } catch (error: ErrnoException) {
            if (error.errno != OsConstants.EINVAL && error.errno != OsConstants.ENOSYS && error.errno != OsConstants.EOPNOTSUPP) {
                throw IOException("The save location could not finish writing the connection log. The prepared log is kept.", error)
            }
        }
    }

    private fun source(context: Context, filename: String): File {
        if (!filenamePattern.matches(filename)) throw IOException("The prepared connection log is unavailable. Prepare a new log.")
        val file = File(directory(context).canonicalFile, filename)
        if (file.canonicalFile != file || !file.isFile || file.length() <= 0L) {
            throw IOException("The prepared connection log is unavailable. Prepare a new log.")
        }
        return file
    }

    private fun directory(context: Context) = File(context.cacheDir, DIRECTORY)

    private fun displayName(context: Context, uri: Uri, fallback: String): String = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (column >= 0 && cursor.moveToFirst()) {
                cursor.getString(column)?.filterNot(Char::isISOControl)?.take(160)?.takeIf(String::isNotBlank)
            } else null
        } ?: fallback
    } catch (_: Exception) { fallback }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Connection log save cancelled. The prepared log is kept.")
    }

    private fun mismatch() = IOException("The saved file does not match the prepared connection log. The prepared log is kept; try another location.")
}

package me.timschneeberger.rootlessjamesdsp.session.dump.utils

import android.content.Context
import android.os.ParcelFileDescriptor
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasDumpPermission
import rikka.shizuku.SystemServiceHelper
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object DumpUtils {
    private const val DEFAULT_TIMEOUT_MS = 2500L
    private const val MAX_DUMP_BYTES = 512 * 1024
    private const val READ_BUF_BYTES = 8 * 1024

    private val dumpExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "TarnDSP-DumpReader").apply {
            isDaemon = true
        }
    }

    fun dumpLines(
        context: Context,
        service: String,
        args: Array<String> = arrayOf<String>(),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxBytes: Int = MAX_DUMP_BYTES,
    ): List<String>? {
        return dumpAll(context, service, args, timeoutMs, maxBytes)?.lines()
    }

    fun dumpAll(
        context: Context,
        service: String,
        args: Array<String> = arrayOf<String>(),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxBytes: Int = MAX_DUMP_BYTES,
    ): String? {
        if(!context.hasDumpPermission())
            return null

        var readPipe: ParcelFileDescriptor? = null
        try {
            val serviceBinder = SystemServiceHelper.getSystemService(service)
            if (serviceBinder == null) {
                Timber.wtf("Service '$service' does not exist")
                return null
            }

            val pipe = ParcelFileDescriptor.createPipe()
            readPipe = pipe[0]
            pipe[1].use { writePipe ->
                serviceBinder.dumpAsync(writePipe.fileDescriptor, args)
            }

            val activeReadPipe = readPipe
            val future = dumpExecutor.submit(Callable {
                val out = ByteArrayOutputStream()
                val buf = ByteArray(READ_BUF_BYTES)
                ParcelFileDescriptor.AutoCloseInputStream(activeReadPipe).use { input ->
                    var total = 0
                    while (total < maxBytes) {
                        val toRead = minOf(buf.size, maxBytes - total)
                        val n = input.read(buf, 0, toRead)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                }
                out.toString(Charsets.UTF_8.name())
            })

            return try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                Timber.w("Dump of '$service' timed out after ${timeoutMs}ms; closing pipe")
                try { activeReadPipe.close() } catch (_: IOException) {}
                future.cancel(true)
                null
            }
        }
        catch (ex: IOException)
        {
            Timber.e("IOException during dump")
            Timber.d(ex)
            return null
        }
        catch (ex: Exception)
        {
            Timber.wtf(ex)
            return null
        }
        finally {
            try { readPipe?.close() } catch (_: IOException) {}
        }
    }
}
package me.timschneeberger.rootlessjamesdsp.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import rikka.shizuku.Shizuku
import timber.log.Timber
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages binding to [ShizukuSubmixUserService] and opening/closing the
 * AudioPolicy LOOP_BACK (or fallback REMOTE_SUBMIX) PCM pipe cleanly.
 */
class ShizukuSubmixClient(
    private val context: Context,
    private val onRemoteDied: () -> Unit,
) {
    data class CaptureHandle(
        val readFd: ParcelFileDescriptor,
        val policyMode: Boolean,
    )

    @Volatile
    private var remoteBinder: IBinder? = null
    private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile
    private var connectLatch: CountDownLatch? = null
    private val clientToken = Binder()
    private val remoteDiedNotified = AtomicBoolean(false)

    private fun notifyRemoteDied() {
        if (remoteDiedNotified.compareAndSet(false, true)) {
            onRemoteDied()
        }
    }

    private val deathRecipient = IBinder.DeathRecipient {
        Timber.w("ShizukuSubmixClient: remote UserService died")
        remoteBinder = null
        notifyRemoteDied()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Timber.i("ShizukuSubmixClient: UserService connected")
            remoteDiedNotified.set(false)
            remoteBinder = service
            try {
                service?.linkToDeath(deathRecipient, 0)
            } catch (_: Throwable) {}
            connectLatch?.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Timber.w("ShizukuSubmixClient: UserService disconnected")
            remoteBinder = null
            notifyRemoteDied()
        }
    }

    @Synchronized
    fun ensureConnected(timeoutMs: Long = 5000L): Boolean {
        if (remoteBinder?.isBinderAlive == true) return true
        if (!isShizukuReady()) return false

        val latch = CountDownLatch(1)
        connectLatch = latch

        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuSubmixUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("submix")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        boundArgs = args
        return try {
            Shizuku.bindUserService(args, connection)
            val connected = latch.await(timeoutMs, TimeUnit.MILLISECONDS) && remoteBinder?.isBinderAlive == true
            if (!connected) {
                Timber.w("ShizukuSubmixClient: bindUserService timed out after ${timeoutMs}ms; unbinding")
                try {
                    Shizuku.unbindUserService(args, connection, false)
                } catch (t: Throwable) {
                    Timber.w(t, "ShizukuSubmixClient: unbind after timeout failed")
                }
                boundArgs = null
            }
            connected
        } catch (t: Throwable) {
            Timber.e(t, "ShizukuSubmixClient: bindUserService failed")
            boundArgs = null
            false
        } finally {
            connectLatch = null
        }
    }

    fun startCapture(
        sampleRate: Int,
        encoding: Int,
        chunkBytes: Int,
        filterUids: IntArray,
        whitelistMode: Boolean,
        bypassGames: Boolean,
        myUid: Int,
    ): CaptureHandle? {
        val binder = remoteBinder?.takeIf { it.isBinderAlive } ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuSubmixUserService.DESCRIPTOR)
            data.writeInt(sampleRate)
            data.writeInt(encoding)
            data.writeInt(chunkBytes)
            data.writeIntArray(filterUids)
            data.writeInt(if (whitelistMode) 1 else 0)
            data.writeInt(if (bypassGames) 1 else 0)
            data.writeInt(myUid)
            data.writeStrongBinder(clientToken)
            binder.transact(ShizukuSubmixUserService.TX_START_CAPTURE, data, reply, 0)
            reply.readException()
            if (reply.readInt() != 0) {
                val policyMode = reply.readInt() != 0
                val pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply)
                CaptureHandle(pfd, policyMode)
            } else {
                null
            }
        } catch (t: Throwable) {
            Timber.e(t, "ShizukuSubmixClient: startCapture transact failed")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun stopCapture() {
        val binder = remoteBinder?.takeIf { it.isBinderAlive } ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShizukuSubmixUserService.DESCRIPTOR)
            binder.transact(ShizukuSubmixUserService.TX_STOP_CAPTURE, data, reply, 0)
            reply.readException()
        } catch (t: Throwable) {
            Timber.w(t, "ShizukuSubmixClient: stopCapture failed")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun unbind() {
        stopCapture()
        val binder = remoteBinder
        if (binder?.isBinderAlive == true) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                binder.transact(ShizukuSubmixUserService.TX_SHIZUKU_DESTROY, data, reply, IBinder.FLAG_ONEWAY)
            } catch (_: Throwable) {
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        try {
            remoteBinder?.unlinkToDeath(deathRecipient, 0)
        } catch (_: Throwable) {}
        remoteBinder = null
        boundArgs?.let { args ->
            try {
                Shizuku.unbindUserService(args, connection, true)
            } catch (t: Throwable) {
                Timber.w(t, "ShizukuSubmixClient: unbindUserService failed")
            }
        }
        boundArgs = null
    }

    companion object {
        fun isShizukuReady(): Boolean {
            return try {
                Shizuku.pingBinder() &&
                    !Shizuku.isPreV11() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        }
    }
}

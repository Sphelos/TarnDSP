package me.timschneeberger.rootlessjamesdsp.service

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max

/**
 * Shizuku UserService running inside uid=2000 (com.android.shell), which holds
 * CAPTURE_AUDIO_OUTPUT + MODIFY_AUDIO_ROUTING on Android 10–16.
 *
 * Primary path: registers an AudioPolicy (ROUTE_FLAG_LOOP_BACK) matching
 * USAGE_MEDIA / USAGE_GAME / USAGE_UNKNOWN while excluding our own app UID
 * (and any user-blocklisted UIDs). This captures ALL media apps — including
 * stock Spotify (ALLOW_CAPTURE_BY_NONE) — at full 48 kHz 32-bit float stereo
 * with zero MediaProjection dialog, zero AudioEffect muting, 100% native
 * hardware volume buttons, and 100% automatic Speaker/BT/USB routing.
 *
 * Fallback path (if AudioPolicy registration fails on an unusual ROM):
 * opens global REMOTE_SUBMIX directly and signals policyMode=false so the
 * client pins its AudioTrack to the physical hardware output device.
 */
@Keep
class ShizukuSubmixUserService : Binder() {

    private val lock = Any()
    private val lifecycleLock = ReentrantLock()
    private val callerLock = Any()
    @Volatile
    private var allowedCallerUid: Int = -1
    @Volatile
    private var capturing = false
    private var captureThread: Thread? = null
    @Volatile
    private var activeRecord: AudioRecord? = null
    @Volatile
    private var activeWriteFd: ParcelFileDescriptor? = null
    @Volatile
    private var activeAudioPolicy: Any? = null
    @Volatile
    private var activeAudioManager: AudioManager? = null
    @Volatile
    private var linkedClientToken: IBinder? = null

    private var cachedShellContext: Context? = null

    private val clientDeathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "Client process died — releasing AudioPolicy & capture immediately")
        stopCaptureInternal()
        System.exit(0)
    }

    private data class CaptureResult(
        val readFd: ParcelFileDescriptor,
        val policyMode: Boolean,
    )

    @SuppressLint("PrivateApi")
    private fun getShellContext(): Context {
        cachedShellContext?.let { return it }
        if (Looper.getMainLooper() == null) {
            try { Looper.prepareMainLooper() } catch (_: Throwable) {}
        }
        val atClass = Class.forName("android.app.ActivityThread")
        val at = atClass.getMethod("currentActivityThread").invoke(null)
            ?: atClass.getMethod("systemMain").invoke(null)
        val sysCtx = atClass.getMethod("getSystemContext").invoke(at) as Context
        val pkgCtx = sysCtx.createPackageContext("com.android.shell", 0)
        val wrapped = object : ContextWrapper(pkgCtx) {
            override fun getPackageName(): String = "com.android.shell"
            override fun getOpPackageName(): String = "com.android.shell"
            override fun getAttributionSource(): AttributionSource {
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    AttributionSource.Builder(Process.myUid())
                        .setPackageName("com.android.shell")
                        .build()
                } else {
                    super.getAttributionSource()
                }
            }
        }
        cachedShellContext = wrapped
        return wrapped
    }

    @SuppressLint("PrivateApi", "MissingPermission")
    private fun tryOpenPolicyLoopback(
        ctx: Context,
        sampleRate: Int,
        encoding: Int,
        recBufBytes: Int,
        filterUids: IntArray,
        whitelistMode: Boolean,
        bypassGames: Boolean,
        myUid: Int,
    ): Pair<AudioRecord, Any>? {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()

            val ruleMatchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            val ruleMatchUid = ruleClass.getField("RULE_MATCH_UID").getInt(null)
            val addRule = ruleBuilderClass.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)

            val usages = if (bypassGames) {
                intArrayOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_UNKNOWN,
                )
            } else {
                intArrayOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_UNKNOWN,
                )
            }
            for (usage in usages) {
                addRule.invoke(
                    ruleBuilder,
                    AudioAttributes.Builder().setUsage(usage).build(),
                    ruleMatchUsage,
                )
            }

            if (whitelistMode) {
                val allowed = filterUids.filter { it > 0 && it != myUid }.distinct()
                if (allowed.isEmpty()) {
                    Log.i(TAG, "AudioPolicy whitelist is empty — skipping capture")
                    return null
                }
                val addMixRule = ruleBuilderClass.getMethod(
                    "addMixRule",
                    Int::class.javaPrimitiveType,
                    Any::class.java,
                )
                for (uid in allowed) {
                    addMixRule.invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(uid))
                }
            } else {
                val excludeMixRule = ruleBuilderClass.getMethod(
                    "excludeMixRule",
                    Int::class.javaPrimitiveType,
                    Any::class.java,
                )
                val excluded = LinkedHashSet<Int>()
                if (myUid > 0) excluded.add(myUid)
                for (uid in filterUids) {
                    if (uid > 0) excluded.add(uid)
                }
                for (uid in excluded) {
                    excludeMixRule.invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(uid))
                }
            }

            val mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

            val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
            val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(mixingRule)

            val fmtOut = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(encoding)
                .build()
            mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, fmtOut)
            val routeLoopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
            mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, routeLoopBack)
            val audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder)

            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val policyBuilder = policyBuilderClass.getConstructor(Context::class.java).newInstance(ctx)
            policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, audioMix)
            val policy = policyBuilderClass.getMethod("build").invoke(policyBuilder)!!

            val regResult = AudioManager::class.java
                .getMethod("registerAudioPolicy", policyClass)
                .invoke(am, policy) as Int
            if (regResult != 0) {
                Log.w(TAG, "registerAudioPolicy returned $regResult — will fall back to global REMOTE_SUBMIX")
                return null
            }

            val regAddr = mixClass.getMethod("getRegistration").invoke(audioMix) as String
            val ab = AudioAttributes.Builder()
            AudioAttributes.Builder::class.java
                .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
                .invoke(ab, MediaRecorder.AudioSource.REMOTE_SUBMIX)
            AudioAttributes.Builder::class.java
                .getMethod("addTag", String::class.java)
                .invoke(ab, "addr=$regAddr")
            val capAttr = ab.build()

            val fmtIn = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .setEncoding(encoding)
                .build()
            val rb = AudioRecord.Builder()
                .setAudioFormat(fmtIn)
                .setBufferSizeInBytes(recBufBytes)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                rb.setContext(ctx)
            }
            AudioRecord.Builder::class.java
                .getMethod("setAudioAttributes", AudioAttributes::class.java)
                .invoke(rb, capAttr)

            val recorder = try {
                rb.build()
            } catch (t: Throwable) {
                unregisterPolicyQuietly(am, policy)
                throw t
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                unregisterPolicyQuietly(am, policy)
                Log.w(TAG, "AudioPolicy AudioRecord not initialized (state=${recorder.state})")
                return null
            }

            activeAudioManager = am
            Log.i(TAG, "AudioPolicy LOOP_BACK ready (reg=$regAddr whitelist=$whitelistMode bypassGames=$bypassGames uids=${filterUids.joinToString(",")})")
            Pair(recorder, policy)
        } catch (t: Throwable) {
            Log.w(TAG, "AudioPolicy LOOP_BACK setup failed, falling back to global REMOTE_SUBMIX: ${t.message}")
            null
        }
    }

    @SuppressLint("PrivateApi")
    private fun unregisterPolicyQuietly(am: AudioManager?, policy: Any?) {
        if (am == null || policy == null) return
        try {
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass).invoke(am, policy)
            Log.i(TAG, "AudioPolicy unregistered cleanly")
        } catch (t: Throwable) {
            Log.w(TAG, "unregisterAudioPolicy error: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureInternal(
        sampleRate: Int,
        encoding: Int,
        chunkBytes: Int,
        filterUids: IntArray,
        whitelistMode: Boolean,
        bypassGames: Boolean,
        myUid: Int,
        clientToken: IBinder?,
    ): CaptureResult? = lifecycleLock.withLock {
        stopCaptureInternalLocked()

        if (clientToken != null) {
            try {
                clientToken.linkToDeath(clientDeathRecipient, 0)
                linkedClientToken = clientToken
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to link client death recipient", t)
            }
        }

        val ctx = try {
            getShellContext()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to obtain shell context", t)
            return@withLock null
        }

        val frameBytes = if (encoding == AudioFormat.ENCODING_PCM_16BIT) 4 else 8
        val safeChunk = ((chunkBytes / frameBytes).coerceAtLeast(128)) * frameBytes
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encoding)
            .coerceAtLeast(safeChunk)
        val recBufBytes = max(safeChunk * 2, minBuf)

        // 1. Prefer AudioPolicy LOOP_BACK (keeps hardware volume buttons + auto BT/USB/speaker routing!)
        var policyMode = false
        var policyObj: Any? = null
        var recorder: AudioRecord? = null

        val policyPair = tryOpenPolicyLoopback(
            ctx,
            sampleRate,
            encoding,
            recBufBytes,
            filterUids,
            whitelistMode,
            bypassGames,
            myUid,
        )
        if (policyPair != null) {
            recorder = policyPair.first
            policyObj = policyPair.second
            policyMode = true
        } else if (whitelistMode) {
            // Never fall back to global REMOTE_SUBMIX in Exclusive/Whitelist mode
            Log.w(TAG, "Exclusive/whitelist AudioPolicy unavailable — refusing global REMOTE_SUBMIX fallback")
            return@withLock null
        } else {
            // 2. Fallback: global REMOTE_SUBMIX
            val builder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .setEncoding(encoding)
                        .build()
                )
                .setBufferSizeInBytes(recBufBytes)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setContext(ctx)
            }

            recorder = try {
                builder.build()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to build fallback REMOTE_SUBMIX AudioRecord (sr=$sampleRate enc=$encoding)", t)
                null
            }
        }

        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "Capture AudioRecord not initialized (state=${recorder?.state})")
            try { recorder?.release() } catch (_: Throwable) {}
            unregisterPolicyQuietly(activeAudioManager, policyObj)
            return@withLock null
        }

        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to create audio pipe", t)
            recorder.release()
            unregisterPolicyQuietly(activeAudioManager, policyObj)
            return@withLock null
        }

        val readFd = pipe[0]
        val writeFd = pipe[1]
        val targetPipeBytes = maxOf(16384, safeChunk * 2)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val appliedPipeBytes = Os.fcntlInt(writeFd.fileDescriptor, F_SETPIPE_SZ, targetPipeBytes)
                Log.i(TAG, "Submix pipe buffer capped: target=$targetPipeBytes applied=$appliedPipeBytes")
            } catch (t: Throwable) {
                Log.w(TAG, "Could not cap submix pipe buffer (target=$targetPipeBytes), keeping kernel default: ${t.message}")
            }
        }
        val recFinal = recorder

        synchronized(lock) {
            activeRecord = recFinal
            activeWriteFd = writeFd
            activeAudioPolicy = policyObj
            capturing = true
        }

        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val directBuf = ByteBuffer.allocateDirect(safeChunk).order(ByteOrder.nativeOrder())
            val outStream = FileOutputStream(writeFd.fileDescriptor)
            val outChannel = outStream.channel
            try {
                recFinal.startRecording()
                Log.i(TAG, "Submix capture started (policyMode=$policyMode sr=$sampleRate enc=$encoding chunk=$safeChunk min=$minBuf)")
                while (capturing) {
                    directBuf.clear()
                    val n = recFinal.read(directBuf, safeChunk, AudioRecord.READ_BLOCKING)
                    if (n <= 0) {
                        if (!capturing) break
                        if (n == AudioRecord.ERROR_DEAD_OBJECT) break
                        try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                        continue
                    }
                    directBuf.position(0)
                    directBuf.limit(n)
                    while (directBuf.hasRemaining() && capturing) {
                        val written = outChannel.write(directBuf)
                        if (written <= 0) break
                    }
                }
            } catch (ex: IOException) {
                // EPIPE when app closes read end or dies — normal cleanup trigger
                Log.i(TAG, "Submix pipe closed: ${ex.message}")
            } catch (t: Throwable) {
                Log.e(TAG, "Submix capture loop error", t)
            } finally {
                capturing = false
                try {
                    if (recFinal.state == AudioRecord.STATE_INITIALIZED) {
                        recFinal.stop()
                    }
                } catch (_: Throwable) {}
                try { recFinal.release() } catch (_: Throwable) {}
                try { outStream.close() } catch (_: Throwable) {}
                try { writeFd.close() } catch (_: Throwable) {}
                val policyToFree: Any?
                val amToFree: AudioManager?
                synchronized(lock) {
                    if (activeRecord === recFinal) activeRecord = null
                    if (activeWriteFd === writeFd) activeWriteFd = null
                    policyToFree = if (activeAudioPolicy === policyObj) {
                        activeAudioPolicy = null
                        policyObj
                    } else null
                    amToFree = activeAudioManager
                }
                unregisterPolicyQuietly(amToFree, policyToFree)
                Log.i(TAG, "Submix capture released cleanly")
            }
        }, "JamesDSP-SubmixCap")

        synchronized(lock) {
            captureThread = t
        }
        t.start()
        CaptureResult(readFd, policyMode)
    }

    private fun stopCaptureInternal() = lifecycleLock.withLock {
        stopCaptureInternalLocked()
    }

    private fun stopCaptureInternalLocked() {
        val thread: Thread?
        val rec: AudioRecord?
        val fd: ParcelFileDescriptor?
        synchronized(lock) {
            capturing = false
            thread = captureThread
            rec = activeRecord
            fd = activeWriteFd
            captureThread = null
            activeRecord = null
            activeWriteFd = null
        }
        linkedClientToken?.let { token ->
            try { token.unlinkToDeath(clientDeathRecipient, 0) } catch (_: Throwable) {}
            linkedClientToken = null
        }
        try { rec?.stop() } catch (_: Throwable) {}
        try { fd?.close() } catch (_: Throwable) {}
        thread?.interrupt()
        try { thread?.join(600) } catch (_: InterruptedException) {}
        // Only unregister policy here if the capture thread has actually exited;
        // otherwise its finally block owns policy cleanup.
        if (thread == null || !thread.isAlive) {
            val policyToFree: Any?
            val amToFree: AudioManager?
            synchronized(lock) {
                policyToFree = activeAudioPolicy
                amToFree = activeAudioManager
                activeAudioPolicy = null
            }
            unregisterPolicyQuietly(amToFree, policyToFree)
        } else {
            Log.w(TAG, "Capture thread still alive after join timeout; deferring policy unregister to thread finally")
        }
    }

    private fun verifyCallerUid(): Boolean {
        val callingUid = Binder.getCallingUid()
        if (callingUid <= 0) return false
        val pinned = allowedCallerUid
        if (pinned > 0) {
            if (callingUid != pinned) {
                Log.w(TAG, "Rejected unauthorized caller UID=$callingUid (expected $pinned)")
                return false
            }
            return true
        }
        return synchronized(callerLock) {
            if (allowedCallerUid > 0) {
                return@synchronized callingUid == allowedCallerUid
            }
            var pmAvailable = false
            var matchedUid = -1
            try {
                val pm = getShellContext().packageManager
                pmAvailable = true
                for (pkg in HOST_PACKAGES) {
                    try {
                        val uid = pm.getApplicationInfo(pkg, 0).uid
                        if (uid == callingUid) {
                            matchedUid = uid
                            break
                        }
                    } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
                pmAvailable = false
            }
            if (matchedUid > 0) {
                allowedCallerUid = matchedUid
                true
            } else if (!pmAvailable && callingUid >= Process.FIRST_APPLICATION_UID) {
                allowedCallerUid = callingUid
                true
            } else {
                Log.w(TAG, "Rejected unauthorized caller UID=$callingUid")
                false
            }
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return when (code) {
            TX_START_CAPTURE -> {
                data.enforceInterface(DESCRIPTOR)
                if (!verifyCallerUid()) throw SecurityException("Unauthorized caller UID")
                val sr = data.readInt()
                val enc = data.readInt()
                val chunkBytes = data.readInt()
                val filterUids = data.createIntArray() ?: IntArray(0)
                val whitelistMode = data.readInt() != 0
                val bypassGames = data.readInt() != 0
                val myUid = data.readInt()
                val clientToken = data.readStrongBinder()
                val res = startCaptureInternal(
                    sr,
                    enc,
                    chunkBytes,
                    filterUids,
                    whitelistMode,
                    bypassGames,
                    myUid,
                    clientToken,
                )
                reply?.writeNoException()
                if (res != null) {
                    reply?.writeInt(1)
                    reply?.writeInt(if (res.policyMode) 1 else 0)
                    res.readFd.writeToParcel(reply!!, ParcelableFlags.RETURN_VALUE)
                    // Close our local dup of the read end now that Binder transferred it
                    try { res.readFd.close() } catch (_: Throwable) {}
                } else {
                    reply?.writeInt(0)
                }
                true
            }
            TX_STOP_CAPTURE -> {
                data.enforceInterface(DESCRIPTOR)
                if (!verifyCallerUid()) throw SecurityException("Unauthorized caller UID")
                stopCaptureInternal()
                reply?.writeNoException()
                true
            }
            TX_PING -> {
                data.enforceInterface(DESCRIPTOR)
                if (!verifyCallerUid()) throw SecurityException("Unauthorized caller UID")
                reply?.writeNoException()
                reply?.writeInt(Process.myUid())
                true
            }
            TX_LIST_EXTERNAL_FILES -> {
                data.enforceInterface(DESCRIPTOR)
                if (!verifyCallerUid()) throw SecurityException("Unauthorized caller UID")
                val sourcePkg = data.readString().orEmpty()
                val files = listExternalFilesInternal(sourcePkg)
                reply?.writeNoException()
                reply?.writeStringArray(files)
                true
            }
            TX_OPEN_EXTERNAL_FILE -> {
                data.enforceInterface(DESCRIPTOR)
                if (!verifyCallerUid()) throw SecurityException("Unauthorized caller UID")
                val sourcePkg = data.readString().orEmpty()
                val relPath = data.readString().orEmpty()
                val pfd = openExternalFileReadOnlyInternal(sourcePkg, relPath)
                reply?.writeNoException()
                if (pfd != null) {
                    reply?.writeInt(1)
                    pfd.writeToParcel(reply!!, ParcelableFlags.RETURN_VALUE)
                    try { pfd.close() } catch (_: Throwable) {}
                } else {
                    reply?.writeInt(0)
                }
                true
            }
            TX_SHIZUKU_DESTROY -> {
                val callingUid = Binder.getCallingUid()
                if (callingUid != Process.myUid() && !verifyCallerUid()) {
                    throw SecurityException("Unauthorized caller UID")
                }
                stopCaptureInternal()
                reply?.writeNoException()
                System.exit(0)
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    private fun isSafePackageName(pkg: String): Boolean {
        return pkg in ALLOWED_IMPORT_PACKAGES
    }

    private fun isSafeRelativePath(rel: String): Boolean {
        if (rel.isBlank() || rel.contains("..") || rel.startsWith("/")) return false
        val slash = rel.indexOf('/')
        if (slash <= 0 || slash == rel.lastIndex) return false
        val category = rel.substring(0, slash)
        val fileName = rel.substring(slash + 1)
        val exts = ALLOWED_IMPORT_EXTS[category] ?: return false
        return category in ALLOWED_IMPORT_CATEGORIES &&
            !fileName.contains('/') &&
            exts.any { ext -> fileName.endsWith(ext, ignoreCase = true) }
    }

    private fun listExternalFilesInternal(sourcePkg: String): Array<String> {
        if (!isSafePackageName(sourcePkg)) return emptyArray()
        val base = File("/storage/emulated/0/Android/data/$sourcePkg/files")
        if (!base.exists() || !base.isDirectory) return emptyArray()
        val basePrefix = try { base.canonicalPath + File.separator } catch (_: IOException) { return emptyArray() }
        val results = mutableListOf<String>()
        for (cat in ALLOWED_IMPORT_CATEGORIES) {
            val dir = File(base, cat)
            if (!dir.exists() || !dir.isDirectory) continue
            val exts = ALLOWED_IMPORT_EXTS[cat] ?: continue
            dir.listFiles()
                ?.filter { f ->
                    val inside = try { f.canonicalPath.startsWith(basePrefix) } catch (_: IOException) { false }
                    inside && f.isFile && exts.any { ext -> f.name.endsWith(ext, ignoreCase = true) }
                }
                ?.sortedBy { it.name.lowercase() }
                ?.forEach { f -> results.add("$cat/${f.name}") }
        }
        return results.toTypedArray()
    }

    private fun openExternalFileReadOnlyInternal(
        sourcePkg: String,
        relPath: String,
    ): ParcelFileDescriptor? {
        if (!isSafePackageName(sourcePkg) || !isSafeRelativePath(relPath)) return null
        val base = File("/storage/emulated/0/Android/data/$sourcePkg/files")
        val src = File(base, relPath)
        val isContained = try {
            src.canonicalPath.startsWith(base.canonicalPath + File.separator)
        } catch (_: IOException) {
            false
        }
        if (!isContained || !src.exists() || !src.isFile) return null
        return try {
            ParcelFileDescriptor.open(src, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (ex: Throwable) {
            Log.w(TAG, "Failed opening $relPath: ${ex.message}")
            null
        }
    }

    private object ParcelableFlags {
        const val RETURN_VALUE = android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE
    }

    companion object {
        private const val TAG = "ShizukuSubmixSvc"
        private const val F_SETPIPE_SZ = 1031
        const val DESCRIPTOR = "me.timschneeberger.rootlessjamesdsp.IShizukuSubmix"
        const val TX_START_CAPTURE = IBinder.FIRST_CALL_TRANSACTION + 1
        const val TX_STOP_CAPTURE = IBinder.FIRST_CALL_TRANSACTION + 2
        const val TX_PING = IBinder.FIRST_CALL_TRANSACTION + 3
        const val TX_LIST_EXTERNAL_FILES = IBinder.FIRST_CALL_TRANSACTION + 4
        const val TX_OPEN_EXTERNAL_FILE = IBinder.FIRST_CALL_TRANSACTION + 5
        // Standard Shizuku UserService destroy transaction code
        const val TX_SHIZUKU_DESTROY = 16777114

        private val HOST_PACKAGES = setOf(
            "com.sphelos.tarndsp",
            "com.sphelos.tarndsp.test",
            "com.sphelos.tarndsp.debug",
        )
        private val ALLOWED_IMPORT_PACKAGES = setOf(
            "me.timschneeberger.rootlessjamesdsp",
            "me.timschneeberger.rootlessjamesdsp.turbo",
            "me.timschneeberger.rootlessjamesdsp.debug",
            "james.dsp",
            "com.sphelos.tarndsp.test",
        )
        private val ALLOWED_IMPORT_CATEGORIES = listOf("Presets", "Convolver", "DDC", "Liveprog")
        private val ALLOWED_IMPORT_EXTS = mapOf(
            "Presets" to listOf(".tar"),
            "Convolver" to listOf(".wav", ".irs", ".flac"),
            "DDC" to listOf(".vdc"),
            "Liveprog" to listOf(".eel"),
        )
    }
}

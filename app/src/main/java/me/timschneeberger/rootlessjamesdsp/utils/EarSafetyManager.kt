package me.timschneeberger.rootlessjamesdsp.utils

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * Manages WHO / ITU-T H.870 safe-listening dose tracking (rolling 7-day window),
 * per-headphone max SPL calibration memory, continuous listening break reminders,
 * and throttled gentle notifications.
 *
 * Standard reference (WHO / ITU-T H.870):
 *   - 80 dBA for 40 hours/week = 100% weekly sound dose (144,000 reference seconds)
 *   - 3 dB exchange rate: dose rate scales by 10^((dBA - 80) / 10)
 *   - Levels below 60 dBA contribute 0 dose (safe noise floor)
 */
object EarSafetyManager {
    private const val PREF_DOSE_STORE = "tarndsp_ear_safety_dose"
    private const val KEY_DAY_DOSE_PREFIX = "day_dose_"
    private const val KEY_DAY_SEC_PREFIX = "day_sec_"
    private const val KEY_DEVICE_SPL_PREFIX = "dev_spl_"
    private const val KEY_NOTIF_80_DAY = "notif_80_day"
    private const val KEY_NOTIF_100_DAY = "notif_100_day"

    private const val WEEKLY_REF_SECONDS = 40.0 * 3600.0 // 144,000 s at 80 dBA = 100%
    private const val MIN_DOSE_DBA = 60.0
    private const val FLUSH_INTERVAL_MS = 15_000L
    private const val BREAK_SILENCE_RESET_MS = 5 * 60 * 1000L // 5 min silence resets break timer

    const val MODE_MONITOR = 0
    const val MODE_NUDGE = 1
    const val MODE_AUTO_GUARD = 2

    data class Config(
        val enabled: Boolean,
        val mode: Int,
        val ceilingDba: Float,
        val spikeGuard: Boolean,
        val maxSplDb: Float,
        val showHud: Boolean,
        val breakMinutes: Int,
        val skipSpeaker: Boolean,
    )

    data class DoseSnapshot(
        val todayDosePercent: Float,
        val weeklyDosePercent: Float,
        val todayMinutes: Int,
        val continuousMinutes: Int,
    )

    private val lock = Any()
    // Strictly ordered outside `lock` (never acquire `spLock` while holding `lock`).
    private val spLock = Any()
    private val bgExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TarnDSP-EarSafety").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 2
        }
    }

    private var loaded = false
    private var loadingScheduled = false
    private var currentDay: Long = -1L
    private var notif80Day: Long = -1L
    private var notif100Day: Long = -1L
    private var pendingNotif80Day: Long = -1L
    private var pendingNotif100Day: Long = -1L
    private var flushScheduled = false
    private var resetGeneration: Long = 0L
    private val dailyDose = LinkedHashMap<Long, Double>()
    private val dailyActiveSec = LinkedHashMap<Long, Double>()
    private var lastFlushUptimeMs = 0L
    private var dirty = false

    private var continuousActiveSec = 0.0
    private var lastActiveUptimeMs = 0L
    private var nextBreakThresholdMin = 0

    private data class LoadedState(
        val doses: Map<Long, Double>,
        val activeSecs: Map<Long, Double>,
        val notif80Day: Long,
        val notif100Day: Long,
    )

    private data class FlushSnapshot(
        val generation: Long,
        val day: Long,
        val doses: Map<Long, Double>,
        val activeSecs: Map<Long, Double>,
        val notif80Day: Long,
        val notif100Day: Long,
    )

    fun readConfig(context: Context): Config {
        val sp = context.getSharedPreferences(Constants.PREF_EAR_SAFETY, Context.MODE_PRIVATE)
        return Config(
            enabled = sp.getBoolean(context.getString(R.string.key_earsafety_enable), false),
            mode = (sp.getString(context.getString(R.string.key_earsafety_mode), "1") ?: "1").toIntOrNull() ?: MODE_NUDGE,
            ceilingDba = sp.getFloat(context.getString(R.string.key_earsafety_ceiling_dba), 82f),
            spikeGuard = sp.getBoolean(context.getString(R.string.key_earsafety_spike_guard), true),
            maxSplDb = sp.getFloat(context.getString(R.string.key_earsafety_max_spl), 100f),
            showHud = sp.getBoolean(context.getString(R.string.key_earsafety_show_hud), true),
            breakMinutes = (sp.getString(context.getString(R.string.key_earsafety_break_minutes), "0") ?: "0").toIntOrNull() ?: 0,
            skipSpeaker = sp.getBoolean(context.getString(R.string.key_earsafety_skip_speaker), true),
        )
    }

    private fun epochDayNow(): Long = LocalDate.now().toEpochDay()

    private fun readPersistedState(context: Context, today: Long): LoadedState = synchronized(spLock) {
        val sp = context.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
        val doses = HashMap<Long, Double>()
        val secs = HashMap<Long, Double>()
        val minDay = today - 6L
        for ((k, v) in sp.all) {
            if (k.startsWith(KEY_DAY_DOSE_PREFIX)) {
                val day = k.removePrefix(KEY_DAY_DOSE_PREFIX).toLongOrNull() ?: continue
                val d = (v as? Float)?.toDouble() ?: continue
                if (day >= minDay) doses[day] = d
            } else if (k.startsWith(KEY_DAY_SEC_PREFIX)) {
                val day = k.removePrefix(KEY_DAY_SEC_PREFIX).toLongOrNull() ?: continue
                val s = (v as? Float)?.toDouble() ?: continue
                if (day >= minDay) secs[day] = s
            }
        }
        LoadedState(
            doses = doses,
            activeSecs = secs,
            notif80Day = sp.getLong(KEY_NOTIF_80_DAY, -1L),
            notif100Day = sp.getLong(KEY_NOTIF_100_DAY, -1L),
        )
    }

    private fun mergeLoadedStateLocked(today: Long, state: LoadedState, gen: Long) {
        if (loaded || gen != resetGeneration) return
        val minDay = today - 6L
        for ((day, d) in state.doses) {
            if (day >= minDay) dailyDose[day] = d + (dailyDose[day] ?: 0.0)
        }
        for ((day, s) in state.activeSecs) {
            if (day >= minDay) dailyActiveSec[day] = s + (dailyActiveSec[day] ?: 0.0)
        }
        if (pendingNotif80Day < 0L) notif80Day = state.notif80Day
        if (pendingNotif100Day < 0L) notif100Day = state.notif100Day
        loaded = true
        loadingScheduled = false
        currentDay = today
        pruneOldDaysLocked(today)
    }

    private fun ensureLoaded(context: Context): DoseSnapshot {
        val today = epochDayNow()
        val gen: Long
        synchronized(lock) {
            if (loaded) {
                if (currentDay != today) {
                    currentDay = today
                    pruneOldDaysLocked(today)
                }
                return buildSnapshotLocked(today)
            }
            gen = resetGeneration
        }

        val state = readPersistedState(context.applicationContext ?: context, today)
        return synchronized(lock) {
            val nowToday = epochDayNow()
            mergeLoadedStateLocked(nowToday, state, gen)
            if (currentDay != nowToday) {
                currentDay = nowToday
                pruneOldDaysLocked(nowToday)
            }
            buildSnapshotLocked(currentDay)
        }
    }

    private fun scheduleAsyncLoadLocked(appCtx: Context, today: Long) {
        if (loadingScheduled) return
        loadingScheduled = true
        val gen = resetGeneration
        bgExecutor.execute {
            try {
                val state = readPersistedState(appCtx, today)
                synchronized(lock) {
                    val nowToday = epochDayNow()
                    mergeLoadedStateLocked(nowToday, state, gen)
                    loadingScheduled = false
                }
            } catch (_: Exception) {
                synchronized(lock) { loadingScheduled = false }
            }
        }
    }

    private fun pruneOldDaysLocked(today: Long) {
        val minDay = today - 6L
        dailyDose.entries.removeAll { it.key < minDay }
        dailyActiveSec.entries.removeAll { it.key < minDay }
    }

    /** Records an active headphone audio slice of [dtSec] seconds at post-guard [estDba]. */
    fun recordActiveSlice(context: Context, dtSec: Double, estDba: Float, config: Config): DoseSnapshot {
        val appCtx = context.applicationContext ?: context
        if (!config.enabled || dtSec <= 0.0 || dtSec > 10.0) {
            return synchronized(lock) {
                val today = epochDayNow()
                if (!loaded) scheduleAsyncLoadLocked(appCtx, today)
                if (currentDay != today) {
                    currentDay = today
                    pruneOldDaysLocked(today)
                }
                buildSnapshotLocked(today)
            }
        }
        val nowMs = SystemClock.uptimeMillis()
        val today = epochDayNow()
        var notify80 = false
        var notify100 = false
        var notifyBreakMin = 0
        var shouldScheduleFlush = false
        val snapshot: DoseSnapshot

        synchronized(lock) {
            if (!loaded) {
                scheduleAsyncLoadLocked(appCtx, today)
            }
            if (currentDay != today) {
                currentDay = today
                pruneOldDaysLocked(today)
            }

            if (lastActiveUptimeMs > 0L && (nowMs - lastActiveUptimeMs) >= BREAK_SILENCE_RESET_MS) {
                continuousActiveSec = 0.0
                nextBreakThresholdMin = config.breakMinutes
            }
            lastActiveUptimeMs = nowMs

            if (estDba >= 30f) {
                dailyActiveSec[today] = (dailyActiveSec[today] ?: 0.0) + dtSec
                continuousActiveSec += dtSec
                if (estDba >= MIN_DOSE_DBA) {
                    val deltaFraction = (dtSec / WEEKLY_REF_SECONDS) * 10.0.pow((estDba.toDouble() - 80.0) / 10.0)
                    dailyDose[today] = (dailyDose[today] ?: 0.0) + deltaFraction
                }
                dirty = true
            }

            snapshot = buildSnapshotLocked(today)

            var notifFlagChanged = false
            if (loaded && config.mode >= MODE_NUDGE) {
                if (snapshot.weeklyDosePercent >= 100f && notif100Day != today) {
                    notif100Day = today
                    pendingNotif100Day = today
                    dirty = true
                    notifFlagChanged = true
                    notify100 = true
                } else if (snapshot.weeklyDosePercent >= 80f && notif80Day != today) {
                    notif80Day = today
                    pendingNotif80Day = today
                    dirty = true
                    notifFlagChanged = true
                    notify80 = true
                }
            }

            if (config.breakMinutes > 0) {
                if (nextBreakThresholdMin <= 0) {
                    nextBreakThresholdMin = config.breakMinutes
                }
                if (snapshot.continuousMinutes >= nextBreakThresholdMin) {
                    notifyBreakMin = snapshot.continuousMinutes
                    nextBreakThresholdMin += config.breakMinutes
                }
            } else {
                nextBreakThresholdMin = 0
            }

            if (loaded && dirty && !flushScheduled &&
                (notifFlagChanged || (nowMs - lastFlushUptimeMs) >= FLUSH_INTERVAL_MS)
            ) {
                flushScheduled = true
                lastFlushUptimeMs = nowMs
                shouldScheduleFlush = true
            }
        }

        if (shouldScheduleFlush) {
            bgExecutor.execute { flushFromBackground(appCtx) }
        }

        if (notify100 || notify80 || notifyBreakMin > 0) {
            val weeklyPctInt = snapshot.weeklyDosePercent.toInt()
            bgExecutor.execute {
                if (notify100) {
                    pushGentleNotification(
                        appCtx,
                        Notifications.ID_EAR_SAFETY_DOSE,
                        appCtx.getString(R.string.earsafety_notif_100_title),
                        appCtx.getString(R.string.earsafety_notif_100_body, weeklyPctInt),
                    )
                } else if (notify80) {
                    pushGentleNotification(
                        appCtx,
                        Notifications.ID_EAR_SAFETY_DOSE,
                        appCtx.getString(R.string.earsafety_notif_80_title),
                        appCtx.getString(R.string.earsafety_notif_80_body, weeklyPctInt),
                    )
                }
                if (notifyBreakMin > 0) {
                    pushGentleNotification(
                        appCtx,
                        Notifications.ID_EAR_SAFETY_BREAK,
                        appCtx.getString(R.string.earsafety_notif_break_title),
                        appCtx.getString(R.string.earsafety_notif_break_body, notifyBreakMin),
                    )
                }
            }
        }

        return snapshot
    }

    private fun takeFlushSnapshotLocked(nowMs: Long): FlushSnapshot {
        val snap = FlushSnapshot(
            generation = resetGeneration,
            day = currentDay,
            doses = HashMap(dailyDose),
            activeSecs = HashMap(dailyActiveSec),
            notif80Day = pendingNotif80Day,
            notif100Day = pendingNotif100Day,
        )
        pendingNotif80Day = -1L
        pendingNotif100Day = -1L
        lastFlushUptimeMs = nowMs
        dirty = false
        return snap
    }

    private fun flushFromBackground(appCtx: Context) {
        val snap = synchronized(lock) {
            flushScheduled = false
            if (!loaded || !dirty) return
            takeFlushSnapshotLocked(SystemClock.uptimeMillis())
        }
        writeFlushSnapshot(appCtx, snap)
    }

    fun flushNow(context: Context) {
        val appCtx = context.applicationContext ?: context
        val snap = synchronized(lock) {
            if (!loaded || !dirty) return
            takeFlushSnapshotLocked(SystemClock.uptimeMillis())
        }
        writeFlushSnapshot(appCtx, snap)
    }

    private fun writeFlushSnapshot(context: Context, snap: FlushSnapshot) = synchronized(spLock) {
        synchronized(lock) {
            if (snap.generation != resetGeneration) return
        }
        val sp = context.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
        val editor = sp.edit()
        val minDay = snap.day - 6L
        for (k in sp.all.keys) {
            if (k.startsWith(KEY_DAY_DOSE_PREFIX)) {
                val d = k.removePrefix(KEY_DAY_DOSE_PREFIX).toLongOrNull()
                if (d != null && d < minDay) editor.remove(k)
            } else if (k.startsWith(KEY_DAY_SEC_PREFIX)) {
                val d = k.removePrefix(KEY_DAY_SEC_PREFIX).toLongOrNull()
                if (d != null && d < minDay) editor.remove(k)
            }
        }
        for ((day, dose) in snap.doses) {
            editor.putFloat("$KEY_DAY_DOSE_PREFIX$day", dose.toFloat())
        }
        for ((day, sec) in snap.activeSecs) {
            editor.putFloat("$KEY_DAY_SEC_PREFIX$day", sec.toFloat())
        }
        if (snap.notif80Day >= 0L) {
            editor.putLong(KEY_NOTIF_80_DAY, snap.notif80Day)
        }
        if (snap.notif100Day >= 0L) {
            editor.putLong(KEY_NOTIF_100_DAY, snap.notif100Day)
        }
        editor.apply()
    }

    fun getSnapshot(context: Context): DoseSnapshot = ensureLoaded(context)

    private fun buildSnapshotLocked(today: Long): DoseSnapshot {
        val todayPct = ((dailyDose[today] ?: 0.0) * 100.0).toFloat()
        var weekSum = 0.0
        for ((day, dose) in dailyDose) {
            if (day >= today - 6L) weekSum += dose
        }
        val weekPct = (weekSum * 100.0).toFloat()
        val todayMin = ((dailyActiveSec[today] ?: 0.0) / 60.0).toInt()
        val contMin = (continuousActiveSec / 60.0).toInt()
        return DoseSnapshot(todayPct, weekPct, todayMin, contMin)
    }

    fun resetHistory(context: Context) {
        val appCtx = context.applicationContext ?: context
        synchronized(lock) {
            resetGeneration++
            dailyDose.clear()
            dailyActiveSec.clear()
            notif80Day = -1L
            notif100Day = -1L
            pendingNotif80Day = -1L
            pendingNotif100Day = -1L
            continuousActiveSec = 0.0
            lastActiveUptimeMs = 0L
            nextBreakThresholdMin = 0
            dirty = false
            flushScheduled = false
            loaded = true
            loadingScheduled = false
            currentDay = epochDayNow()
        }
        synchronized(spLock) {
            val sp = appCtx.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
            val editor = sp.edit()
            for (k in sp.all.keys) {
                if (k.startsWith(KEY_DAY_DOSE_PREFIX) ||
                    k.startsWith(KEY_DAY_SEC_PREFIX) ||
                    k == KEY_NOTIF_80_DAY ||
                    k == KEY_NOTIF_100_DAY
                ) {
                    editor.remove(k)
                }
            }
            editor.apply()
        }
    }

    /** Per-headphone max SPL memory keyed by normalized device name. */
    private fun normalizeDeviceKey(deviceName: String?): String? {
        val clean = deviceName?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("[^a-z0-9]+"), "_")?.trim('_')
        return clean?.takeIf { it.isNotEmpty() }
    }

    fun saveDeviceMaxSpl(context: Context, deviceName: String?, maxSplDb: Float) {
        val key = normalizeDeviceKey(deviceName) ?: return
        val sp = context.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
        sp.edit().putFloat("$KEY_DEVICE_SPL_PREFIX$key", maxSplDb.coerceIn(85f, 120f)).apply()
    }

    fun loadDeviceMaxSpl(context: Context, deviceName: String?): Float? {
        val key = normalizeDeviceKey(deviceName) ?: return null
        val sp = context.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
        val fullKey = "$KEY_DEVICE_SPL_PREFIX$key"
        return if (sp.contains(fullKey)) sp.getFloat(fullKey, 100f) else null
    }

    @SuppressLint("MissingPermission")
    private fun pushGentleNotification(context: Context, id: Int, title: String, body: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, Notifications.CHANNEL_EAR_SAFETY)
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id, notif)
        } catch (_: Exception) {
        }
    }
}

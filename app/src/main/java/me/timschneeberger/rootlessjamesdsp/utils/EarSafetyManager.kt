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
import java.util.Locale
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
    private var loaded = false
    private var currentDay: Long = -1L
    private val dailyDose = LinkedHashMap<Long, Double>()
    private val dailyActiveSec = LinkedHashMap<Long, Double>()
    private var lastFlushUptimeMs = 0L
    private var dirty = false

    private var continuousActiveSec = 0.0
    private var lastActiveUptimeMs = 0L
    private var nextBreakThresholdMin = 0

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

    private fun epochDayNow(): Long = System.currentTimeMillis() / 86_400_000L

    private fun ensureLoadedLocked(context: Context) {
        val today = epochDayNow()
        if (loaded && currentDay == today) return

        val sp = context.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
        if (!loaded) {
            dailyDose.clear()
            dailyActiveSec.clear()
            for ((k, v) in sp.all) {
                if (k.startsWith(KEY_DAY_DOSE_PREFIX)) {
                    val day = k.removePrefix(KEY_DAY_DOSE_PREFIX).toLongOrNull() ?: continue
                    val d = (v as? Float)?.toDouble() ?: continue
                    if (day >= today - 6L) dailyDose[day] = d
                } else if (k.startsWith(KEY_DAY_SEC_PREFIX)) {
                    val day = k.removePrefix(KEY_DAY_SEC_PREFIX).toLongOrNull() ?: continue
                    val s = (v as? Float)?.toDouble() ?: continue
                    if (day >= today - 6L) dailyActiveSec[day] = s
                }
            }
            loaded = true
        }
        currentDay = today
        pruneOldDaysLocked(today)
    }

    private fun pruneOldDaysLocked(today: Long) {
        val minDay = today - 6L
        dailyDose.entries.removeAll { it.key < minDay }
        dailyActiveSec.entries.removeAll { it.key < minDay }
    }

    /** Records an active headphone audio slice of [dtSec] seconds at post-guard [estDba]. */
    fun recordActiveSlice(context: Context, dtSec: Double, estDba: Float, config: Config): DoseSnapshot {
        if (!config.enabled || dtSec <= 0.0 || dtSec > 10.0) {
            return getSnapshot(context)
        }
        val nowMs = SystemClock.uptimeMillis()
        var notify80 = false
        var notify100 = false
        var notifyBreakMin = 0
        val snapshot: DoseSnapshot

        synchronized(lock) {
            ensureLoadedLocked(context)
            val today = currentDay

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

            if (dirty && (nowMs - lastFlushUptimeMs) >= FLUSH_INTERVAL_MS) {
                flushLocked(context, nowMs)
            }

            if (config.mode >= MODE_NUDGE) {
                val sp = context.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
                if (snapshot.weeklyDosePercent >= 100f && sp.getLong(KEY_NOTIF_100_DAY, -1L) != today) {
                    sp.edit().putLong(KEY_NOTIF_100_DAY, today).apply()
                    notify100 = true
                } else if (snapshot.weeklyDosePercent >= 80f && sp.getLong(KEY_NOTIF_80_DAY, -1L) != today) {
                    sp.edit().putLong(KEY_NOTIF_80_DAY, today).apply()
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
        }

        if (notify100) {
            pushGentleNotification(
                context,
                Notifications.ID_EAR_SAFETY_DOSE,
                context.getString(R.string.earsafety_notif_100_title),
                context.getString(R.string.earsafety_notif_100_body, snapshot.weeklyDosePercent.toInt()),
            )
        } else if (notify80) {
            pushGentleNotification(
                context,
                Notifications.ID_EAR_SAFETY_DOSE,
                context.getString(R.string.earsafety_notif_80_title),
                context.getString(R.string.earsafety_notif_80_body, snapshot.weeklyDosePercent.toInt()),
            )
        }
        if (notifyBreakMin > 0) {
            pushGentleNotification(
                context,
                Notifications.ID_EAR_SAFETY_BREAK,
                context.getString(R.string.earsafety_notif_break_title),
                context.getString(R.string.earsafety_notif_break_body, notifyBreakMin),
            )
        }

        return snapshot
    }

    fun flushNow(context: Context) {
        synchronized(lock) {
            if (!dirty) return
            flushLocked(context, SystemClock.uptimeMillis())
        }
    }

    private fun flushLocked(context: Context, nowMs: Long) {
        val sp = context.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
        val editor = sp.edit()
        val minDay = currentDay - 6L
        for (k in sp.all.keys) {
            if (k.startsWith(KEY_DAY_DOSE_PREFIX)) {
                val d = k.removePrefix(KEY_DAY_DOSE_PREFIX).toLongOrNull()
                if (d != null && d < minDay) editor.remove(k)
            } else if (k.startsWith(KEY_DAY_SEC_PREFIX)) {
                val d = k.removePrefix(KEY_DAY_SEC_PREFIX).toLongOrNull()
                if (d != null && d < minDay) editor.remove(k)
            }
        }
        for ((day, dose) in dailyDose) {
            editor.putFloat("$KEY_DAY_DOSE_PREFIX$day", dose.toFloat())
        }
        for ((day, sec) in dailyActiveSec) {
            editor.putFloat("$KEY_DAY_SEC_PREFIX$day", sec.toFloat())
        }
        editor.apply()
        lastFlushUptimeMs = nowMs
        dirty = false
    }

    fun getSnapshot(context: Context): DoseSnapshot = synchronized(lock) {
        ensureLoadedLocked(context)
        buildSnapshotLocked(currentDay)
    }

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
        synchronized(lock) {
            dailyDose.clear()
            dailyActiveSec.clear()
            continuousActiveSec = 0.0
            lastActiveUptimeMs = 0L
            nextBreakThresholdMin = 0
            dirty = false
            val sp = context.getSharedPreferences(PREF_DOSE_STORE, Context.MODE_PRIVATE)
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

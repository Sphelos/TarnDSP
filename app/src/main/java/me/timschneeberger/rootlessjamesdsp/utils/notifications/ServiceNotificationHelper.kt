package me.timschneeberger.rootlessjamesdsp.utils.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.graphics.drawable.IconCompat
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.AppCompatibilityActivity
import me.timschneeberger.rootlessjamesdsp.activity.EngineLauncherActivity
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppName
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppNameFromUid
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject


object ServiceNotificationHelper: KoinComponent {
    private val preferences: Preferences.App by inject()

    fun pushPermissionPromptNotification(context: Context) {
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STARTUP)
            .setContentTitle(context.getString(R.string.notification_request_permission_title))
            .setContentText(context.getString(R.string.notification_request_permission))
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, EngineLauncherActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_STARTUP, it)
            }
    }

    fun pushServiceNotification(context: Context, sessions: Array<IEffectSession>) {
        context.getSystemService<NotificationManager>()
            ?.notify(Notifications.ID_SERVICE_STATUS, createServiceNotification(context, sessions))
    }

    fun pushServiceNotificationLegacy(context: Context) {
        context.getSystemService<NotificationManager>()
            ?.notify(Notifications.ID_SERVICE_STATUS, createServiceNotificationLegacy(context))
    }

    fun createServiceNotificationLegacy(context: Context): Notification {
        return createServiceNotification(
            context,
            context.getString(
                if(preferences.get<Boolean>(R.string.key_powered_on)) R.string.notification_processing_title
                else R.string.notification_processing_disabled_title
            ),
            context.getString(R.string.notification_processing_legacy)
        )
    }

    fun createServiceNotification(context: Context, sessions: Array<IEffectSession>): Notification {
        val apps = sessions.distinct().joinToString(", ") {
            // Rootless uses UIDs primarily internally, while Root has a guaranteed package name
            if(isRootless()) {
                context.getAppNameFromUid(it.uid)
                    ?: it.packageName
            }
            else {
                context.getAppName(it.packageName)
                    ?: context.getAppNameFromUid(it.uid)
                    ?: it.packageName as CharSequence
            }
        }

        // Rootless: check live bypass state for instant A/B feedback
        val bypassed = isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && RootlessAudioProcessorService.liveBypassed
        val enabled = (isRootless() && !bypassed) || (!isRootless() && preferences.get<Boolean>(R.string.key_powered_on))

        return createServiceNotification(context,
            context.getString(
                when {
                    bypassed -> R.string.notification_bypassed_title
                    enabled -> R.string.notification_processing_title
                    else -> R.string.notification_processing_disabled_title
                }
            ), when {
                sessions.isNotEmpty() -> context.getString(R.string.notification_processing, apps)
                else -> context.getString(R.string.notification_idle)
            })
    }

    private fun createServiceNotification(
        context: Context,
        title: String,
        message: String
    ) = NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STATUS)
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setContentTitle(title)
        .setContentText(message)
        .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
        .setContentIntent(
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_CLEAR_TASK
                                or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                or Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .setOngoing(true)
        .apply {
            if(isRootless()) {
                addAction(createBypassAction(context))
                addAction(createStopAction(context))
            }
        }
        .build()

    fun pushSessionLossNotification(context: Context, mediaProjectionStartIntent: Intent?) =
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_SESSION_LOSS)
            .setContentTitle(context.getString(R.string.session_control_loss_notification_title))
            .setContentText(context.getString(R.string.session_control_loss_notification))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .addAction(createRetryAction(context, mediaProjectionStartIntent))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK
                                or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                or Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_SESSION_LOSS, it)
            }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun pushAppIssueNotification(context: Context, projectionIntent: Intent?, appUid: Int) {
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_APP_COMPAT)
            .setContentTitle(context.getString(R.string.session_app_compat_notification_title))
            .setContentText(context.getString(R.string.session_app_compat_notification))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .addAction(createAppTroubleshootAction(context, projectionIntent, appUid))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    createAppTroubleshootIntent(context, projectionIntent, appUid, false),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_APPCOMPAT, it)
            }
    }

    private fun createAction(
        context: Context,
        @StringRes textRes: Int,
        @DrawableRes iconRes: Int,
        intent: Intent,
        requestCode: Int = 0,
        isActivity: Boolean = false
    ): NotificationCompat.Action {
        val pendingIntent = if (isActivity) {
            PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        return NotificationCompat.Action(
            IconCompat.createWithResource(context, iconRes),
            context.getString(textRes),
            pendingIntent
        )
    }

    private fun createBypassAction(context: Context): NotificationCompat.Action {
        val bypassed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && RootlessAudioProcessorService.liveBypassed
        return createAction(
            context,
            if (bypassed) R.string.action_resume_dsp else R.string.action_bypass,
            R.drawable.ic_tune_vertical_variant_24dp,
            if (SdkCheck.isQ && isRootless()) {
                Intent(context, RootlessAudioProcessorService::class.java).apply {
                    action = RootlessAudioProcessorService.ACTION_TOGGLE_BYPASS
                }
            } else throw IllegalStateException(),
            requestCode = 101
        )
    }

    private fun createStopAction(context: Context) =
        createAction(
            context,
            R.string.action_stop,
            R.drawable.ic_close_24dp,
            if (SdkCheck.isQ && isRootless()) {
                with(Intent(context, RootlessAudioProcessorService::class.java)) {
                    action = RootlessAudioProcessorService.ACTION_STOP
                    this
                }
            }
            else throw IllegalStateException(),
            requestCode = 102
        )

    private fun createRetryAction(context: Context, mediaProjectionStartIntent: Intent?) =
        mediaProjectionStartIntent?.let {
            createAction(
                context,
                R.string.action_retry,
                R.drawable.ic_baseline_refresh_24dp,
                createStartIntent(context, it),
                requestCode = 103
            )
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createAppTroubleshootAction(context: Context, projectionIntent: Intent?, uid: Int) =
        projectionIntent?.let {
            createAction(
                context,
                R.string.action_fix,
                R.drawable.ic_twotone_chevron_right_24dp,
                createAppTroubleshootIntent(context, it, uid, directLaunch = false),
                requestCode = 104,
                isActivity = true
            )
        }


    @RequiresApi(Build.VERSION_CODES.Q)
    fun createAppTroubleshootIntent(
        ctx: Context,
        mediaProjectionData: Intent?,
        appUid: Int,
        directLaunch: Boolean
    ): Intent {
        return Intent(ctx, AppCompatibilityActivity::class.java).apply {
            action = RootlessAudioProcessorService.ACTION_START
            putExtra(RootlessAudioProcessorService.EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
            putExtra(RootlessAudioProcessorService.EXTRA_APP_UID, appUid)
            putExtra(RootlessAudioProcessorService.EXTRA_APP_COMPAT_INTERNAL_CALL, directLaunch)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK
                    or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }


    fun createStopIntent(ctx: Context) =
        if (SdkCheck.isQ && isRootless()) {
            with(Intent(ctx, RootlessAudioProcessorService::class.java)) {
                action = RootlessAudioProcessorService.ACTION_STOP
                this
            }
        }
        else throw IllegalStateException()

    fun createStartIntent(ctx: Context, mediaProjectionData: Intent? = null) =
        if (SdkCheck.isQ && isRootless()) {
            with(Intent(ctx, RootlessAudioProcessorService::class.java)) {
                action = RootlessAudioProcessorService.ACTION_START
                putExtra(RootlessAudioProcessorService.EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
                this
            }
        }
        else throw IllegalStateException()
}
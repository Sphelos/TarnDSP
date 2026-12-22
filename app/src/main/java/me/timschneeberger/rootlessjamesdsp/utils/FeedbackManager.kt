package me.timschneeberger.rootlessjamesdsp.utils

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.lang.ref.WeakReference
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** Opt-in user feedback sender with the same privacy protections as crash reporting. */
object FeedbackManager {
    private const val MAX_MESSAGE_CHARS = 2_000
    private const val MAX_BODY_BYTES = 24 * 1024
    private const val CLIENT_HEADER_VALUE = "tarndsp-v1"
    private const val POW_ZERO_BYTES = 2
    private const val FALLBACK_ENDPOINT = "https://tarndsp-crash.sphelos.workers.dev/v1/feedback"

    private val categories by lazy {
        listOf(
            R.string.feedback_category_idea,
            R.string.feedback_category_bug,
            R.string.feedback_category_general,
        )
    }

    private val emailRegex = Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}")
    private val btMacRegex = Regex("\\b(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\\b")
    private val ipv6Regex = Regex("(?<![A-Za-z0-9_:])(?:(?:(?:[0-9A-Fa-f]{1,4}:){1,4}:|::(?:[fF]{4}(?::0{1,4})?:)?)(?:\\d{1,3}\\.){3}\\d{1,3}|(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,5}(?::[0-9A-Fa-f]{1,4}){1,2}|(?:[0-9A-Fa-f]{1,4}:){1,4}(?::[0-9A-Fa-f]{1,4}){1,3}|(?:[0-9A-Fa-f]{1,4}:){1,3}(?::[0-9A-Fa-f]{1,4}){1,4}|(?:[0-9A-Fa-f]{1,4}:){1,2}(?::[0-9A-Fa-f]{1,4}){1,5}|[0-9A-Fa-f]{1,4}:(?::[0-9A-Fa-f]{1,4}){1,6}|:(?::[0-9A-Fa-f]{1,4}){1,7}|(?:[0-9A-Fa-f]{1,4}:){1,7}:)(?![A-Za-z0-9_:])")
    private val ipv4Regex = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")
    private val pathRegex = Regex("/(?:home|Users|storage/emulated/\\d+|sdcard|data/(?:user/\\d+|data))/[^\\s:,)\\\"']+")
    private val secretRegex = Regex("(?i)\\b(?:bearer|token|secret|apikey|api_key|password)\\s*[:=]\\s*[^\\s,;\\\"']+")
    private val bearerRegex = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._\\-~+/]+=*")
    private val tokenRegex = Regex("\\b(?:gh[po]|github_pat)_[A-Za-z0-9_]+\\b")

    fun showFeedbackDialog(activity: Activity) {
        val density = activity.resources.displayMetrics.density
        val horizontalPadding = (24 * density).toInt()
        val gap = (10 * density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontalPadding, (8 * density).toInt(), horizontalPadding, 0)
        }

        val categoryLabel = TextView(activity).apply {
            text = activity.getString(R.string.feedback_category_label)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
        }
        content.addView(categoryLabel)

        val categorySpinner = Spinner(activity).apply {
            adapter = ArrayAdapter(
                activity,
                android.R.layout.simple_spinner_dropdown_item,
                categories.map { categoryRes -> activity.getString(categoryRes) },
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (4 * density).toInt(); bottomMargin = gap }
        }
        content.addView(categorySpinner)

        val messageInput = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(false)
            minLines = 5
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            filters = arrayOf(InputFilter.LengthFilter(MAX_MESSAGE_CHARS))
        }
        val messageLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.feedback_message_hint)
            addView(messageInput, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = gap }
        }
        content.addView(messageLayout)

        val includeDevice = MaterialCheckBox(activity).apply {
            text = activity.getString(R.string.feedback_include_device)
            isChecked = false
        }
        content.addView(includeDevice)

        val deviceHint = TextView(activity).apply {
            text = activity.getString(R.string.feedback_include_device_summary)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            alpha = 0.78f
            setPadding((32 * density).toInt(), 0, 0, (4 * density).toInt())
        }
        content.addView(deviceHint)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.feedback_dialog_title)
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.feedback_preview, null)
            .setPositiveButton(R.string.feedback_send, null)
            .create()

        val cancelled = AtomicBoolean(false)
        dialog.setOnDismissListener { cancelled.set(true) }

        dialog.setOnShowListener {
            dialog.getButton(android.app.Dialog.BUTTON_NEUTRAL).setOnClickListener {
                val payload = makePayload(
                    context = activity,
                    category = selectedCategory(activity, categorySpinner),
                    message = messageInput.text?.toString().orEmpty(),
                    includeDevice = includeDevice.isChecked,
                ).toString(2)
                showPreviewDialog(activity, payload)
            }

            val sendButton = dialog.getButton(android.app.Dialog.BUTTON_POSITIVE)
            sendButton.setOnClickListener {
                val message = messageInput.text?.toString()?.trim().orEmpty()
                if (scrub(message, MAX_MESSAGE_CHARS).length < 5) {
                    Toast.makeText(activity, R.string.feedback_message_too_short, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val payload = makePayload(
                    context = activity,
                    category = selectedCategory(activity, categorySpinner),
                    message = message,
                    includeDevice = includeDevice.isChecked,
                ).toString(2)
                val body = payload.toByteArray(Charsets.UTF_8)
                if (body.size > MAX_BODY_BYTES) {
                    Toast.makeText(activity, R.string.feedback_send_failed, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                val targetEndpoint = endpoint()
                val activityRef = WeakReference(activity)
                val dialogRef = WeakReference(dialog)
                val buttonRef = WeakReference(sendButton)
                val mainHandler = Handler(Looper.getMainLooper())

                cancelled.set(false)
                sendButton.isEnabled = false
                sendButton.text = activity.getString(R.string.feedback_sending)
                Thread({
                    val status = uploadFeedback(targetEndpoint, body)
                    mainHandler.post {
                        if (cancelled.get()) return@post
                        val act = activityRef.get() ?: return@post
                        val dlg = dialogRef.get() ?: return@post
                        val btn = buttonRef.get() ?: return@post
                        if (act.isFinishing || act.isDestroyed || !dlg.isShowing) return@post
                        if (status == 202) {
                            dlg.dismiss()
                            Toast.makeText(act, R.string.feedback_sent, Toast.LENGTH_LONG).show()
                        } else {
                            btn.isEnabled = true
                            btn.text = act.getString(R.string.feedback_send)
                            val messageRes = when {
                                status < 0 -> R.string.feedback_send_offline
                                status == 429 -> R.string.feedback_send_rate_limited
                                status == 404 || status == 405 || status == 410 -> R.string.feedback_send_not_ready
                                else -> R.string.feedback_send_failed
                            }
                            Toast.makeText(act, messageRes, Toast.LENGTH_LONG).show()
                        }
                    }
                }, "TarnDSP-Feedback").apply {
                    priority = Thread.MIN_PRIORITY
                    isDaemon = true
                    start()
                }
            }
        }
        dialog.show()
    }

    private val wireCategories = listOf(
        "Idea / Suggestion",
        "Bug / Glitch",
        "General feedback",
    )

    private fun selectedCategory(@Suppress("UNUSED_PARAMETER") context: Context, spinner: Spinner): String =
        wireCategories[spinner.selectedItemPosition.coerceIn(wireCategories.indices)]

    private fun showPreviewDialog(activity: Activity, payload: String) {
        val density = activity.resources.displayMetrics.density
        val text = TextView(activity).apply {
            this.text = payload
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding((20 * density).toInt(), (12 * density).toInt(), (20 * density).toInt(), (12 * density).toInt())
            gravity = Gravity.START
        }
        val scroll = ScrollView(activity).apply {
            addView(text)
            isFillViewport = true
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.feedback_preview_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun endpoint(): String {
        val crashEndpoint = BuildConfig.CRASH_REPORT_URL.trim().trimEnd('/')
        if (crashEndpoint.startsWith("https://") && crashEndpoint.endsWith("/v1/crash")) {
            return crashEndpoint.removeSuffix("/v1/crash") + "/v1/feedback"
        }
        return FALLBACK_ENDPOINT
    }

    private fun makePayload(
        context: Context,
        category: String,
        message: String,
        includeDevice: Boolean,
    ): JSONObject {
        val payload = JSONObject()
            .put("schemaVersion", 1)
            .put("appVersion", scrub(BuildConfig.VERSION_NAME, 24))
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("category", scrub(category, 40))
            .put("message", scrub(message, MAX_MESSAGE_CHARS))

        if (includeDevice) {
            val prefsApp = Preferences(context.applicationContext).App()
            val submixEnabled = prefsApp.get<Boolean>(R.string.key_shizuku_submix_mode)
            val device = JSONObject()
                .put("androidSdk", Build.VERSION.SDK_INT)
                .put("androidRelease", scrub(Build.VERSION.RELEASE ?: "unknown", 24))
                .put("model", scrub(Build.MODEL ?: "unknown", 40))
                .put("captureMode", if (submixEnabled) "shizuku_submix" else "media_projection")
                .put("activeModules", collectActiveModules(context))
            payload.put("deviceInfo", device)
        }
        return payload
    }

    private fun collectActiveModules(context: Context): JSONArray {
        val checks = listOf(
            ModuleCheck(Constants.PREF_BASS, R.string.key_bass_enable, "bass"),
            ModuleCheck(Constants.PREF_BASS, R.string.key_bass_virtual_enable, "virtual_bass"),
            ModuleCheck(Constants.PREF_COMPANDER, R.string.key_compander_enable, "compander"),
            ModuleCheck(Constants.PREF_EQ, R.string.key_eq_enable, "eq"),
            ModuleCheck(Constants.PREF_GEQ, R.string.key_geq_enable, "geq"),
            ModuleCheck(Constants.PREF_PEQ, R.string.key_peq_enable, "peq"),
            ModuleCheck(Constants.PREF_PEQ, R.string.key_hearing_match_enable, "hearing_match"),
            ModuleCheck(Constants.PREF_CONVOLVER, R.string.key_convolver_enable, "convolver"),
            ModuleCheck(Constants.PREF_DDC, R.string.key_ddc_enable, "ddc"),
            ModuleCheck(Constants.PREF_LIVEPROG, R.string.key_liveprog_enable, "liveprog"),
            ModuleCheck(Constants.PREF_CROSSFEED, R.string.key_crossfeed_enable, "crossfeed"),
            ModuleCheck(Constants.PREF_STEREOWIDE, R.string.key_stereowide_enable, "soundstage"),
            ModuleCheck(Constants.PREF_REVERB, R.string.key_reverb_enable, "reverb"),
            ModuleCheck(Constants.PREF_TUBE, R.string.key_tube_enable, "tube"),
            ModuleCheck(Constants.PREF_LOUDNESS, R.string.key_loudness_enable, "loudness"),
            ModuleCheck(Constants.PREF_EAR_SAFETY, R.string.key_earsafety_enable, "ear_safety"),
        )
        val active = JSONArray()
        checks.forEach { check ->
            runCatching {
                val store = context.getSharedPreferences(check.namespace, Context.MODE_PRIVATE)
                if (store.getBoolean(context.getString(check.keyRes), false)) active.put(check.label)
            }
        }
        return active
    }

    private fun scrub(raw: String, maxLen: Int): String {
        var value = raw.replace('\u0000', ' ').take(maxLen)
        value = emailRegex.replace(value, "<redacted-email>")
        value = btMacRegex.replace(value, "<redacted-mac>")
        value = ipv6Regex.replace(value, "<redacted-ip>")
        value = ipv4Regex.replace(value, "<redacted-ip>")
        value = pathRegex.replace(value, "<redacted-path>")
        value = secretRegex.replace(value, "<redacted-secret>")
        value = bearerRegex.replace(value, "<redacted-secret>")
        value = tokenRegex.replace(value, "<redacted-token>")
        return value.trim()
    }

    private fun uploadFeedback(endpoint: String, body: ByteArray): Int {
        if (!endpoint.startsWith("https://")) return -1
        val bodyShaHex = sha256(body).joinToString("") { "%02x".format(it) }
        val timestamp = System.currentTimeMillis() / 1000L
        val nonce = solvePow(bodyShaHex, timestamp)
        var connection: HttpsURLConnection? = null
        return try {
            val activeConnection = (URL(endpoint).openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 10_000
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-TarnDSP-Client", CLIENT_HEADER_VALUE)
                setRequestProperty("X-TarnDSP-Timestamp", timestamp.toString())
                setRequestProperty("X-TarnDSP-Nonce", nonce)
                setFixedLengthStreamingMode(body.size)
            }
            connection = activeConnection
            activeConnection.outputStream.use { it.write(body) }
            activeConnection.responseCode
        } catch (error: Throwable) {
            Timber.d(error, "Feedback upload network error")
            -1
        } finally {
            connection?.disconnect()
        }
    }

    private fun solvePow(bodyShaHex: String, timestamp: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var counter = 0L
        while (true) {
            val nonce = counter.toString(36)
            val result = digest.digest("$timestamp:$nonce:$bodyShaHex".toByteArray(Charsets.US_ASCII))
            if (result[0].toInt() == 0 && result[1].toInt() == 0) return nonce
            counter++
        }
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private data class ModuleCheck(val namespace: String, val keyRes: Int, val label: String)
}

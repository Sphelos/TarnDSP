package me.timschneeberger.rootlessjamesdsp.utils

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.getSystemService
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.DeviceGroup.Companion.usesSingleProfile
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import kotlin.properties.Delegates


class RoutingObserver(val context: Context) : MediaRouter.Callback(), KoinComponent,
    SharedPreferences.OnSharedPreferenceChangeListener {

    private val callbacks = mutableListOf<RoutingChangedCallback>()
    private val router by lazy { MediaRouter.getInstance(context) }
    private val prefs: Preferences.App by inject()

    var currentDevice by Delegates.observable<Device?>(null) { _, old, new ->
        if (old != new)
            callbacks.forEach { it.onRoutingDeviceChanged(new) }
    }

    private val AudioDeviceInfo.deviceGroup: DeviceGroup
        get() = DeviceGroup.from(type)

    private fun MediaRouter.RouteInfo.findOutputDevice(): Device? {
        return context.getSystemService<AudioManager>()!!
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter(AudioDeviceInfo::isSink)
            .find { info ->
                info.deviceGroup.let {
                    when {
                        isDeviceSpeaker -> it == DeviceGroup.SPEAKER
                        isBluetooth -> it == DeviceGroup.BLUETOOTH
                        isUsb -> it == DeviceGroup.USB
                        isHeadphone -> it == DeviceGroup.ANALOG
                        isHdmi -> it == DeviceGroup.HDMI
                        else -> it == DeviceGroup.OTHER
                    }
                }
            }?.let { device ->
                Device(
                    device.productName.toString(),
                    device.address,
                    device.deviceGroup
                )
            }
    }

    @SuppressLint("DiscouragedApi")
    private fun getSystemStringId(name: String): Int =
        Resources.getSystem().getIdentifier(name, "string", "android")

    private val hdmiResId: Int by lazy {
        getSystemStringId(
            sdkAbove(34 /* FIXME Build.VERSION_CODES.UPSIDE_DOWN_CAKE */) {
                "default_audio_route_name_external_device"
            }.below {
                "default_audio_route_name_hdmi"
            }
        )
    }

    private val usbResId: Int by lazy {
        sdkAbove(Build.VERSION_CODES.Q) {
            getSystemStringId("default_audio_route_name_usb")
        }.below {
            0
        }
    }

    private val headphoneResId: Int by lazy {
        getSystemStringId("default_audio_route_name_headphones")
    }

    private val MediaRouter.RouteInfo.isHdmi: Boolean
        /*
            Breaking changes in Android 14:
            - 'HDMI' was replaced with 'External Device'
            - resource 'default_audio_route_name_hdmi' was renamed to 'default_audio_route_name_external_device'
            https://cs.android.com/android/_/android/platform/frameworks/base/+/376bae463a9e46437047efbd082c7ac56e1ced3f
         */
        get() = try {
            if (hdmiResId == 0) {
                router.defaultRoute == this && name.contains("HDMI")
            } else {
                val hdmiName = Resources.getSystem().getText(hdmiResId)
                router.defaultRoute == this && hdmiName == name
            }
        }
        catch (ex: Resources.NotFoundException) {
            Timber.e("HDMI route name string not found")
            Timber.i(ex)
            // Fallback to unsafe check
            router.defaultRoute == this && name.contains("HDMI")
        }


    private val MediaRouter.RouteInfo.isUsb: Boolean
        get() = try {
            val usbName = if (usbResId != 0) Resources.getSystem().getText(usbResId) else ""
            router.defaultRoute == this && usbName.isNotEmpty() && usbName == name
        } catch (_: Resources.NotFoundException) {
            false
        }

    private val MediaRouter.RouteInfo.isHeadphone: Boolean
        get() = try {
            val hpName = if (headphoneResId != 0) Resources.getSystem().getText(headphoneResId) else ""
            router.defaultRoute == this && hpName.isNotEmpty() && hpName == name
        } catch (_: Resources.NotFoundException) {
            false
        }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when(key) {
            context.getString(R.string.key_device_profiles_enable) -> {
                if(prefs.get<Boolean>(R.string.key_device_profiles_enable))
                    retrigger()
            }
        }
    }

    override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
        currentDevice = route.findOutputDevice()
    }

    override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
        currentDevice = router.selectedRoute.findOutputDevice()
    }

    override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
        router.unselect(MediaRouter.UNSELECT_REASON_DISCONNECTED)
    }

    fun retrigger() {
        callbacks.forEach { callback -> currentDevice?.let(callback::onRoutingDeviceChanged) }
    }

    fun registerOnRoutingChangeListener(callback: RoutingChangedCallback) {
        if (callbacks.isEmpty()) {
            prefs.registerOnSharedPreferenceChangeListener(this)
            router.addCallback(
                MediaRouteSelector.Builder()
                    .addControlCategory(MediaControlIntent.CATEGORY_LIVE_AUDIO)
                    .build(),
                this,
                0
            )
        }
        callbacks.add(callback)
        currentDevice?.let(callback::onRoutingDeviceChanged)
    }

    fun unregisterOnRoutingChangeListener(callback: RoutingChangedCallback) {
        callbacks.remove(callback)

        if (callbacks.isEmpty()) {
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            router.removeCallback(this)
        }
    }

    interface RoutingChangedCallback {
        fun onRoutingDeviceChanged(device: Device?)
    }

    inner class Device(
        private val productName: String,
        private val address: String,
        val group: DeviceGroup,
    ) {
        init {
            // Log unexpected events
            if(!group.usesSingleProfile() && !hasProductName()) {
                Timber.e(IllegalStateException("Device has no valid product name: $this"))
            }
        }

        val id: String
            get() = if(group.usesSingleProfile())
                group.name.lowercase()
            else
                "${group.name.lowercase()}_${(if(group == DeviceGroup.BLUETOOTH) address else productName).lowercase().sanitize()}"
        val name: String
            // If single profile, only use generic name
            get() = if(group.usesSingleProfile())
                context.getString(group.nameRes)
            // If Bluetooth device without address, resort to single profile
            else if((group == DeviceGroup.BLUETOOTH && address.isBlank()))
                "${context.getString(group.nameRes)} (${context.getString(R.string.group_unknown)})"
            else {
                "${if(hasProductName()) productName else address} (${context.getString(group.nameRes)})".let {
                    // Cleanup USB driver name prefix
                    if(group == DeviceGroup.USB)
                        it.replace("USB-Audio - ", "")
                    else
                        it
                }
            }


        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Device) return false
            return id == other.id && group == other.group && productName == other.productName && address == other.address
        }

        override fun hashCode(): Int {
            var result = id.hashCode()
            result = 31 * result + group.hashCode()
            result = 31 * result + productName.hashCode()
            result = 31 * result + address.hashCode()
            return result
        }

        override fun toString() = "Device(id=$id, group=$group, name='$name', productName='$productName', address='$address')"
        private fun hasProductName(): Boolean {
            // Special case: you can connect two phones of the same model name via bluetooth
            return (productName != Build.MODEL || group == DeviceGroup.BLUETOOTH) && productName.isNotEmpty()
        }
        private fun String.sanitize() = this.replace("[ \\;/:*?\"<>|&']".toRegex(),"_")
    }

    enum class DeviceGroup(@StringRes val nameRes: Int) {
        /* WARNING: Names of existing enum members are used as stable ids and must not be changed */
        ANALOG(R.string.group_wired_headphones),
        BLUETOOTH(R.string.group_bluetooth),
        HDMI(R.string.group_hdmi),
        SPEAKER(R.string.group_speaker),
        USB(R.string.group_usb),
        OTHER(R.string.group_unknown);

        companion object {
            fun DeviceGroup.usesSingleProfile() = this == ANALOG || this == SPEAKER || this == OTHER

            fun from(type: Int) = when {
                type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> SPEAKER
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                    type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> ANALOG
                type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    type == AudioDeviceInfo.TYPE_HEARING_AID ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        type == AudioDeviceInfo.TYPE_BLE_BROADCAST) -> BLUETOOTH
                type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
                    type == AudioDeviceInfo.TYPE_USB_HEADSET -> USB
                type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                    type == AudioDeviceInfo.TYPE_HDMI_EARC ||
                    type == AudioDeviceInfo.TYPE_HDMI -> HDMI
                else -> OTHER
            }
        }
    }
}
package com.antoxa78.bitperfectplayer

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import java.io.File

/** USB Audio Class device that can actually play audio (has an isochronous OUT endpoint). */
internal fun UsbDevice.hasAudioPlaybackStream(): Boolean =
    (0 until interfaceCount).any { i ->
        val iface = getInterface(i)
        iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
            iface.interfaceSubclass == 2 &&
            (0 until iface.endpointCount).any { e ->
                val ep = iface.getEndpoint(e)
                ep.direction == UsbConstants.USB_DIR_OUT &&
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC
            }
    }

/** Shared USB DAC detection, route diagnostics and USB configuration lookup. */
object UsbAudioSupport {
    private const val SETTING_USB_MATCH_CONTENT_RESOLUTION = "usb_audio_mcar"
    private val ALSA_ADDRESS = Regex("""card=(\d+);device=(\d+)""")
    private val PROC_CARD_LINE = Regex("""^\s*(\d+)\s+\[""")
    private val CONTROL_CARD = Regex("""^controlC(\d+)$""")

    fun findUsbAudioDevice(context: Context): UsbDevice? {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager
            ?: return null
        return usbManager.deviceList.values.firstOrNull { it.hasAudioPlaybackStream() }
    }

    fun usbResetOnRelease(context: Context): Boolean = context.appSettings().usbResetOnRelease

    fun usbHostRebindOnExit(context: Context): Boolean = context.appSettings().usbHostRebindOnExit

    private fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI_ARC"
        else -> "TYPE_$type"
    }

    /** Android TV vendor switch "USB Match content audio resolution", or null when absent. */
    fun usbMatchContentResolution(context: Context): Boolean? = try {
        android.provider.Settings.System
            .getString(context.contentResolver, SETTING_USB_MATCH_CONTENT_RESOLUTION)
            ?.trim()?.toIntOrNull()?.let { it != 0 }
    } catch (_: Exception) {
        null
    }

    private fun isUsbOutput(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET

    /** Risk report: whether other apps can use the USB DAC with the current policy switch. */
    fun usbOtherAppsAudibleVerdict(context: Context, devices: Array<out AudioDeviceInfo>): String {
        val usb = devices.filter { isUsbOutput(it.type) }
        if (usb.isEmpty()) return "no USB output device connected — this app's DAC hand-back cannot affect other apps"
        val no16 = usb.filter { AudioFormat.ENCODING_PCM_16BIT !in it.encodings }
        val mcar = usbMatchContentResolution(context)
        return when {
            mcar == null ->
                "\"USB match content audio resolution\" setting not present on this device (vendor-specific)"
            mcar == true && no16.isNotEmpty() ->
                "OTHER APPS AT RISK: \"USB match content audio resolution\" is ON and " +
                    no16.joinToString { "${it.productName} (encodings=${it.encodings.toList()})" } +
                    " advertises no PCM_16_BIT. While the audio policy honors that setting it " +
                    "forces DIRECT output, which cannot be matched, and 16-bit apps then fail " +
                    "createTrack() with -38 (observed on this device). The policy caches the " +
                    "setting per device, so it can still be routing via the mixer afterwards — " +
                    "this is a risk report, not a live verdict, and turning it off may need a " +
                    "DAC replug or an audio-service restart to take effect. Fix: Android " +
                    "Settings → Sound → \"USB Match content audio resolution\" → off."
            mcar == true ->
                "\"USB match content audio resolution\" is ON; every connected USB DAC advertises " +
                    "PCM_16_BIT, so DIRECT output can still be matched."
            else ->
                "\"USB match content audio resolution\" is OFF — other apps use the HAL's mixer " +
                    "path, which is the combination that works on a 32-bit-only DAC."
        }
    }

    /** Full Android audio-policy output list plus kernel route comparison for diagnostics. */
    fun currentAudioOutputDevicesSnapshot(context: Context): String {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "AudioManager unavailable"
        val devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (e: Exception) {
            return "getDevices() failed: ${e.message}"
        }
        if (devices.isEmpty()) {
            return "AudioManager reports NO output devices at all (unusual — even the built-in speaker should normally be listed)."
        }
        val lines = devices.joinToString("\n") { d ->
            "  type=${audioDeviceTypeName(d.type)} id=${d.id} name=${d.productName} " +
                "address='${d.address}' " +
                "channelCounts=${d.channelCounts.toList()} " +
                "encodings=${d.encodings.toList()} " +
                "sampleRates=${d.sampleRates.toList()}"
        }
        return "USB DAC present in AudioManager's output device list: " +
            "${devices.any { isUsbOutput(it.type) }}\n" +
            "USB match content audio resolution (Android Settings → Sound): " +
            "${usbMatchContentResolution(context)}\n" +
            "Other apps on the USB DAC: ${usbOtherAppsAudibleVerdict(context, devices)}\n" +
            "USB route: ${usbRouteVerdict(devices)}\n" +
            alsaCardsSnapshot() + "\n" +
            lines
    }

    private fun kernelCardNumbers(): Set<Int>? {
        File("/dev/snd").list()?.let { names ->
            return names.mapNotNullTo(HashSet()) { n ->
                CONTROL_CARD.find(n)?.groupValues?.get(1)?.toIntOrNull()
            }
        }
        return try {
            File("/proc/asound/cards").readLines()
                .mapNotNullTo(HashSet()) { PROC_CARD_LINE.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        } catch (_: Exception) {
            null
        }
    }

    fun alsaCardsSnapshot(): String {
        val proc = try {
            File("/proc/asound/cards").readLines().filter { it.isNotBlank() }
                .joinToString(" | ") { it.trim() }.ifEmpty { "(empty)" }
        } catch (e: Exception) {
            "not readable (${e.javaClass.simpleName})"
        }
        val dev = File("/dev/snd").list()?.sorted()?.joinToString(",")?.ifEmpty { "(empty)" }
            ?: "not listable"
        return "Kernel: /proc/asound/cards: $proc\nKernel: /dev/snd: $dev"
    }

    /** One-line comparison of framework USB addresses with kernel cards/PCM devices. */
    fun usbRouteVerdict(devices: Array<out AudioDeviceInfo>): String {
        val usb = devices.filter { isUsbOutput(it.type) }
        if (usb.isEmpty()) return "no USB output in AudioManager"
        val addrs = usb.map { it.address }
        val parsed = usb.mapNotNull { d ->
            ALSA_ADDRESS.find(d.address)?.let { m ->
                m.groupValues[1].toInt() to m.groupValues[2].toInt()
            }
        }
        if (parsed.isEmpty()) return "framework USB address(es) $addrs not in card=N;device=M form — cannot compare"
        val devSnd = File("/dev/snd").list()?.toSet()
        val cards = kernelCardNumbers()
            ?: return "framework routes the USB DAC to $addrs; kernel side not observable " +
                "(/dev/snd and /proc/asound both unreadable)"
        val missing = parsed.filter { (card, device) ->
            card !in cards || (devSnd != null && "pcmC${card}D${device}p" !in devSnd)
        }
        return if (missing.isEmpty()) {
            "OK — framework address(es) $addrs exist in the kernel (cards=${cards.sorted()})"
        } else {
            "STALE ROUTE — Android routes the USB DAC to " +
                missing.joinToString { "card=${it.first};device=${it.second}" } +
                " but the kernel has cards=${cards.sorted()}" +
                (devSnd?.let { s -> " pcm=${s.filter { it.startsWith("pcm") }.sorted()}" } ?: "") +
                ". Android-path audio is silent until a real unplug/power cycle of the DAC."
        }
    }

    fun usbRouteIsStale(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            usbRouteVerdict(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)).startsWith("STALE ROUTE")
        } catch (_: Exception) {
            false
        }
    }
}

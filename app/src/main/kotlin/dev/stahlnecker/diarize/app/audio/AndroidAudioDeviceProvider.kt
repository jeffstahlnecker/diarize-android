package dev.stahlnecker.diarize.app.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import dev.stahlnecker.diarize.core.model.InputDeviceInfo
import dev.stahlnecker.diarize.core.ports.AudioDeviceProvider

class AndroidAudioDeviceProvider(private val context: Context) : AudioDeviceProvider {
    override fun listInputDevices(): List<InputDeviceInfo> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return defaultFallback()
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        if (inputs.isEmpty()) return defaultFallback()
        return inputs.mapIndexed { idx, dev ->
            val name = dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: typeLabel(dev.type)
            val rate = dev.sampleRates.maxOrNull()?.takeIf { it > 0 } ?: 16000
            val channels = dev.channelCounts.maxOrNull()?.coerceAtLeast(1) ?: 1
            InputDeviceInfo(
                uid = "android-audio-${dev.id}",
                name = name,
                isDefault = idx == 0,
                channels = channels,
                nominalSampleRate = rate,
            )
        }
    }

    private fun defaultFallback() = listOf(
        InputDeviceInfo(uid = "builtin-mic", name = "Built-in Microphone", isDefault = true, channels = 1, nominalSampleRate = 16000),
    )

    private fun typeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Microphone"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset Mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Mic"
        else -> "Built-in Microphone"
    }
}

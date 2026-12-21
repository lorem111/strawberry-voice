package com.lorem.strawberry.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.core.ScoController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

/**
 * "Armed" Bluetooth SCO / Car Mode audio manager.
 *
 * When enabled, monitors connected Bluetooth hands-free devices via [AudioDeviceCallback]
 * and ONLY switches to MODE_IN_COMMUNICATION + Bluetooth SCO (API 31+ setCommunicationDevice,
 * legacy startBluetoothSco below API 31) while a Bluetooth hands-free device is actually present.
 * When disconnected, automatically restores MODE_NORMAL so normal phone audio is never hijacked.
 */
@Singleton
class BluetoothScoManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger
) : ScoController {

    companion object {
        private const val TAG = "BluetoothScoManager"
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    private val _scoState = MutableStateFlow(ScoState.DISCONNECTED)
    val scoState: StateFlow<ScoState> = _scoState.asStateFlow()

    private var armed = false
    @Volatile private var didSetCommunicationMode = false
    private var scoReceiver: BroadcastReceiver? = null
    private var deviceCallback: AudioDeviceCallback? = null

    private val keepaliveLock = Any()
    private var silentAudioThread: Thread? = null
    @Volatile private var playingSilence = false

    enum class ScoState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        ERROR
    }

    override fun start() {
        armed = true
        registerDeviceCallback()
        if (findBluetoothScoDevice() != null) {
            engageSco()
        } else {
            logger.d(TAG, "Car Mode armed — waiting for Bluetooth hands-free device")
            _scoState.value = ScoState.DISCONNECTED
        }
    }

    override fun stop() {
        armed = false
        unregisterDeviceCallback()
        stopKeepalive()
        disengageSco()
    }

    private fun findBluetoothScoDevice(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevices = runCatching { audioManager.availableCommunicationDevices }.getOrNull().orEmpty()
            commDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }?.let { return it }
        }
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }

    private fun engageSco() {
        if (_isActive.value) return
        val currentMode = audioManager.mode
        if (currentMode == AudioManager.MODE_IN_CALL || currentMode == AudioManager.MODE_RINGTONE) {
            logger.d(TAG, "Skipping Car Mode SCO engage during active call/ringtone (mode=$currentMode)")
            return
        }
        val btDevice = findBluetoothScoDevice() ?: return

        logger.i(TAG, "Engaging Bluetooth Car Mode SCO on ${btDevice.productName}")
        try {
            if (currentMode != AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                didSetCommunicationMode = true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val ok = audioManager.setCommunicationDevice(btDevice)
                if (ok) {
                    _isActive.value = true
                    _scoState.value = ScoState.CONNECTED
                    logger.i(TAG, "API 31+ setCommunicationDevice succeeded")
                } else {
                    logger.w(TAG, "setCommunicationDevice returned false — falling back to legacy SCO")
                    engageLegacySco()
                }
            } else {
                engageLegacySco()
            }
        } catch (e: Exception) {
            logger.e(TAG, "Failed to engage Bluetooth SCO", e)
            disengageSco(keepErrorState = true)
        }
    }

    @Suppress("DEPRECATION")
    private fun engageLegacySco() {
        registerScoReceiver()
        audioManager.startBluetoothSco()
        audioManager.isBluetoothScoOn = true
        _scoState.value = ScoState.CONNECTING
        _isActive.value = true
    }

    private fun disengageSco(keepErrorState: Boolean = false) {
        if (!_isActive.value && !didSetCommunicationMode) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audioManager.clearCommunicationDevice() }
            }
            @Suppress("DEPRECATION")
            runCatching {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            if (didSetCommunicationMode) {
                if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    audioManager.mode = AudioManager.MODE_NORMAL
                }
                didSetCommunicationMode = false
            }
            unregisterScoReceiver()
            _isActive.value = false
            _scoState.value = if (keepErrorState) ScoState.ERROR else ScoState.DISCONNECTED
            logger.d(TAG, "Bluetooth SCO disengaged")
        } catch (e: Exception) {
            logger.e(TAG, "Error during SCO disengage", e)
        }
    }

    private fun registerDeviceCallback() {
        if (deviceCallback != null) return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (armed && !_isActive.value && findBluetoothScoDevice() != null) {
                    engageSco()
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (_isActive.value && findBluetoothScoDevice() == null) {
                    logger.i(TAG, "Bluetooth hands-free disconnected — releasing Car Mode audio")
                    stopKeepalive()
                    disengageSco()
                }
            }
        }
        deviceCallback = cb
        audioManager.registerAudioDeviceCallback(cb, null)
    }

    private fun unregisterDeviceCallback() {
        deviceCallback?.let {
            runCatching { audioManager.unregisterAudioDeviceCallback(it) }
            deviceCallback = null
        }
    }

    private fun registerScoReceiver() {
        if (scoReceiver != null) return
        scoReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                )
                when (state) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED -> _scoState.value = ScoState.CONNECTED
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> if (_isActive.value) _scoState.value = ScoState.DISCONNECTED
                    AudioManager.SCO_AUDIO_STATE_CONNECTING -> _scoState.value = ScoState.CONNECTING
                    AudioManager.SCO_AUDIO_STATE_ERROR -> _scoState.value = ScoState.ERROR
                }
            }
        }
        val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(scoReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(scoReceiver, filter)
        }
    }

    private fun unregisterScoReceiver() {
        scoReceiver?.let {
            runCatching { context.unregisterReceiver(it) }
            scoReceiver = null
        }
    }

    fun isBluetoothScoAvailable(): Boolean = findBluetoothScoDevice() != null

    override fun startKeepalive() = synchronized(keepaliveLock) {
        if (playingSilence || !_isActive.value) return
        logger.d(TAG, "Starting silent audio to keep SCO alive")
        playingSilence = true

        silentAudioThread = thread(name = "SilentAudioThread") {
            var track: AudioTrack? = null
            try {
                val sampleRate = 8000
                val bufferSize = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(1024)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track.play()
                val silentBuffer = ByteArray(bufferSize)
                while (playingSilence && !Thread.currentThread().isInterrupted && track.state == AudioTrack.STATE_INITIALIZED) {
                    track.write(silentBuffer, 0, silentBuffer.size)
                }
            } catch (e: Exception) {
                logger.e(TAG, "Error playing silent audio", e)
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
            }
        }
    }

    override fun stopKeepalive() {
        synchronized(keepaliveLock) {
            if (!playingSilence) return
            playingSilence = false
            val t = silentAudioThread
            silentAudioThread = null
            t?.interrupt()
        }
    }

    override fun destroy() {
        stop()
    }
}

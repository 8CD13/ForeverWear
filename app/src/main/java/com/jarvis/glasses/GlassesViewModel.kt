package com.jarvis.glasses

import android.app.Application
import android.util.Log
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.AudioCodec
import com.meta.wearable.dat.camera.types.AudioSampleRate
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.DatError
import com.meta.wearable.dat.core.types.Device
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.mockdevice.MockDeviceKit
import com.meta.wearable.dat.mockdevice.api.GlassesModel
import com.meta.wearable.dat.mockdevice.api.camera.CameraFacing
import com.meta.wearable.dat.motion.addMotion
import com.meta.wearable.dat.motion.types.MotionConfiguration
import com.meta.wearable.dat.motion.types.MotionSample
import com.meta.wearable.dat.motion.types.MotionSamplingRate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GlassesUiState(
    val isReady: Boolean = false,
    val registration: RegistrationState = RegistrationState.UNAVAILABLE,
    val hasGlasses: Boolean = false,
    val isSimulated: Boolean = false,
    /** A session exists, from the tap on Start until it has fully stopped. */
    val isRunning: Boolean = false,
    val stream: StreamState = StreamState.STOPPED,
    val useMicrophone: Boolean = true,
    val useMotion: Boolean = true,
    /** The latest reading from the glasses' motion sensors. */
    val motion: MotionSample? = null,
    /** Loudness of the glasses' microphone, 0 to 1. Null until sound arrives. */
    val microphoneLevel: Float? = null,
    /** Battery, temperature, and whether the glasses are worn and open. */
    val device: Device? = null,
    /** The Meta AI app has to ask the user for this kind of glasses access. */
    val permissionToRequest: Permission? = null,
    val message: String? = null,
)

class GlassesViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(GlassesUiState())
    val state: StateFlow<GlassesUiState> = _state.asStateFlow()

    private val decoder = HevcSurfaceDecoder()
    private val decodeDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val deviceSelector by lazy { AutoDeviceSelector() }

    private var session: DeviceSession? = null
    private var sessionJob: Job? = null

    /** Call once Android's Bluetooth permission is granted; the SDK can't be used before that. */
    fun initialize() {
        if (_state.value.isReady) return
        Wearables.initialize(getApplication<Application>())
            .onFailure { error, _ -> report(error) }
            .onSuccess {
                _state.update { it.copy(isReady = true, message = null) }
                viewModelScope.launch {
                    Wearables.registrationState.collect { value ->
                        _state.update { it.copy(registration = value) }
                    }
                }
                viewModelScope.launch {
                    Wearables.registrationErrorStream.collect { report(it) }
                }
                viewModelScope.launch {
                    deviceSelector.activeDeviceFlow().collect { device ->
                        _state.update { it.copy(hasGlasses = device != null) }
                    }
                }
            }
    }

    fun setSurface(surface: Surface?) = decoder.setSurface(surface)

    fun showMessage(message: String) = _state.update { it.copy(message = message) }

    fun setUseMicrophone(value: Boolean) = _state.update { it.copy(useMicrophone = value) }

    fun setUseMotion(value: Boolean) = _state.update { it.copy(useMotion = value) }

    fun start() {
        if (session != null) return
        _state.update { it.copy(message = null) }
        Wearables.createSession(deviceSelector)
            .onFailure { error, _ -> report(error) }
            .onSuccess { created ->
                session = created
                _state.update { it.copy(isRunning = true) }
                // Everything about this session is a child of this job, so ending it ends them all.
                sessionJob = viewModelScope.launch {
                    launch { created.errors.collect { report(it) } }
                    launch {
                        created.deviceInfo.collect { info -> _state.update { it.copy(device = info) } }
                    }
                    var capabilitiesAdded = false
                    created.state.collect { value ->
                        if (value == DeviceSessionState.STARTED && !capabilitiesAdded) {
                            capabilitiesAdded = true
                            if (_state.value.useMotion) startMotion(created)
                            launch { checkPermission(created, Permission.CAMERA) }
                        } else if (value == DeviceSessionState.STOPPED) {
                            onSessionStopped()
                        }
                    }
                }
                created.start()
            }
    }

    fun stop() {
        session?.stop()
    }

    /** Motion is optional: if it fails, the camera and microphone still run. */
    private fun startMotion(current: DeviceSession) {
        current.addMotion(MotionConfiguration(MotionSamplingRate.HZ_30))
            .onFailure { error, _ -> report(error) }
            .onSuccess { motion ->
                val parent = sessionJob ?: return@onSuccess
                viewModelScope.launch(parent) {
                    motion.samples.collect { sample -> _state.update { it.copy(motion = sample) } }
                }
                viewModelScope.launch(parent) {
                    motion.errors.collect { error -> error?.let { report(it) } }
                }
                motion.start()
            }
    }

    /** Asks for the camera first, then the microphone if it is wanted, then starts streaming. */
    private suspend fun checkPermission(current: DeviceSession, permission: Permission) {
        Wearables.checkPermissionStatus(permission)
            .onSuccess { status ->
                if (status == PermissionStatus.Granted) {
                    onPermissionResult(permission, granted = true)
                } else {
                    _state.update { it.copy(permissionToRequest = permission) }
                }
            }
            .onFailure { error, _ ->
                report(error)
                current.stop()
            }
    }

    /** The permission screen is being shown, so it must not be launched a second time. */
    fun onPermissionRequested() = _state.update { it.copy(permissionToRequest = null) }

    fun onPermissionResult(permission: Permission, granted: Boolean) {
        val current = session ?: return
        if (permission == Permission.CAMERA && !granted) {
            showMessage("Camera access to the glasses was not allowed.")
            current.stop()
            return
        }
        if (permission == Permission.MICROPHONE && !granted) {
            showMessage("Microphone access was not allowed, so there is no sound.")
        }
        if (current.state.value != DeviceSessionState.STARTED) {
            // Leaving for the Meta AI app can interrupt the session.
            showMessage("The glasses paused. Tap Start again.")
            current.stop()
        } else if (permission == Permission.CAMERA && _state.value.useMicrophone) {
            viewModelScope.launch { checkPermission(current, Permission.MICROPHONE) }
        } else {
            startStream(current, withAudio = permission == Permission.MICROPHONE && granted)
        }
    }

    private fun startStream(current: DeviceSession, withAudio: Boolean) {
        val config = StreamConfiguration(
            audioCodec =
                if (withAudio) AudioCodec.PCM(AudioSampleRate.RATE_16000, numberOfChannels = 1)
                else null,
            videoQuality = VideoQuality.MEDIUM,
            frameRate = 24,
            compressVideo = true,
        )
        current.addCamera(config)
            .onFailure { error, _ ->
                report(error)
                current.stop()
            }
            .onSuccess { camera ->
                val stream = camera.stream
                decoder.reset()
                val parent = sessionJob ?: return@onSuccess
                // Subscribe before start() so the first frames, which carry the decoder setup, and
                // early state changes are not missed.
                viewModelScope.launch(parent + decodeDispatcher) {
                    stream.videoStream.collect { frame ->
                        if (!frame.isCompressed) return@collect
                        val buffer = frame.buffer.duplicate()
                        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                        decoder.decode(bytes, frame.presentationTimeUs, frame.width, frame.height)
                    }
                }
                if (withAudio) {
                    viewModelScope.launch(parent + Dispatchers.Default) {
                        stream.audioStream.collect { frame ->
                            val level = loudness(frame.buffer)
                            _state.update { it.copy(microphoneLevel = level) }
                        }
                    }
                }
                viewModelScope.launch(parent) { stream.errorStream.collect { report(it) } }
                viewModelScope.launch(parent) {
                    var wasActive = false
                    stream.state.collect { value ->
                        _state.update { it.copy(stream = value) }
                        val ended = value == StreamState.STOPPED || value == StreamState.CLOSED
                        if (!ended) {
                            wasActive = true
                        } else if (wasActive) {
                            // For example a touch-and-hold on the glasses.
                            current.stop()
                        }
                    }
                }
                stream.start().onFailure { error, _ ->
                    report(error)
                    current.stop()
                }
            }
    }

    private fun onSessionStopped() {
        session = null
        _state.update {
            it.copy(
                isRunning = false,
                stream = StreamState.STOPPED,
                permissionToRequest = null,
                motion = null,
                microphoneLevel = null,
                device = null,
            )
        }
        sessionJob?.cancel()
        sessionJob = null
    }

    /** Replaces real glasses with simulated ones that see through the phone's back camera. */
    fun startSimulation() {
        val kit = MockDeviceKit.getInstance(getApplication<Application>())
        kit.enable()
        kit.pairGlasses(GlassesModel.RAYBAN_META)
            .onSuccess { glasses ->
                glasses.powerOn()
                glasses.unfold()
                glasses.don()
                glasses.services.camera.setCameraFeed(CameraFacing.BACK)
                _state.update { it.copy(isSimulated = true, message = null) }
            }
            .onFailure { error, _ ->
                report(error)
                kit.disable()
            }
    }

    fun stopSimulation() {
        if (session != null) return
        MockDeviceKit.getInstance(getApplication<Application>()).disable()
        _state.update { it.copy(isSimulated = false) }
    }

    override fun onCleared() {
        session?.stop()
        decoder.setSurface(null)
    }

    private fun report(error: DatError) {
        Log.e("Jarvis", error.description)
        showMessage(error.description)
    }
}

/** Root mean square of 16-bit PCM samples, scaled to 0..1. */
internal fun loudness(pcm: ByteBuffer): Float {
    // duplicate() leaves the caller's position alone but forgets the byte order.
    val samples = pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    val count = samples.remaining()
    if (count == 0) return 0f
    var sum = 0.0
    while (samples.hasRemaining()) {
        val value = samples.get() / 32768.0
        sum += value * value
    }
    return sqrt(sum / count).toFloat()
}

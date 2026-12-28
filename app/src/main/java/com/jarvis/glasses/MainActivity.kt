package com.jarvis.glasses

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface as MaterialSurface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.motion.types.Vector3

class MainActivity : ComponentActivity() {
    private val viewModel: GlassesViewModel by viewModels()

    private val bluetoothPermission = registerForActivityResult(RequestPermission()) { granted ->
        if (granted) viewModel.initialize()
        else viewModel.showMessage("Jarvis needs the Nearby devices permission to reach your glasses.")
    }

    private val phoneCameraPermission = registerForActivityResult(RequestPermission()) { granted ->
        if (granted) viewModel.startSimulation()
        else viewModel.showMessage("Simulated glasses need your phone's camera.")
    }

    private val glassesCameraPermission = glassesPermission(Permission.CAMERA)
    private val glassesMicrophonePermission = glassesPermission(Permission.MICROPHONE)

    private fun glassesPermission(permission: Permission) =
        registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
            val status = result.getOrDefault(PermissionStatus.Denied)
            viewModel.onPermissionResult(permission, status == PermissionStatus.Granted)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null || !viewModel.state.value.isReady) connect()
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            LaunchedEffect(state.permissionToRequest) {
                val permission = state.permissionToRequest ?: return@LaunchedEffect
                viewModel.onPermissionRequested()
                if (permission == Permission.CAMERA) glassesCameraPermission.launch(permission)
                else glassesMicrophonePermission.launch(permission)
            }
            MaterialTheme(colorScheme = darkColorScheme()) {
                MaterialSurface(Modifier.fillMaxSize()) {
                    GlassesScreen(
                        state = state,
                        onPreviewSurface = viewModel::setSurface,
                        onAllowBluetooth = ::connect,
                        onRegister = { Wearables.startRegistration(this) },
                        onStart = viewModel::start,
                        onStop = viewModel::stop,
                        onUseMicrophone = viewModel::setUseMicrophone,
                        onUseMotion = viewModel::setUseMotion,
                        onSimulate = { phoneCameraPermission.launch(Manifest.permission.CAMERA) },
                        onStopSimulating = viewModel::stopSimulation,
                    )
                }
            }
        }
    }

    private fun connect() {
        // Before Android 12, Bluetooth access is granted when the app is installed.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            viewModel.initialize()
        }
    }
}

@Composable
private fun GlassesScreen(
    state: GlassesUiState,
    onPreviewSurface: (Surface?) -> Unit,
    onAllowBluetooth: () -> Unit,
    onRegister: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onUseMicrophone: (Boolean) -> Unit,
    onUseMotion: (Boolean) -> Unit,
    onSimulate: () -> Unit,
    onStopSimulating: () -> Unit,
) {
    val isRegistered = state.registration == RegistrationState.REGISTERED
    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Jarvis", style = MaterialTheme.typography.headlineMedium)
        Text(statusText(state))
        state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (state.isRunning) {
                // The glasses stream portrait video at 504 x 896.
                AndroidExternalSurface(Modifier.aspectRatio(504f / 896f)) {
                    onSurface { surface, _, _ ->
                        onPreviewSurface(surface)
                        surface.onDestroyed { onPreviewSurface(null) }
                    }
                }
            }
        }

        if (state.isRunning) {
            Readings(state)
        } else if (state.isReady) {
            Option("Microphone", state.useMicrophone, onUseMicrophone)
            Option("Motion sensors", state.useMotion, onUseMotion)
        }

        val wide = Modifier.fillMaxWidth()
        when {
            !state.isReady -> Button(onAllowBluetooth, wide) { Text("Allow Bluetooth") }
            state.isRunning -> Button(onStop, wide) { Text("Stop") }
            isRegistered -> Button(onStart, wide, enabled = state.hasGlasses) { Text("Start") }
            else -> Button(
                onRegister,
                wide,
                enabled = state.registration == RegistrationState.AVAILABLE,
            ) { Text("Connect to Meta AI") }
        }
        if (state.isReady && !state.isRunning) {
            if (state.isSimulated) {
                OutlinedButton(onStopSimulating, wide) { Text("Stop using simulated glasses") }
            } else {
                OutlinedButton(onSimulate, wide) { Text("Try with simulated glasses") }
            }
        }
    }
}

@Composable
private fun Option(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label)
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun Readings(state: GlassesUiState) {
    val motion = state.motion
    val lines = buildList {
        add("Acceleration (m/s²)  " + format(motion?.accelerometer))
        add("Rotation (rad/s)  " + format(motion?.gyroscope))
        // Always missing on Ray-Ban Meta glasses, so only shown when there is a value.
        motion?.magnetometer?.let { add("Magnetic field (µT)  " + format(it)) }
        motion?.orientation?.let {
            add("Orientation (x y z w)  %.2f  %.2f  %.2f  %.2f".format(it.x, it.y, it.z, it.w))
        }
        state.device?.let {
            add("Battery ${it.batteryLevel}%  ${it.donState}  ${it.hingeState}  ${it.thermalLevel}")
        }
    }
    Column(Modifier.fillMaxWidth()) {
        lines.forEach {
            Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
        Text("Microphone", style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(
            progress = { state.microphoneLevel ?: 0f },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun format(value: Vector3?): String =
    if (value == null) "no reading" else "%.2f  %.2f  %.2f".format(value.x, value.y, value.z)

private fun statusText(state: GlassesUiState): String = when {
    !state.isReady -> "Waiting for Bluetooth permission"
    state.isRunning -> when (state.stream) {
        StreamState.STREAMING -> "Live"
        StreamState.PAUSED -> "Paused. Tap the side of the glasses to resume."
        else -> "Starting…"
    }
    state.registration == RegistrationState.UNAVAILABLE ->
        "Install the Meta AI app, or use simulated glasses"
    state.registration == RegistrationState.REGISTERING -> "Connecting to Meta AI…"
    state.registration != RegistrationState.REGISTERED -> "Not connected to Meta AI yet"
    !state.hasGlasses -> "Connected. Put on your glasses and keep them nearby."
    state.isSimulated -> "Simulated glasses ready"
    else -> "Glasses ready"
}

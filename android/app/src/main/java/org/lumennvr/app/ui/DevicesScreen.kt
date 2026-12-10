package org.lumennvr.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.lumennvr.app.data.Mode
import org.lumennvr.app.net.Setup

@Composable
fun DevicesScreen(vm: AppViewModel) {
    LaunchedEffect(Unit) { if (vm.discovered.isEmpty()) vm.discover() }
    Column(Modifier.fillMaxSize().background(Background).windowInsetsPadding(WindowInsets.safeDrawing)) {
        // Android-style screen header: back arrow and title, no tab bar.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (vm.cameras.isNotEmpty()) {
                OverlayButton(Icons.AutoMirrored.Filled.ArrowBack, "Back to live", onClick = { vm.screen = Screen.Live })
            }
            Text("Devices", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 12.dp))
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                if (vm.settings.devices.isNotEmpty()) { SavedDevices(vm); Spacer(Modifier.size(24.dp)) }
                AddDevice(vm)
                Spacer(Modifier.size(24.dp))
                Discovered(vm)
                Spacer(Modifier.size(24.dp))
                Streaming(vm)
                Spacer(Modifier.size(24.dp))
            }
        }
    }
}

// Shared form fields, so choosing a discovery result fills the address.
private object Form {
    var address by androidx.compose.runtime.mutableStateOf("")
    var endpoint by androidx.compose.runtime.mutableStateOf("")
    var name by androidx.compose.runtime.mutableStateOf("")
}

@Composable
private fun SavedDevices(vm: AppViewModel) {
    SectionTitle("SAVED DEVICES")
    Spacer(Modifier.size(8.dp))
    for (device in vm.settings.devices) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp).background(Surface1, RoundedCornerShape(8.dp)).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(device.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                Text("${device.mode.label} · ${device.address}", color = Muted, fontSize = 13.sp)
                Text("${device.cameras.size} camera(s)" + if (device.serial.isNotBlank()) " · SN ${device.serial}" else "", color = Muted, fontSize = 12.sp)
            }
            FocusButton("Remove", icon = Icons.Filled.Delete, tint = Danger, onClick = { vm.removeDevice(device) })
        }
    }
}

@Composable
private fun Streaming(vm: AppViewModel) {
    SectionTitle("STREAMING")
    Spacer(Modifier.size(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FocusButton("RTSP over TCP", active = vm.settings.forceTcp, onClick = { vm.setForceTcp(true) })
        FocusButton("UDP (auto)", active = !vm.settings.forceTcp, onClick = { vm.setForceTcp(false) })
    }
    Text("TCP is steadier on Wi-Fi. UDP falls back to TCP when packets do not arrive.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun Discovered(vm: AppViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SectionTitle("ON THIS NETWORK", Modifier.weight(1f))
        if (vm.discovering) CircularProgressIndicator(Modifier.size(18.dp), color = Accent, strokeWidth = 2.dp)
        Spacer(Modifier.width(8.dp))
        FocusButton("Scan", icon = Icons.Filled.Search, enabled = !vm.discovering, onClick = vm::discover)
    }
    Spacer(Modifier.size(8.dp))
    if (!vm.discovering && vm.discovered.isEmpty()) {
        Text("No ONVIF devices answered. Enter the address manually.", color = Muted, fontSize = 13.sp)
    }
    for (item in vm.discovered) {
        FocusButton("${item.name}  ·  ${item.address}", onClick = {
            Form.address = item.address; Form.endpoint = item.endpoint; Form.name = item.name
        }, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp))
    }
}

@Composable
private fun AddDevice(vm: AppViewModel) {
    var mode by rememberSaveable { mutableStateOfMode() }
    var username by rememberSaveable { androidx.compose.runtime.mutableStateOf("admin") }
    var password by rememberSaveable { androidx.compose.runtime.mutableStateOf("") }
    var channels by rememberSaveable { androidx.compose.runtime.mutableStateOf("") }
    var substream by rememberSaveable { androidx.compose.runtime.mutableStateOf(true) }

    SectionTitle("ADD A DEVICE")
    Spacer(Modifier.size(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
        for (option in Mode.entries) FocusButton(option.label, active = mode == option, onClick = { mode = option })
    }
    Spacer(Modifier.size(10.dp))
    Field("Name", Form.name, { Form.name = it })
    Field(
        if (mode == Mode.Rtsp) "RTSP URL (rtsp://host:554/path)" else "IP address or http(s):// URL",
        Form.address, { Form.address = it }, keyboard = KeyboardType.Uri,
    )
    if (mode == Mode.Onvif) Field("ONVIF service URL (optional)", Form.endpoint, { Form.endpoint = it }, keyboard = KeyboardType.Uri)
    Field("Username", username, { username = it })
    Field("Password", password, { password = it }, secret = true)
    if (mode == Mode.Dahua) {
        Field("Channels (blank = ask the recorder)", channels, { channels = it.filter(Char::isDigit).take(2) }, keyboard = KeyboardType.Number)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
            FocusButton("Substream (SD)", active = substream, onClick = { substream = true })
            FocusButton("Main stream (HD)", active = !substream, onClick = { substream = false })
        }
    }
    if (mode == Mode.Onvif) {
        Text("Some Dahua recorders need a separate ONVIF account.", color = Muted, fontSize = 12.sp)
    }
    Spacer(Modifier.size(12.dp))
    val setup = Setup(
        mode = mode, address = Form.address, endpoint = Form.endpoint.takeIf { mode == Mode.Onvif }.orEmpty(),
        name = Form.name, username = username, password = password,
        channels = channels.toIntOrNull() ?: 0, substream = substream,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FocusButton("Test connection", enabled = !vm.setupBusy && Form.address.isNotBlank(), onClick = { vm.testConnection(setup) })
        FocusButton("Add device", active = true, enabled = !vm.setupBusy && Form.address.isNotBlank(), onClick = {
            vm.addDevice(setup)
        })
        if (vm.setupBusy) CircularProgressIndicator(Modifier.size(20.dp), color = Accent, strokeWidth = 2.dp)
    }
    vm.setupResult?.let {
        Text(it, color = if (it.startsWith("Connected")) Accent else Danger, modifier = Modifier.padding(top = 10.dp))
    }
}

private fun mutableStateOfMode() = androidx.compose.runtime.mutableStateOf(Mode.Dahua)

@Composable
private fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    keyboard: KeyboardType = KeyboardType.Text,
    secret: Boolean = false,
) {
    if (!LocalIsTv.current) {
        TextBox(label, value, onChange, keyboard, secret, Modifier.fillMaxWidth().padding(vertical = 4.dp))
        return
    }
    // On TV a text field that takes D-pad focus opens the keyboard at once; the keyboard resizes
    // the window, the screen scrolls to keep the field visible, and focus and keyboard fight,
    // which shows as the form jumping up and down. So the D-pad only highlights the field,
    // and OK (centre) starts editing, as TV apps do.
    var editing by remember { mutableStateOf(false) }
    var highlighted by remember { mutableStateOf(false) }
    val box = remember { FocusRequester() }
    val field = remember { FocusRequester() }
    LaunchedEffect(editing) { if (editing) field.requestFocus() }
    Box(
        Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .focusRequester(box)
            .onFocusChanged { highlighted = it.isFocused }
            .onPreviewKeyEvent {
                val ok = it.key == Key.DirectionCenter || it.key == Key.Enter || it.key == Key.NumPadEnter
                if (ok && !editing && highlighted) {
                    if (it.type == KeyEventType.KeyUp) editing = true
                    true
                } else false
            }
            .focusable()
            .border(2.dp, if (highlighted) Accent else Color.Transparent, RoundedCornerShape(6.dp)),
    ) {
        TextBox(
            label, value, onChange, keyboard, secret,
            Modifier.fillMaxWidth()
                .focusRequester(field)
                .focusProperties { canFocus = editing }
                .onFocusChanged { if (!it.isFocused && it.hasFocus.not() && editing) editing = false },
            onDone = { editing = false; box.requestFocus() },
        )
    }
}

@Composable
private fun TextBox(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    keyboard: KeyboardType,
    secret: Boolean,
    modifier: Modifier,
    onDone: (() -> Unit)? = null,
) {
    var revealed by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (secret && !revealed) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        trailingIcon = if (secret) {
            {
                androidx.compose.material3.IconButton(onClick = { revealed = !revealed }) {
                    androidx.compose.material3.Icon(
                        if (revealed) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (revealed) "Hide password" else "Show password",
                        tint = Muted,
                    )
                }
            }
        } else null,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (secret) KeyboardType.Password else keyboard,
            imeAction = if (onDone != null) ImeAction.Done else ImeAction.Next,
        ),
        keyboardActions = if (onDone != null) KeyboardActions(onDone = { onDone() }) else KeyboardActions.Default,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Color.White, unfocusedBorderColor = Surface2,
            focusedLabelColor = Color.White, unfocusedLabelColor = Muted,
            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
        ),
        modifier = modifier,
    )
}

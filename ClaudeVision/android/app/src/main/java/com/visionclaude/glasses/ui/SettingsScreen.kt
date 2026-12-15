package com.visionclaude.glasses.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.visionclaude.glasses.AppSettings

/** Nothing is used until Save, so half-typed addresses never get the token. */
@Composable
fun SettingsScreen(initial: AppSettings, onSave: (AppSettings) -> Unit, onCancel: () -> Unit) {
    var host by rememberSaveable { mutableStateOf(initial.host) }
    var away by rememberSaveable { mutableStateOf(initial.awayHost) }
    var port by rememberSaveable { mutableStateOf(initial.safePort.toString()) }
    var token by rememberSaveable { mutableStateOf(initial.token) }
    var glassesMic by rememberSaveable { mutableStateOf(initial.useGlassesMic) }
    var showToken by rememberSaveable { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings", color = Orange, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(
            "On your Mac run ./start.sh. The dashboard at http://localhost:18790 shows the IP and token.",
            color = Color.LightGray, fontSize = 13.sp,
        )
        OutlinedTextField(host, { host = it }, label = { Text("Host (your Mac's IP)") }, singleLine = true,
            placeholder = { Text("192.168.1.20") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(away, { away = it }, label = { Text("Away host (optional, Tailscale name)") }, singleLine = true,
            placeholder = { Text("my-mac.tail1234.ts.net") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        // Password keyboard: no auto-capital first letter or autocorrect, which would change the token.
        OutlinedTextField(
            token, { token = it.filterNot(Char::isWhitespace) },
            label = { Text("Channel token") }, singleLine = true,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
            ),
            trailingIcon = { TextButton(onClick = { showToken = !showToken }) { Text(if (showToken) "Hide" else "Show") } },
            supportingText = { tokenHint(token)?.let { Text(it, color = Color(0xFFFACC15)) } },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Use the glasses' microphone", color = Color.White)
                Text("Off = the phone's microphone", color = Color.Gray, fontSize = 12.sp)
            }
            Switch(checked = glassesMic, onCheckedChange = { glassesMic = it })
        }
        Spacer(Modifier.padding(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                onSave(
                    initial.copy(
                        host = host, awayHost = away, port = port.toIntOrNull() ?: 18790,
                        token = token, useGlassesMic = glassesMic,
                    ),
                )
            }) { Text("Save") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

/**
 * The dashboard's token is 32 characters: digits and lowercase a-f. Points out the
 * usual typing slips; null when it looks right (or is a custom VISIONCLAUDE_TOKEN).
 */
private fun tokenHint(token: String): String? = when {
    token.isEmpty() -> null
    token.any { it in 'A'..'F' } && token.lowercase().all { it in '0'..'9' || it in 'a'..'f' } ->
        "Has capital letters; the dashboard token is all lowercase."
    token.length != 32 -> "${token.length} characters; the dashboard token has 32"
    token.any { it == 'o' || it == 'O' || it == 'l' || it == 'I' } && token.length == 32 ->
        "Contains o or l; the token only uses 0-9 and a-f (did you mean 0 or 1?)"
    else -> null
}

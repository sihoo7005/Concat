package app.concat.editor.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.MobileMcp
import app.concat.editor.concat
import app.concat.editor.ui.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
internal fun McpSettingsRow() {
    val context = LocalContext.current
    val app = context.concat
    val state by app.mcp.status.collectAsStateWithLifecycle()
    Column {
        Text("Local MCP (read-only)", color = Palette.text)
        Text("Only the open project is available. Network access is limited to this device.", color = Palette.muted)
        OutlinedButton(onClick = {
            app.scope.launch(Dispatchers.IO) {
                if (state.enabled) app.mcp.stop() else app.mcp.start()
            }
        }, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.enabled) "Stop MCP" else "Start MCP")
        }
        if (state.enabled) {
            Text("http://127.0.0.1:${MobileMcp.PORT}/mcp", color = Palette.text)
            OutlinedButton(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("MCP session token", state.token)
                clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                clipboard.setPrimaryClip(clip)
            }, modifier = Modifier.fillMaxWidth()) { Text("Copy session token") }
        }
        if (state.error.isNotEmpty()) Text(state.error, color = Palette.muted)
        val relayStatus by app.oracleRelay.status.collectAsStateWithLifecycle()
        val remembered by app.oracleRelay.remembered.collectAsStateWithLifecycle()
        val paused by app.oracleRelay.paused.collectAsStateWithLifecycle()
        var rememberConnection by remember { mutableStateOf(true) }
        var endpoint by remember { mutableStateOf("") }
        var token by remember { mutableStateOf("") }
        Text("Oracle MCP relay", color = Palette.text)
        Text(relayStatus, color = Palette.muted)
        var confirmConnect by remember { mutableStateOf(false) }
        var resumeConnection by remember { mutableStateOf(false) }
        var connectionDetails by remember { mutableStateOf(!remembered) }
        Text("Authenticated connection permits edits and preview/audio sharing for the open project. Disconnect to revoke access.", color = Palette.muted)
        if(remembered) OutlinedButton(onClick={connectionDetails=!connectionDetails},modifier=Modifier.fillMaxWidth()) {
            Text(if(connectionDetails) "Hide connection details" else "Connection details")
        }
        if(connectionDetails) {
        OutlinedButton(onClick = { rememberConnection = !rememberConnection }, modifier = Modifier.fillMaxWidth()) {
            Text(if (rememberConnection) "Remember connection: ON" else "Remember connection: OFF")
        }
        Text("When enabled, connection details are encrypted on this device and restored on app launch. Disconnect pauses the connection without deleting it. Forget removes saved details.", color = Palette.muted)
        OutlinedTextField(endpoint, { endpoint = it }, label = { Text("HTTPS relay URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(token, { token = it }, label = { Text("Device token") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { resumeConnection=false; confirmConnect=true }, modifier = Modifier.fillMaxWidth()) { Text("Connect Oracle") }
        }
        if(remembered) {
            OutlinedButton(onClick = { resumeConnection=true; confirmConnect=true }, modifier = Modifier.fillMaxWidth()) {
                Text(if(paused) "Resume saved connection" else "Reconnect saved connection")
            }
        }
        if(confirmConnect) AlertDialog(
            onDismissRequest={confirmConnect=false},
            title={Text("Connect with project access?")},
            text={Text("The authenticated relay can edit the open project's captions, video and tracks, and request preview frames and short audio samples. Disconnect at any time to revoke access.")},
            confirmButton={TextButton(onClick={
                confirmConnect=false
                val url=endpoint; val secret=token; val save=rememberConnection; val resume=resumeConnection
                token=""
                app.scope.launch(Dispatchers.IO) { if(resume) app.oracleRelay.resumeSaved(true) else app.oracleRelay.start(url,secret,save) }
            }){Text("Connect")}},
            dismissButton={TextButton(onClick={confirmConnect=false}){Text("Cancel")}}
        )
        OutlinedButton(onClick = { app.scope.launch(Dispatchers.IO) { app.oracleRelay.stop() } }, modifier = Modifier.fillMaxWidth()) { Text("Disconnect Oracle") }
        if(remembered) {
            OutlinedButton(onClick = { app.scope.launch(Dispatchers.IO) { app.oracleRelay.stop(forget=true) } }, modifier = Modifier.fillMaxWidth()) { Text("Forget saved connection") }
        }

    }
}

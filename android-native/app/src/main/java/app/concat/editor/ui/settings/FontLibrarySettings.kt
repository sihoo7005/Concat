package app.concat.editor.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.FontLibrary
import app.concat.editor.ImportedFont
import app.concat.editor.concat
import app.concat.editor.ui.Palette
import kotlinx.coroutines.launch

@Composable
internal fun FontLibrarySettings() {
    val app=LocalContext.current.concat
    val scope=rememberCoroutineScope()
    var fonts by remember { mutableStateOf(emptyList<ImportedFont>()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<ImportedFont?>(null) }
    suspend fun reload() { fonts=FontLibrary.list(app); loading=false }
    LaunchedEffect(Unit) { try { reload() } catch(e:Exception) { loading=false; message=e.message ?: "Cannot load fonts" } }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) scope.launch {
            try { val font=FontLibrary.import(app,uri); reload(); message="Imported "+font.families.joinToString() }
            catch(e:Exception) { message=e.message ?: "Import failed" }
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick={picker.launch(arrayOf("*/*"))},modifier=Modifier.fillMaxWidth()) { Text("Import font") }
        Text("Imported fonts can be reused in every project. Removing a font from this list preserves files used by existing projects.",color=Palette.muted)
        if(loading) Text("Loading",color=Palette.muted)
        if(!loading && fonts.isEmpty()) Text("No imported fonts",color=Palette.muted)
        fonts.forEach { font ->
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                Text(font.families.joinToString(),modifier=Modifier.weight(1f),color=Palette.text)
                TextButton(onClick={removing=font}){Text("Remove")}
            }
        }
        if(message.isNotBlank()) Text(message,color=Palette.muted)
    }
    removing?.let { font -> AlertDialog(onDismissRequest={removing=null},title={Text("Remove from library?")},text={Text(font.families.joinToString())},confirmButton={TextButton(onClick={
        removing=null
        scope.launch { try { FontLibrary.remove(app,font);reload() } catch(e:Exception) { message=e.message ?: "Remove failed" } }
    }) { Text("Remove") }},dismissButton={TextButton(onClick={removing=null}){Text("Cancel")}}) }
}

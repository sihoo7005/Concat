package app.concat.editor.ui.settings

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import app.concat.editor.ui.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipFile

private const val MAX_APK = 512L * 1024 * 1024
private const val MAX_MANIFEST = 4L * 1024 * 1024

internal fun InputStream.copyBounded(out: java.io.OutputStream, max: Long): Long {
    val buf = ByteArray(65536)
    var total = 0L
    while (true) {
        val n = read(buf)
        if (n < 0) break
        total += n
        require(total <= max) { "Update exceeds size limit" }
        out.write(buf, 0, n)
    }
    return total
}

internal fun digest(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

@Suppress("DEPRECATION")
private fun checkPackage(context: Context, apk: File) {
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(context.packageName, flags)
    val target = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: error("Invalid APK")
    require(target.packageName == installed.packageName) { "Wrong application" }
    val oldVersion = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
    val newVersion = if (Build.VERSION.SDK_INT >= 28) target.longVersionCode else target.versionCode.toLong()
    require(newVersion > oldVersion) { "Update must have a higher version" }
    val oldSigners = if (Build.VERSION.SDK_INT >= 28) installed.signingInfo?.apkContentsSigners else installed.signatures
    val newSigners = if (Build.VERSION.SDK_INT >= 28) target.signingInfo?.apkContentsSigners else target.signatures
    require(!oldSigners.isNullOrEmpty() && !newSigners.isNullOrEmpty() &&
        oldSigners.toSet() == newSigners.toSet()) { "APK signing key differs" }
}

internal fun restore(context: Context, open: () -> InputStream?): File {
    val base = File(context.applicationInfo.sourceDir)
    require(context.applicationInfo.splitSourceDirs.isNullOrEmpty()) { "Split APK is not supported" }
    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
    val patch = File.createTempFile("patch-", ".zip", dir)
    val literal = File.createTempFile("literal-", ".bin", dir)
    val result = File.createTempFile("update-", ".apk", dir)
    var success = false
    try {
        open()?.use { input ->
            patch.outputStream().use { input.copyBounded(it, MAX_APK) }
        } ?: error("Cannot open patch")
        ZipFile(patch).use { zip ->
            val meta = zip.getEntry("manifest.json") ?: error("Missing manifest")
            val raw = java.io.ByteArrayOutputStream()
            zip.getInputStream(meta).use { it.copyBounded(raw, MAX_MANIFEST) }
            val m = JSONObject(raw.toString("UTF-8"))
            val format=m.getString("format")
            require(format in setOf("apk-zip-delta-v1","apk-zip-delta-v2")) { "Unsupported patch format" }
            require(digest(base) == m.getString("base_sha256")) { "Patch is for a different installed APK" }
            val size = m.getLong("target_size")
            require(size in 1..MAX_APK)
            val payload = zip.getEntry("literal.bin") ?: error("Missing patch data")
            zip.getInputStream(payload).use { input -> literal.outputStream().use { input.copyBounded(it, size) } }
            RandomAccessFile(base, "r").use { original ->
                RandomAccessFile(literal, "r").use { added ->
                    result.outputStream().buffered().use { out ->
                        val ops = m.getJSONArray("ops")
                        var total = 0L
                        val buffer = ByteArray(65536)
                        for (i in 0 until ops.length()) {
                            val op = ops.getJSONArray(i)
                            if(op.getString(0)=="zstd-entry") {
                                require(format=="apk-zip-delta-v2")
                                val n=op.getLong(5)
                                require(n>0 && n<=size-total)
                                restoreZstdEntry(base,zip,op,out)
                                total+=n
                                continue
                            }
                            val from = when (op.getString(0)) {
                                "copy" -> original
                                "literal" -> added
                                else -> error("Invalid patch operation")
                            }
                            val offset = op.getLong(1)
                            var remaining = op.getLong(2)
                            require(offset >= 0 && remaining > 0 && offset <= from.length() &&
                                remaining <= from.length() - offset && remaining <= size - total)
                            total += remaining
                            from.seek(offset)
                            while (remaining > 0) {
                                val n = minOf(remaining, buffer.size.toLong()).toInt()
                                from.readFully(buffer, 0, n)
                                out.write(buffer, 0, n)
                                remaining -= n
                            }
                        }
                        require(total == size) { "Wrong restored size" }
                    }
                }
            }
            require(digest(result) == m.getString("target_sha256")) { "Restored APK hash mismatch" }
        }
        checkPackage(context, result)
        success = true
        return result
    } finally {
        patch.delete()
        literal.delete()
        if (!success) result.delete()
    }
}

@Composable
internal fun DeltaUpdateRow() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf<File?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            busy = true
            message = "Verifying update..."
            ready?.delete()
            ready = null
            scope.launch {
                try {
                    ready = withContext(Dispatchers.IO) { restore(context) { context.contentResolver.openInputStream(uri) } }
                    message = "Update verified. Install when ready."
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message = e.message ?: "Update failed"
                } finally { busy = false }
            }
        }
    }
    OutlinedButton(onClick = {
        busy = true
        ready?.delete()
        ready = null
        message = "Checking VPN update server..."
        scope.launch {
            try {
                ready = withContext(Dispatchers.IO) { downloadDelta(context) { status -> message = status } }
                message = "Update verified. Install when ready."
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "Download failed" }
            finally { busy = false }
        }
    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Download update (VPN)") }
    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
        Text("Import update patch")
    }
    ready?.let { apk ->
        OutlinedButton(onClick = {
            try {
                if (!context.packageManager.canRequestPackageInstalls()) {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName)))
                    message = "Allow installation if you trust this source, then tap Install again."
                } else {
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", apk)
                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            } catch (e: Exception) { message = e.message ?: "Cannot open installer" }
        }, modifier = Modifier.fillMaxWidth()) { Text("Install verified update") }
    }
    if (message.isNotEmpty()) Text(message, color = Palette.muted)
}

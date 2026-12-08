package app.concat.editor.ui.settings

import android.content.Context
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

private const val UPDATE_ROOT = "https://updates.example.invalid/concat-updates/"
private const val MAX_DOWNLOAD = 512L * 1024 * 1024

private fun <T> fetch(name: String, missing: String, use: (InputStream) -> T): T {
    require(name.matches(Regex("[a-zA-Z0-9.-]+")))
    val connection = URL(UPDATE_ROOT + name).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 8000
        connection.readTimeout = 15000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.requestMethod = "GET"
        val status = connection.responseCode
        if (status == 404) error(missing)
        require(status == 200) { "Update server returned HTTP $status" }
        return connection.inputStream.use(use)
    } finally { connection.disconnect() }
}

internal fun downloadDelta(context: Context, progress: (String) -> Unit): File {
    val base = File(context.applicationInfo.sourceDir)
    val hash = digest(base)
    val metadata = fetch("$hash.json", "No delta available for this installed version. Use the full APK if an update exists.") { input ->
        val out = java.io.ByteArrayOutputStream()
        input.copyBounded(out, 65536)
        JSONObject(out.toString("UTF-8"))
    }
    require(metadata.getString("base_sha256") == hash) { "Wrong update base" }
    val version = metadata.getString("version")
    require(version.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+"))) { "Invalid version" }
    val optimized=metadata.optJSONObject("optimized")
    if(optimized!=null) {
        try { return downloadPatch(context,version,optimized,metadata.getString("target_sha256"),progress) }
        catch(e:Exception) { progress("Binary patch could not be restored; using compatible update") }
        catch(e:LinkageError) { progress("Binary decoder unavailable; using compatible update") }
    }
    return downloadPatch(context,version,metadata,metadata.getString("target_sha256"),progress)
}

private fun downloadPatch(context:Context,version:String,metadata:JSONObject,targetSha:String,progress:(String)->Unit):File {
    val name = metadata.getString("patch")
    require(name.matches(Regex("concat-[0-9.]+-to-[0-9.]+(-v2)?\\.patch"))) { "Invalid patch name" }
    val size = metadata.getLong("size")
    require(size in 1..MAX_DOWNLOAD) { "Invalid update size" }
    progress("Downloading $version (%.2f MiB)...".format(size / 1048576.0))
    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
    val downloaded = File.createTempFile("download-", ".patch", dir)
    try {
        fetch(name, "Patch no longer available. Try again.") { input ->
            downloaded.outputStream().use { output ->
                require(input.copyBounded(output, size) == size) { "Incomplete download" }
            }
        }
        require(digest(downloaded) == metadata.getString("patch_sha256")) { "Download hash mismatch" }
        progress("Restoring and verifying APK...")
        val apk = restore(context) { downloaded.inputStream() }
        if (digest(apk) != targetSha) {
            apk.delete()
            error("Restored APK does not match update metadata")
        }
        return apk
    } finally { downloaded.delete() }
}

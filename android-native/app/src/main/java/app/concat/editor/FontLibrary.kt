package app.concat.editor

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ImportedFont(val file: File, val families: List<String>)

internal object FontLibrary {
    private val lock=Mutex()
    private fun dir(app: ConcatApplication)=File(app.mediaDir,"fonts").apply { mkdirs() }
    private fun prefs(app: ConcatApplication)=app.getSharedPreferences("concat_font_library",Context.MODE_PRIVATE)
    private fun hidden(app: ConcatApplication)=prefs(app).getStringSet("hidden",emptySet()).orEmpty().toSet()
    private fun files(app: ConcatApplication)=dir(app).listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".font") }.sortedBy { it.name }
    private fun digest(file: File): String {
        val md=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer=ByteArray(65536)
            while(true) { val n=input.read(buffer); if(n<0) break; md.update(buffer,0,n) }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    suspend fun list(app: ConcatApplication): List<ImportedFont> = withContext(Dispatchers.IO) {
        lock.withLock {
            val excluded=hidden(app)
            files(app).filter { it.name !in excluded }.mapNotNull { f ->
                try { ImportedFont(f,app.api.inspectFont(f.absolutePath).filter{it.isNotBlank()}.distinct()).takeIf{it.families.isNotEmpty()} }
                catch(e:kotlinx.coroutines.CancellationException) { throw e }
                catch(_:Exception) { null }
            }
        }
    }
    suspend fun import(app: ConcatApplication,uri: Uri): ImportedFont = withContext(Dispatchers.IO) {
        lock.withLock {
            val temporary=File.createTempFile("incoming-",".tmp",dir(app))
            try {
                val source=app.contentResolver.openInputStream(uri) ?: error("Cannot open font")
                source.use { input -> temporary.outputStream().use { output ->
                    val buffer=ByteArray(65536); var total=0L
                    while(true) {
                        val n=input.read(buffer); if(n<0) break
                        total+=n
                        require(total<=64L*1024*1024) { "Font exceeds 64 MB" }
                        output.write(buffer,0,n)
                    }
                } }
                val names=app.api.inspectFont(temporary.absolutePath).filter{it.isNotBlank()}.distinct()
                require(names.isNotEmpty()) { "No usable font family" }
                val hash=digest(temporary)
                val existing=files(app).firstOrNull { it.length()==temporary.length() && digest(it)==hash }
                val saved=existing ?: File(dir(app),hash+".font").also { require(temporary.renameTo(it)) { "Could not store font" } }
                check(prefs(app).edit().putStringSet("hidden",hidden(app)-saved.name).commit())
                ImportedFont(saved,names)
            } finally { temporary.delete() }
        }
    }
    suspend fun remove(app: ConcatApplication,font: ImportedFont) = withContext(Dispatchers.IO) {
        lock.withLock {
            // A project may reference this exact file. Hide it from the library,
            // not from the project's renderer; never remove project dependencies.
            require(font.file.parentFile==dir(app))
            check(prefs(app).edit().putStringSet("hidden",hidden(app)+font.file.name).commit())
        }
    }
}

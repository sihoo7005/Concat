package app.concat.editor.ui.settings

import com.github.luben.zstd.ZstdInputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipFile
import org.json.JSONArray

private const val MAX_ENTRY=128L*1024*1024

/** Rebuild exactly one APK ZIP payload using a bounded raw dictionary.
 * Do not rewrite the ZIP or its signing block. Any mismatch is rejected by
 * the caller's whole-APK SHA-256 and signer check.
 */
internal fun restoreZstdEntry(base:File,patch:ZipFile,op:JSONArray,out:OutputStream) {
    require(op.length()==7)
    val name=op.getString(1)
    val member=op.getString(2)
    val oldSize=op.getLong(3)
    val newSize=op.getLong(4)
    val compressedSize=op.getLong(5)
    val method=op.getInt(6)
    require(member.matches(Regex("entry-[0-9]+\\.zst")))
    require(oldSize in 1..MAX_ENTRY && newSize in 1..MAX_ENTRY && compressedSize in 1..MAX_ENTRY && method in setOf(0,8))
    val reference=ByteArray(oldSize.toInt())
    ZipFile(base).use { zip ->
        val entry=zip.getEntry(name) ?: error("Missing reference entry")
        require(entry.size==oldSize)
        DataInputStream(zip.getInputStream(entry)).use { input ->
            input.readFully(reference)
            require(input.read()==-1)
        }
    }
    val entry=patch.getEntry(member) ?: error("Missing binary patch")
    require(entry.size in 1..MAX_ENTRY)
    var written=0L
    val bounded=object:OutputStream() {
        override fun write(b:Int) { require(written<compressedSize); out.write(b);written++ }
        override fun write(b:ByteArray,off:Int,len:Int) {
            require(len.toLong()<=compressedSize-written)
            out.write(b,off,len);written+=len.toLong()
        }
        override fun close() {}
    }
    patch.getInputStream(entry).use { compressed ->
        ZstdInputStream(compressed).use { decoded ->
            decoded.setLongMax(28)
            decoded.setDict(reference)
            if(method==0) {
                require(decoded.copyBounded(bounded,newSize)==newSize)
            } else {
                val deflater=Deflater(6,true)
                try {
                    val stream=DeflaterOutputStream(bounded,deflater,65536)
                    require(decoded.copyBounded(stream,newSize)==newSize)
                    stream.finish()
                } finally { deflater.end() }
            }
        }
    }
    require(written==compressedSize) { "Device recompression differs; use legacy patch" }
}

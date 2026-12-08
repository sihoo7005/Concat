package app.concat.editor

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.sqrt
import app.concat.editor.api.Clip

internal fun Clip.sourceTime(at: Double): Double {
    val map = sourceTimeMap ?: error("Audio time map unavailable")
    require(map.length() >= 2)
    for (i in 1 until map.length()) {
        val a = map.getJSONObject(i-1); val b = map.getJSONObject(i)
        val x = a.getDouble("at"); val end = b.getDouble("at")
        if (at >= x-0.000001 && at <= end+0.000001) {
            val width = end-x
            require(width > 0)
            val u = ((at-x)/width).coerceIn(0.0,1.0)
            val s = a.getDouble("source"); val e = b.getDouble("source")
            if (!b.has("leave")) return s+(e-s)*u
            val u2=u*u; val u3=u2*u
            return (2*u3-3*u2+1)*s+(u3-2*u2+u)*width*b.getDouble("leave")+(-2*u3+3*u2)*e+(u3-u2)*width*b.getDouble("arrive")
        }
    }
    error("Audio time outside supported map")
}

private const val SAMPLE_RATE = 16000
private const val MAX_SECONDS = 5.0

/** Decode only the requested source interval; no temporary media or arbitrary remote paths. */
internal suspend fun readMcpAudio(file: String, from: Double, to: Double, timelineDuration: Double, sourceAt: (Double) -> Double): JSONObject {
    require(from.isFinite() && to.isFinite() && from >= 0 && to > from && to-from <= MAX_SECONDS+0.000001) {
        "Request at most 5 source seconds"
    }
    val begin = (from*1000000).toLong()
    val finish = (to*1000000).toLong()
    val n = ceil((to-from)*SAMPLE_RATE).toInt().coerceIn(1, SAMPLE_RATE*5)
    val sums = LongArray(n)
    val counts = IntArray(n)
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(file)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: error("Media has no audio track")
        val format = extractor.getTrackFormat(track)
        extractor.selectTrack(track)
        extractor.seekTo(begin,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME) ?: error("No audio MIME"))
        codec = decoder
        format.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT)
        decoder.configure(format,null,null,0)
        decoder.start()
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var inputDone = false
        var outputDone = false
        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime()+15000
        while (!outputDone) {
            currentCoroutineContext().ensureActive()
            require(SystemClock.elapsedRealtime()<deadline) { "Audio decoding timed out" }
            if (!inputDone) {
                val i = decoder.dequeueInputBuffer(5000)
                if (i >= 0) {
                    val b = decoder.getInputBuffer(i) ?: error("No audio input buffer")
                    b.clear()
                    val t = extractor.sampleTime
                    val size = if (t < 0 || t >= finish+250000) -1 else extractor.readSampleData(b,0)
                    if (size < 0) {
                        decoder.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(i,0,size,t,0)
                        extractor.advance()
                    }
                }
            }
            when (val i = decoder.dequeueOutputBuffer(info,5000)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = decoder.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    require(!f.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT) { "Decoder did not return PCM16" }
                }
                else -> if (i >= 0) {
                    try {
                        require(rate in 8000..192000 && channels in 1..8) { "Unsupported audio format" }
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val b = decoder.getOutputBuffer(i)?.duplicate()?.order(ByteOrder.LITTLE_ENDIAN)
                                ?: error("No decoded audio")
                            require(info.offset >= 0 && info.size <= b.capacity()-info.offset)
                            b.position(info.offset)
                            b.limit(info.offset+info.size)
                            val frames = info.size/(2*channels)
                            for (f in 0 until frames) {
                                var mono = 0
                                repeat(channels) { mono += b.short.toInt() }
                                val t = info.presentationTimeUs + f.toLong()*1000000/rate
                                if (t < begin || t >= finish) continue
                                val index = ((t-begin)*SAMPLE_RATE/1000000).toInt()
                                if (index in counts.indices) {
                                    sums[index] += (mono/channels).toLong()
                                    counts[index]++
                                }
                            }
                            if (info.presentationTimeUs+frames.toLong()*1000000/rate >= finish) outputDone = true
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    } finally { decoder.releaseOutputBuffer(i,false) }
                }
            }
        }
    } finally {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        extractor.release()
    }
    val covered = counts.count { it > 0 }
    require(covered >= n/3 && covered>0) { "Requested interval has insufficient decoded audio" }
    // At source rates below 16 kHz, fill isolated resampling gaps, not missing long intervals.
    val sourceSamples = ShortArray(n) { i ->
        if (counts[i]>0) (sums[i]/counts[i]).toShort()
        else if (i>0 && i+1<n && counts[i-1]>0 && counts[i+1]>0)
            ((sums[i-1]/counts[i-1]+sums[i+1]/counts[i+1])/2).toShort()
        else 0
    }
    val samples = ShortArray(ceil(timelineDuration*SAMPLE_RATE).toInt()) { i ->
        val index = ((sourceAt(i.toDouble()/SAMPLE_RATE)-from)*SAMPLE_RATE).toInt().coerceIn(0,n-1)
        sourceSamples[index]
    }
    val outputCount = samples.size
    val wave = ByteBuffer.allocate(44+outputCount*2).order(ByteOrder.LITTLE_ENDIAN)
    wave.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36+outputCount*2)
    wave.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
    wave.putShort(1.toShort()).putShort(1.toShort()).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE*2)
    wave.putShort(2.toShort()).putShort(16.toShort()).put("data".toByteArray(Charsets.US_ASCII)).putInt(outputCount*2)
    samples.forEach { wave.putShort(it) }
    val levels = JSONArray()
    val step = SAMPLE_RATE/50
    for (start in 0 until outputCount step step) {
        val end = minOf(outputCount,start+step)
        var energy = 0.0
        for (i in start until end) { val v = samples[i].toDouble()/32768; energy += v*v }
        val rms = sqrt(energy/(end-start))
        val db = 20*ln(rms.coerceAtLeast(0.000001))/ln(10.0)
        levels.put(kotlin.math.round(db*10)/10)
    }
    return JSONObject().put("data",Base64.encodeToString(wave.array(),Base64.NO_WRAP))
        .put("sampleRate",SAMPLE_RATE).put("sourceStart",from).put("sourceEnd",to)
        .put("decodedCoverage",covered.toDouble()/n).put("levelStepSeconds",0.02)
        .put("rmsDbfs",levels)
}

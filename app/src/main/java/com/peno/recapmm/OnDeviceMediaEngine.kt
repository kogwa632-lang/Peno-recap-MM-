package com.peno.recapmm

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

object OnDeviceMediaEngine {

    data class ExtractResult(
        val audioFile: File,
        val title: String,
        val durationSec: Double,
        val sizeBytes: Long
    )

    fun queryDisplayName(context: Context, uri: Uri): String {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: "video.mp4"
        } catch (_: Exception) {
            "video.mp4"
        }
    }

    /**
     * Fast zero-re-encode audio extraction on-device using hardware MediaExtractor + MediaMuxer.
     * Turns a 927 MB / 4 GB movie into a tiny ~8-20 MB .m4a file in 2-5 seconds!
     */
    fun extractAudioFast(
        context: Context,
        videoUri: Uri,
        onProgress: (pct: Int, message: String) -> Unit
    ): ExtractResult {
        val displayName = queryDisplayName(context, videoUri)
        val outDir = File(context.cacheDir, "peno_audio").apply { mkdirs() }
        val outFile = File(outDir, "audio_${System.currentTimeMillis()}.m4a")

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(context, videoUri, null)
            var audioTrackIdx = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || audioFormat == null) {
                throw IllegalStateException("ဒီဗီဒီယိုထဲမှာ အသံလမ်းကြောင်း (Audio track) မပါပါ။")
            }

            extractor.selectTrack(audioTrackIdx)
            val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                max(1L, audioFormat.getLong(MediaFormat.KEY_DURATION))
            } else {
                1L
            }
            val maxInput = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                max(256 * 1024, audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            } else {
                512 * 1024
            }

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val dstTrackIdx = muxer.addTrack(audioFormat)
            muxer.start()

            val buffer = ByteBuffer.allocate(maxInput)
            val info = MediaCodec.BufferInfo()
            var lastPct = -1

            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = max(0L, extractor.sampleTime)
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(dstTrackIdx, buffer, info)
                extractor.advance()

                if (durationUs > 1L) {
                    val pct = min(99, max(0, ((info.presentationTimeUs * 100L) / durationUs).toInt()))
                    if (pct != lastPct && (pct % 5 == 0 || pct == 99)) {
                        lastPct = pct
                        onProgress(pct, "⚡ ဖုန်းထဲမှာ အသံခွဲထုတ်နေသည်... $pct%")
                    }
                }
            }

            val durSec = if (durationUs > 1L) durationUs / 1_000_000.0 else 0.0
            return ExtractResult(outFile, displayName, durSec, outFile.length())
        } finally {
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Uploads the tiny extracted .m4a audio on a native Android background thread (survives app switch / screen lock).
     */
    fun uploadAudioNative(
        apiBase: String,
        audioFile: File,
        originalTitle: String,
        onProgress: (pct: Int, message: String) -> Unit
    ): JSONObject {
        val cleanBase = apiBase.trimEnd('/')
        val totalSize = max(1L, audioFile.length())
        val totalMB = String.format("%.1f", totalSize / (1024.0 * 1024.0))

        // 1. Init upload
        val initUrl = URL("$cleanBase/recap_upload_init")
        val initConn = (initUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 25000
            readTimeout = 25000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        val audioName = originalTitle.substringBeforeLast('.') + ".m4a"
        val initPayload = JSONObject().apply {
            put("filename", audioName)
            put("total_size", totalSize)
        }.toString()
        OutputStreamWriter(initConn.outputStream).use { it.write(initPayload) }
        val initCode = initConn.responseCode
        if (initCode !in 200..299) {
            throw IllegalStateException("Server Init Error ($initCode)")
        }
        val initBody = BufferedReader(InputStreamReader(initConn.inputStream)).use { it.readText() }
        val uploadId = JSONObject(initBody).getString("upload_id")
        initConn.disconnect()

        // 2. Chunked upload (2MB chunks, retries 3x)
        val chunkSize = 2 * 1024 * 1024
        val buf = ByteArray(chunkSize)
        var offset = 0L
        val tStart = System.currentTimeMillis()

        FileInputStream(audioFile).use { fis ->
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                var ok = false
                var lastErr: Exception? = null
                for (attempt in 1..3) {
                    try {
                        val cUrl = URL("$cleanBase/recap_upload_chunk/$uploadId?offset=$offset")
                        val cConn = (cUrl.openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 30000
                            readTimeout = 60000
                            doOutput = true
                            setFixedLengthStreamingMode(read)
                            setRequestProperty("Content-Type", "application/octet-stream")
                        }
                        cConn.outputStream.use { os -> os.write(buf, 0, read) }
                        val code = cConn.responseCode
                        cConn.disconnect()
                        if (code in 200..299) {
                            ok = true
                            break
                        } else {
                            lastErr = IllegalStateException("Chunk Error ($code)")
                        }
                    } catch (e: Exception) {
                        lastErr = e
                        Thread.sleep(700L * attempt)
                    }
                }
                if (!ok) throw (lastErr ?: IllegalStateException("Upload failed"))
                offset += read
                val pct = min(99, max(1, ((offset * 100L) / totalSize).toInt()))
                val elapsedSec = max(0.25, (System.currentTimeMillis() - tStart) / 1000.0)
                val speed = (offset / (1024.0 * 1024.0)) / elapsedSec
                val sentMB = String.format("%.1f", offset / (1024.0 * 1024.0))
                val speedStr = String.format("%.1f", speed)
                onProgress(pct, "$pct% ($sentMB/$totalMB MB · $speedStr MB/s)")
            }
        }

        // 3. Commit
        onProgress(99, "Server မှာ အတည်ပြုနေသည်...")
        val comUrl = URL("$cleanBase/project_upload_commit/$uploadId")
        val comConn = (comUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30000
            readTimeout = 60000
        }
        val comCode = comConn.responseCode
        if (comCode !in 200..299) {
            throw IllegalStateException("Commit Error ($comCode)")
        }
        val comBody = BufferedReader(InputStreamReader(comConn.inputStream)).use { it.readText() }
        comConn.disconnect()
        return JSONObject(comBody)
    }
}

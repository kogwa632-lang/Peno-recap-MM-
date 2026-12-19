package com.peno.recapmm

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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
            } else 1L
            val maxInput = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                max(256 * 1024, audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            } else 512 * 1024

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

    fun uploadAudioNative(
        apiBase: String,
        audioFile: File,
        originalTitle: String,
        onProgress: (pct: Int, message: String) -> Unit
    ): JSONObject {
        val cleanBase = apiBase.trimEnd('/')
        val totalSize = max(1L, audioFile.length())
        val totalMB = String.format("%.1f", totalSize / (1024.0 * 1024.0))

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
        if (initCode !in 200..299) throw IllegalStateException("Server Init Error ($initCode)")
        val initBody = BufferedReader(InputStreamReader(initConn.inputStream)).use { it.readText() }
        val uploadId = JSONObject(initBody).getString("upload_id")
        initConn.disconnect()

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

        onProgress(99, "Server မှာ အတည်ပြုနေသည်...")
        val comUrl = URL("$cleanBase/project_upload_commit/$uploadId")
        val comConn = (comUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30000
            readTimeout = 60000
        }
        val comCode = comConn.responseCode
        if (comCode !in 200..299) throw IllegalStateException("Commit Error ($comCode)")
        val comBody = BufferedReader(InputStreamReader(comConn.inputStream)).use { it.readText() }
        comConn.disconnect()
        return JSONObject(comBody)
    }

    /**
     * Phase 2: Downloads tiny Burmese AAC voiceover (~2-8MB) and muxes it directly onto
     * the original 927MB / 4GB local video inside the phone using hardware MediaMuxer!
     * Saves result cleanly to Movies/PENO/ with ZERO video upload and ZERO quality loss.
     */
    fun muxLocalVideoWithServerAudio(
        context: Context,
        localVideoUri: Uri,
        apiBase: String,
        projectId: String,
        outBaseName: String,
        onProgress: (pct: Int, message: String) -> Unit
    ): String {
        val cleanBase = apiBase.trimEnd('/')
        val tmpDir = File(context.cacheDir, "peno_export").apply { mkdirs() }
        val tmpAac = File(tmpDir, "voice_${projectId}.m4a")
        val tmpOut = File(tmpDir, "out_${System.currentTimeMillis()}.mp4")

        onProgress(5, "⬇️ မြန်မာအသံဖိုင် ဒေါင်းနေသည်...")
        val conn = (URL("$cleanBase/project_audio_aac/$projectId").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 30000
            readTimeout = 90000
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            throw IllegalStateException("အသံဖိုင် မရသေးပါ ($code) — Voice Tab မှာ အသံအရင်ထုတ်ပါ")
        }
        conn.inputStream.use { ins ->
            FileOutputStream(tmpAac).use { fos ->
                ins.copyTo(fos, 64 * 1024)
            }
        }
        conn.disconnect()

        onProgress(20, "⚡ ဖုန်းထဲမှာ ဗီဒီယိုနဲ့ မြန်မာအသံ ပေါင်းထုတ်နေသည်...")
        val vidExt = MediaExtractor()
        val audExt = MediaExtractor()
        var muxer: MediaMuxer? = null

        try {
            vidExt.setDataSource(context, localVideoUri, null)
            var vTrack = -1
            var vFmt: MediaFormat? = null
            for (i in 0 until vidExt.trackCount) {
                val f = vidExt.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                    vTrack = i; vFmt = f; break
                }
            }
            if (vTrack < 0 || vFmt == null) throw IllegalStateException("မူလဗီဒီယို track မတွေ့ပါ။")

            audExt.setDataSource(tmpAac.absolutePath)
            var aTrack = -1
            var aFmt: MediaFormat? = null
            for (i in 0 until audExt.trackCount) {
                val f = audExt.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    aTrack = i; aFmt = f; break
                }
            }
            if (aTrack < 0 || aFmt == null) throw IllegalStateException("မြန်မာအသံ track မတွေ့ပါ။")

            vidExt.selectTrack(vTrack)
            audExt.selectTrack(aTrack)

            val vDurUs = if (vFmt.containsKey(MediaFormat.KEY_DURATION)) max(1L, vFmt.getLong(MediaFormat.KEY_DURATION)) else 1L
            val aDurUs = if (aFmt.containsKey(MediaFormat.KEY_DURATION)) max(1L, aFmt.getLong(MediaFormat.KEY_DURATION)) else 1L
            val maxBuf = max(
                if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 1024 * 1024,
                1024 * 1024
            )

            muxer = MediaMuxer(tmpOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outV = muxer.addTrack(vFmt)
            val outA = muxer.addTrack(aFmt)
            muxer.start()

            val buf = ByteBuffer.allocate(maxBuf)
            val info = MediaCodec.BufferInfo()
            var lastPct = 20

            // Copy video track (lossless, super fast)
            while (true) {
                val sz = vidExt.readSampleData(buf, 0)
                if (sz < 0) break
                info.offset = 0
                info.size = sz
                info.presentationTimeUs = max(0L, vidExt.sampleTime)
                info.flags = vidExt.sampleFlags
                muxer.writeSampleData(outV, buf, info)
                vidExt.advance()
                if (vDurUs > 1L) {
                    val p = 20 + min(60, ((info.presentationTimeUs * 60L) / vDurUs).toInt())
                    if (p >= lastPct + 5) {
                        lastPct = p
                        onProgress(p, "⚡ ဗီဒီယို ပေါင်းထုတ်နေသည်... $p%")
                    }
                }
            }

            // Copy Burmese AAC audio track
            onProgress(85, "🎙️ မြန်မာအသံ ထည့်သွင်းနေသည်...")
            while (true) {
                val sz = audExt.readSampleData(buf, 0)
                if (sz < 0) break
                info.offset = 0
                info.size = sz
                info.presentationTimeUs = max(0L, audExt.sampleTime)
                info.flags = audExt.sampleFlags
                muxer.writeSampleData(outA, buf, info)
                audExt.advance()
                if (aDurUs > 1L && info.presentationTimeUs > vDurUs) break
            }
        } finally {
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { vidExt.release() } catch (_: Exception) {}
            try { audExt.release() } catch (_: Exception) {}
        }

        onProgress(95, "💾 Gallery (Movies/PENO) မှာ သိမ်းနေသည်...")
        val safeName = outBaseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32).ifBlank { "recap" }
        val finalName = "PENO_${safeName}_${System.currentTimeMillis()}.mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, finalName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/PENO")
            }
            val destUri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Gallery မှာ သိမ်းမရပါ။")
            context.contentResolver.openOutputStream(destUri)?.use { os ->
                FileInputStream(tmpOut).use { fis -> fis.copyTo(os, 64 * 1024) }
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "PENO").apply { mkdirs() }
            val dest = File(dir, finalName)
            tmpOut.copyTo(dest, overwrite = true)
        }

        try { tmpAac.delete() } catch (_: Exception) {}
        try { tmpOut.delete() } catch (_: Exception) {}
        return finalName
    }
}

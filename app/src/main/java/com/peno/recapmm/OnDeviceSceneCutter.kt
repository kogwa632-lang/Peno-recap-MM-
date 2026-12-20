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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

object OnDeviceSceneCutter {

    private const val PREF_NAME = "peno_vault_exports"
    private const val PREF_KEY = "items_json"

    data class SceneWindow(val startUs: Long, val endUs: Long)

    data class VaultResult(
        val exportId: String,
        val fileName: String,
        val file: File,
        val durationSec: Double,
        val sizeBytes: Long
    )

    private fun vaultDir(context: Context): File {
        val d = File(context.filesDir, "peno_exports")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun sanitizeName(name: String): String {
        val clean = name.replace(Regex("[^a-zA-Z0-9_\\- ]"), "").trim().replace(Regex("\\s+"), "_")
        return if (clean.isBlank()) "peno_recap" else clean.take(40)
    }

    private fun loadVaultArray(context: Context): JSONArray {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(PREF_KEY, "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    private fun saveVaultArray(context: Context, arr: JSONArray) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(PREF_KEY, arr.toString()).apply()
    }

    fun getVaultFile(context: Context, exportId: String): File? {
        val arr = loadVaultArray(context)
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == exportId) {
                val f = File(obj.optString("path"))
                return if (f.exists()) f else null
            }
        }
        return null
    }

    fun listVaultJson(context: Context, server: LocalVideoServer?): String {
        val arr = loadVaultArray(context)
        val out = JSONArray()
        val kept = JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val path = obj.optString("path")
            val f = File(path)
            if (!f.exists() || f.length() <= 0L) continue
            kept.put(obj)
            val copy = JSONObject(obj.toString())
            val id = obj.optString("id")
            copy.put("stream_url", server?.getStreamUrl("vault:$id") ?: "")
            copy.put("size_mb", String.format("%.1f", f.length() / (1024.0 * 1024.0)))
            out.put(copy)
        }
        if (kept.length() != arr.length()) saveVaultArray(context, kept)
        return out.toString()
    }

    fun deleteVaultExport(context: Context, exportId: String): Boolean {
        val arr = loadVaultArray(context)
        val kept = JSONArray()
        var deleted = false
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == exportId) {
                try { File(obj.optString("path")).delete() } catch (_: Exception) {}
                deleted = true
            } else {
                kept.put(obj)
            }
        }
        saveVaultArray(context, kept)
        return deleted
    }

    fun saveVaultToGallery(context: Context, exportId: String): String {
        val arr = loadVaultArray(context)
        var target: JSONObject? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == exportId) { target = obj; break }
        }
        if (target == null) throw RuntimeException("App ထဲမှာ ဗီဒီယို မတွေ့ပါ။")
        val srcFile = File(target.optString("path"))
        if (!srcFile.exists()) throw RuntimeException("Export ဖိုင် ပျောက်နေပါသည်။")
        val fileName = target.optString("file_name").ifBlank { "peno_recap_${System.currentTimeMillis()}.mp4" }

        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/PENO")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val outUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw RuntimeException("Gallery ထဲ Save မရပါ။")
            resolver.openOutputStream(outUri)?.use { out ->
                FileInputStream(srcFile).use { inp -> inp.copyTo(out, 64 * 1024) }
            } ?: throw RuntimeException("Output stream ဖွင့်မရပါ။")
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(outUri, values, null, null)
            return "Movies/PENO/$fileName"
        } else {
            val pubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "PENO")
            if (!pubDir.exists()) pubDir.mkdirs()
            val dst = File(pubDir, fileName)
            FileInputStream(srcFile).use { inp -> FileOutputStream(dst).use { out -> inp.copyTo(out, 64 * 1024) } }
            return "Movies/PENO/$fileName"
        }
    }

    private fun downloadAudioAac(
        context: Context,
        apiBase: String,
        projectId: String,
        onProgress: (Int, String) -> Unit
    ): File {
        val urlStr = apiBase.trimEnd('/') + "/project_audio_aac/" + Uri.encode(projectId)
        val outFile = File(context.cacheDir, "peno_voice_${sanitizeName(projectId)}.m4a")
        if (outFile.exists()) outFile.delete()
        onProgress(5, "⬇ မြန်မာအသံဖိုင် ဒေါင်းနေသည်...")
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30000
            readTimeout = 180000
            requestMethod = "GET"
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw RuntimeException("အသံဖိုင် ဒေါင်းမရပါ (HTTP $code)")
            }
            val total = conn.contentLengthLong.coerceAtLeast(1L)
            var got = 0L
            conn.inputStream.use { inp ->
                FileOutputStream(outFile).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (total > 1000L) {
                            val pct = (5 + ((got * 20L) / total)).toInt().coerceIn(5, 25)
                            onProgress(pct, "⬇ အသံဖိုင် ဒေါင်းနေသည်... ${pct}%")
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        if (!outFile.exists() || outFile.length() < 1000L) {
            throw RuntimeException("အသံဖိုင် ဗလာဖြစ်နေပါသည်။")
        }
        return outFile
    }

    private fun findTrackIndex(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private fun parseScenes(scenesJson: String, videoDurUs: Long): List<SceneWindow> {
        val list = mutableListOf<SceneWindow>()
        // Safety guard against opening studio logos & end credits on full movies
        val introSkipUs = if (videoDurUs > 600_000_000L) 35_000_000L else 0L
        val outroLimitUs = if (videoDurUs > 600_000_000L) videoDurUs - 90_000_000L else videoDurUs
        val safeMin = introSkipUs.coerceAtMost(max(0L, videoDurUs - 5_000_000L))
        val safeMax = outroLimitUs.coerceAtLeast(safeMin + 3_000_000L).coerceAtMost(videoDurUs)

        try {
            val arr = JSONArray(scenesJson)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val stUs = (obj.optDouble("start", 0.0) * 1_000_000.0).toLong()
                val enUs = (obj.optDouble("end", 0.0) * 1_000_000.0).toLong()
                val s = stUs.coerceIn(safeMin, max(safeMin, safeMax - 2_000_000L))
                val e = max(s + 3_500_000L, enUs).coerceAtMost(safeMax)
                if (e > s + 1_000_000L) list.add(SceneWindow(s, e))
            }
        } catch (_: Exception) {}

        if (list.isEmpty()) {
            val count = 40
            val span = max(1_000_000L, safeMax - safeMin)
            val step = span / count
            for (i in 0 until count) {
                val s = safeMin + i * step
                val e = min(safeMax, s + min(step, 5_000_000L))
                if (e > s + 1_000_000L) list.add(SceneWindow(s, e))
            }
        }
        return list
    }

    fun cutAndMuxToVault(
        context: Context,
        videoUri: Uri,
        apiBase: String,
        projectId: String,
        title: String,
        scenesJson: String,
        onProgress: (Int, String) -> Unit
    ): VaultResult {
        val voiceFile = downloadAudioAac(context, apiBase, projectId, onProgress)
        val audioExt = MediaExtractor()
        val videoExt = MediaExtractor()
        var muxer: MediaMuxer? = null

        val exportId = "exp_${System.currentTimeMillis()}"
        val fileName = "${sanitizeName(title)}_recap_${System.currentTimeMillis()}.mp4"
        val outFile = File(vaultDir(context), fileName)

        try {
            onProgress(28, "✂ Scene များ တွက်ချက်နေသည်...")
            audioExt.setDataSource(voiceFile.absolutePath)
            val aIdx = findTrackIndex(audioExt, "audio/")
            if (aIdx < 0) throw RuntimeException("Voiceover audio track မတွေ့ပါ။")
            val aFmt = audioExt.getTrackFormat(aIdx)
            val audioDurUs = if (aFmt.containsKey(MediaFormat.KEY_DURATION)) aFmt.getLong(MediaFormat.KEY_DURATION) else 0L
            if (audioDurUs <= 0L) throw RuntimeException("Voiceover duration မဖတ်နိုင်ပါ။")

            videoExt.setDataSource(context, videoUri, null)
            val vIdx = findTrackIndex(videoExt, "video/")
            if (vIdx < 0) throw RuntimeException("မူရင်း ဗီဒီယို track မတွေ့ပါ။")
            val vFmt = videoExt.getTrackFormat(vIdx)
            val videoDurUs = if (vFmt.containsKey(MediaFormat.KEY_DURATION)) vFmt.getLong(MediaFormat.KEY_DURATION) else audioDurUs

            val scenes = parseScenes(scenesJson, videoDurUs)
            val targetClipCount = scenes.size.coerceAtLeast(1)
            val perSceneUs = (audioDurUs / targetClipCount).coerceIn(3_000_000L, 18_000_000L)
            // Keep individual visual cuts short (Fair-Use friendly: ~4.0 sec per shot)
            val maxShotUs = 4_500_000L

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVTrack = muxer.addTrack(vFmt)
            val outATrack = muxer.addTrack(aFmt)
            muxer.start()

            val bufSize = if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(256 * 1024, 4 * 1024 * 1024)
            } else {
                2 * 1024 * 1024
            }
            val buffer = ByteBuffer.allocateDirect(bufSize)
            val info = MediaCodec.BufferInfo()

            // 1. Copy cut video shots matching recap scene timestamps
            videoExt.selectTrack(vIdx)
            var outVideoPtsUs = 0L
            var sceneCursor = 0
            var lastReportedPct = 28

            while (outVideoPtsUs < audioDurUs) {
                val sc = scenes[sceneCursor % scenes.size]
                val passRound = sceneCursor / scenes.size
                sceneCursor++

                var remainingForScene = min(perSceneUs, audioDurUs - outVideoPtsUs)
                var shotOffset = (passRound * 5_000_000L) % max(1_000_000L, (sc.endUs - sc.startUs))

                while (remainingForScene > 250_000L && outVideoPtsUs < audioDurUs) {
                    val shotTargetUs = min(maxShotUs, remainingForScene)
                    val seekTargetUs = (sc.startUs + shotOffset).coerceIn(sc.startUs, max(sc.startUs, sc.endUs - 1_000_000L))
                    shotOffset = (shotOffset + 5_500_000L) % max(1_000_000L, (sc.endUs - sc.startUs))

                    videoExt.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var firstSampleUs = -1L
                    var lastRelUs = 0L

                    while (true) {
                        val sampleSize = videoExt.readSampleData(buffer, 0)
                        if (sampleSize < 0) break
                        val st = videoExt.sampleTime
                        if (st < 0) break
                        if (firstSampleUs < 0L) {
                            firstSampleUs = st
                        }
                        val relUs = max(0L, st - firstSampleUs)
                        if (relUs >= shotTargetUs) break

                        info.offset = 0
                        info.size = sampleSize
                        info.presentationTimeUs = outVideoPtsUs + relUs
                        val flags = videoExt.sampleFlags
                        info.flags = if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxer.writeSampleData(outVTrack, buffer, info)
                        lastRelUs = relUs
                        videoExt.advance()
                    }

                    val stepUs = max(33_333L, lastRelUs + 33_333L)
                    outVideoPtsUs += stepUs
                    remainingForScene -= stepUs

                    val pct = (30 + ((outVideoPtsUs * 50L) / audioDurUs)).toInt().coerceIn(30, 80)
                    if (pct >= lastReportedPct + 4) {
                        lastReportedPct = pct
                        onProgress(pct, "✂ Scene ဖြတ်ဆက်နေသည်... ${pct}%")
                    }
                    if (lastRelUs <= 0L) break
                }
            }

            // 2. Copy voiceover audio track (original movie audio is completely excluded!)
            onProgress(82, "🎙️ မြန်မာအသံ ပေါင်းထည့်နေသည်...")
            audioExt.selectTrack(aIdx)
            val aBuf = ByteBuffer.allocateDirect(128 * 1024)
            val aInfo = MediaCodec.BufferInfo()
            while (true) {
                val sz = audioExt.readSampleData(aBuf, 0)
                if (sz < 0) break
                aInfo.offset = 0
                aInfo.size = sz
                aInfo.presentationTimeUs = max(0L, audioExt.sampleTime)
                aInfo.flags = audioExt.sampleFlags
                muxer.writeSampleData(outATrack, aBuf, aInfo)
                audioExt.advance()
            }

            onProgress(96, "💾 App ထဲက မှတ်တမ်းတွင် သိမ်းနေသည်...")
            muxer.stop()
            muxer.release()
            muxer = null

            val arr = loadVaultArray(context)
            val meta = JSONObject().apply {
                put("id", exportId)
                put("file_name", fileName)
                put("path", outFile.absolutePath)
                put("title", title)
                put("duration", audioDurUs / 1_000_000.0)
                put("size_bytes", outFile.length())
                put("created_at", System.currentTimeMillis())
            }
            val next = JSONArray()
            next.put(meta)
            for (i in 0 until arr.length()) next.put(arr.get(i))
            saveVaultArray(context, next)

            return VaultResult(exportId, fileName, outFile, audioDurUs / 1_000_000.0, outFile.length())
        } finally {
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExt.release() } catch (_: Exception) {}
            try { audioExt.release() } catch (_: Exception) {}
            try { voiceFile.delete() } catch (_: Exception) {}
        }
    }
}

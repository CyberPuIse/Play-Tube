package com.play.tube.download

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File

/**
 * Joins a video-only file and an audio-only file into ONE file without re-encoding
 * (FFmpeg `-c copy`). Works on any codec pair: H.264/AV1 + AAC -> .mp4,
 * VP9/AV1 + Opus -> .webm, everything else -> .mkv.
 *
 * Blocking: call from a background thread only.
 */
object AvMerger {
    private const val TAG = "AvMerger"

    /** Returns the finished file (MP4 whenever possible, MKV otherwise) or null on failure. */
    fun mergeBlocking(video: File, audio: File, outBase: File): File? {
        val ext = containerFor(trackMime(video, "video/"), trackMime(audio, "audio/"))
        // MP4 whenever the codecs fit; if FFmpeg refuses (rare), MKV takes everything.
        return attempt(video, audio, outBase, ext) ?: if (ext != "mkv") attempt(video, audio, outBase, "mkv") else null
    }

    private fun attempt(video: File, audio: File, outBase: File, ext: String): File? {
        var part: File? = null
        return try {
            val output = File(outBase.parentFile, "${outBase.nameWithoutExtension}.$ext")
            val temp = File(output.parentFile, "${output.nameWithoutExtension}.part.$ext")
            part = temp
            temp.delete()
            val args = buildList {
                addAll(listOf("-hide_banner", "-nostdin", "-y"))
                addAll(listOf("-i", video.absolutePath, "-i", audio.absolutePath))
                addAll(listOf("-map", "0:v:0", "-map", "1:a:0", "-c", "copy", "-strict", "-2"))
                if (ext == "mp4") addAll(listOf("-movflags", "+faststart"))
                addAll(listOf("-f", if (ext == "mkv") "matroska" else ext))
                add(temp.absolutePath)
            }.toTypedArray()
            val session = FFmpegKit.executeWithArguments(args)
            if (ReturnCode.isSuccess(session.returnCode) && temp.length() > 0L) {
                output.delete()
                if (temp.renameTo(output)) output else null
            } else {
                Log.w(TAG, "FFmpeg failed rc=${session.returnCode}\n${session.allLogsAsString}")
                temp.delete()
                null
            }
        } catch (t: Throwable) {
            // Throwable on purpose: UnsatisfiedLinkError / NoClassDefFoundError must not crash the app.
            Log.w(TAG, "FFmpeg unavailable", t)
            part?.delete()
            null
        }
    }

    private fun containerFor(video: String, audio: String): String {
        // Always MP4 when it can hold the codecs (H.264 / H.265 / AV1 / VP9 + AAC / Opus).
        val mp4Video = video == "video/avc" || video == "video/hevc" || video == "video/av01" ||
            video == "video/x-vnd.on2.vp9"
        val mp4Audio = audio == "audio/mp4a-latm" || audio == "audio/opus"
        return if (mp4Video && mp4Audio) "mp4" else "mkv"
    }

    private fun trackMime(file: File, prefix: String): String {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith(prefix)) return mime
            }
        } catch (_: Exception) {
            // Device cannot parse this file: MKV accepts all of these codecs.
        } finally {
            extractor.release()
        }
        return "unknown"
    }
}

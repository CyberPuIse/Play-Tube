package com.play.tube.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.play.tube.R
import com.play.tube.data.YtRepository
import com.play.tube.playback.QueueEntry
import com.play.tube.playback.StreamCatalog
import com.play.tube.ui.player.DownloadSheet
import kotlinx.coroutines.launch

/**
 * Receives a video link shared from another app (Share -> PlayTube) or opened
 * from a web link and goes straight to the download picker: no player, no
 * home screen, just the quality list over whatever app the link came from.
 */
class ShareReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = extractUrl(intent)
        if (url == null) {
            Toast.makeText(this, R.string.share_no_link, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        Toast.makeText(this, R.string.share_loading, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val pair = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val info = YtRepository.streamInfo(url)
                val entry = QueueEntry(
                    url = url,
                    title = info.name.orEmpty(),
                    uploader = info.uploaderName.orEmpty(),
                    thumbnailUrl = info.thumbnails.firstOrNull()?.url.orEmpty(),
                    durationSec = info.duration
                )
                entry to StreamCatalog(info)
            } }.getOrNull()
            if (pair == null) {
                Toast.makeText(this@ShareReceiverActivity, R.string.share_failed, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            val sheet = DownloadSheet(this@ShareReceiverActivity, pair.first, pair.second)
            sheet.setOnDismissListener { finish() }
            sheet.show()
            // show() can decline (e.g. Wi-Fi-only downloads): never leave an invisible activity behind.
            if (!sheet.isShowing) finish()
        }
    }

    private fun extractUrl(intent: Intent?): String? {
        if (intent == null) return null
        val raw = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return null
        val match = LINK.find(raw) ?: return null
        return match.value.trimEnd('.', ',', ')', ']')
    }

    private companion object {
        val LINK = Regex(
            "https?://(?:www\\.|m\\.|music\\.)?(?:youtube\\.com|youtu\\.be)/[^\\s]+",
            RegexOption.IGNORE_CASE
        )
    }
}

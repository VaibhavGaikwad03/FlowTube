package org.flowtube.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

internal const val OPEN_YOUTUBE_VIDEO = "org.flowtube.android.OPEN_YOUTUBE_VIDEO"
private const val YOUTUBE_PACKAGE = "com.google.android.youtube"

class YouTubeLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.action == Intent.ACTION_VIEW) {
            val uri = intent.data
            if (uri != null) openWithChooser(uri)
        }
        finish()
    }

    private fun openWithChooser(uri: Uri) {
        val openLink = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        val opensInFlowTube = YouTubeVideo.fromLink(uri.toString()) != null
        val alternatives = externalTargets(openLink)
        val flowTube = Intent(OPEN_YOUTUBE_VIDEO, uri, this, MainActivity::class.java)
        val targets = if (opensInFlowTube) listOf(flowTube) + alternatives else alternatives
        if (targets.isEmpty()) {
            Toast.makeText(this, "No app can open this YouTube link", Toast.LENGTH_SHORT).show()
            return
        }

        val chooser = Intent.createChooser(targets.first(), "Open YouTube link with")
            .putExtra(Intent.EXTRA_ALTERNATE_INTENTS, targets.drop(1).toTypedArray())
        try {
            startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No app can open this YouTube link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun externalTargets(openLink: Intent): List<Intent> {
        val uri = openLink.data ?: return emptyList()
        if (uri.scheme !in setOf("https", "http") || uri.userInfo != null || uri.port != -1 ||
            uri.host !in setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")) {
            return emptyList()
        }

        // Find browsers using a generic web link. An approved YouTube link can hide browsers
        // from the normal resolution for that specific URL.
        val genericWeb = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val browsers = packageManager.queryIntentActivities(genericWeb, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }
        return (listOf(YOUTUBE_PACKAGE) + browsers).distinct().filter { it != packageName }.mapNotNull { target ->
            Intent(openLink).setPackage(target).takeIf { it.resolveActivity(packageManager) != null }
        }
    }
}

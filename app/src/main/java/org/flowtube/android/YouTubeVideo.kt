package org.flowtube.android

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

internal const val YOUTUBE = "https://m.youtube.com"
internal val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")

private val sharedUrlPattern = Regex("""https?://[^\s<>"'“”‘’]+""", RegexOption.IGNORE_CASE)
private val videoPathPattern = Regex("/(?:shorts|live|embed)/(${videoIdPattern.pattern})")
private val youtubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")
private val controlsHosts = setOf("m.youtube.com", "www.youtube.com")
private val authenticationHosts = setOf("accounts.google.com", "consent.google.com", "consent.youtube.com")
private const val MAX_URL_LENGTH = 8192
private const val MAX_SHARE_LENGTH = 65536
private val durationPattern = Regex("""(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?""", RegexOption.IGNORE_CASE)
private val secondsPattern = Regex("[0-9]+")

internal data class YouTubeVideo(val id: String, val startSeconds: Int?, val shorts: Boolean = false) {
    val playbackUrl: String
        get() = if (shorts) {
            "$YOUTUBE/shorts/$id" + (startSeconds?.let { "?t=${it}s" } ?: "")
        } else {
            "$YOUTUBE/watch?v=$id" + (startSeconds?.let { "&t=${it}s" } ?: "")
        }

    companion object {
        fun fromSharedText(text: CharSequence): YouTubeVideo? = sharedUrlPattern.findAll(text.take(MAX_SHARE_LENGTH))
            .firstNotNullOfOrNull { match ->
                val url = match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}')
                fromLink(url)
            }

        fun fromLink(url: String): YouTubeVideo? {
            val uri = webUri(url, allowHttp = true) ?: return null
            val path = uri.path.orEmpty().removeSuffix("/")
            val id = when (uri.host?.lowercase()) {
                "youtu.be" -> path.removePrefix("/")
                in youtubeHosts -> if (path == "/watch") {
                    uri.rawQuery.parameter("v")
                } else {
                    videoPathPattern.matchEntire(path)?.groupValues?.get(1)
                }
                else -> null
            }?.takeIf(videoIdPattern::matches) ?: return null

            val startSeconds = parseTimestamp(uri.rawQuery.parameter("t"))
                ?: parseTimestamp(uri.rawQuery.parameter("start"))
                ?: parseTimestamp(uri.rawFragment.parameter("t"))
            return YouTubeVideo(id, startSeconds, shorts = path.startsWith("/shorts/"))
        }
    }
}

internal fun webUri(url: String?, allowHttp: Boolean = false): URI? {
    if (url.isNullOrEmpty() || url.length > MAX_URL_LENGTH) return null
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme != "https" && !(allowHttp && scheme == "http")) return null
    val host = uri.host ?: return null
    return uri.takeIf { it.rawAuthority.equals(host, ignoreCase = true) }
}

internal fun youtubeLinkUri(url: String): URI? = webUri(url, allowHttp = true)?.takeIf {
    it.host.lowercase() in youtubeHosts || it.host.equals("youtu.be", ignoreCase = true)
}

internal fun controlsUri(url: String?): URI? = webUri(url)?.takeIf { it.host.lowercase() in controlsHosts }

internal fun authenticationHost(url: String?): String? = webUri(url)?.host?.lowercase()
    ?.takeIf { it in authenticationHosts }

internal fun embeddedWebUri(url: String?): URI? = webUri(url)?.takeIf {
    it.host.lowercase() in youtubeHosts || it.host.lowercase() in authenticationHosts
}

internal fun positionSeconds(duration: Double, position: Double): Int? =
    position.takeIf { duration.isFinite() && it > 0 && it < duration && it <= Int.MAX_VALUE }?.toInt()

private fun String?.parameter(name: String): String? = this?.split('&')
    ?.firstOrNull { it.startsWith("$name=") }
    ?.substringAfter('=')
    ?.let { URLDecoder.decode(it, Charsets.UTF_8.name()) }

private fun parseTimestamp(value: String?): Int? {
    if (value.isNullOrEmpty()) return null
    if (secondsPattern.matches(value)) return value.toIntOrNull()

    val duration = durationPattern.matchEntire(value) ?: return null
    val hours = duration.groups[1]?.let { it.value.toIntOrNull() ?: return null } ?: 0
    val minutes = duration.groups[2]?.let { it.value.toIntOrNull() ?: return null } ?: 0
    val seconds = duration.groups[3]?.let { it.value.toIntOrNull() ?: return null } ?: 0
    val total = hours * 3600L + minutes * 60L + seconds
    return total.takeIf { it <= Int.MAX_VALUE }?.toInt()
}

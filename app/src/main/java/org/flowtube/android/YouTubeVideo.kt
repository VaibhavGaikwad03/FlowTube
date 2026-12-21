package org.flowtube.android

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

internal const val YOUTUBE = "https://m.youtube.com"
internal val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")

private val sharedUrlPattern = Regex("""https?://[^\s<>"'“”‘’]+""", RegexOption.IGNORE_CASE)
private val videoPathPattern = Regex("/(?:shorts|live|embed)/(${videoIdPattern.pattern})")
private val youtubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")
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
        fun fromSharedText(text: CharSequence): YouTubeVideo? = sharedUrlPattern.findAll(text)
            .firstNotNullOfOrNull { match ->
                val url = match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}')
                parseUrl(url, preserveShorts = false)
            }

        fun fromLink(url: String): YouTubeVideo? = parseUrl(url, preserveShorts = true)

        private fun parseUrl(url: String, preserveShorts: Boolean): YouTubeVideo? {
            val uri = try {
                URI(url)
            } catch (_: URISyntaxException) {
                return null
            }
            if (uri.scheme?.lowercase() !in setOf("http", "https") ||
                uri.rawUserInfo != null || uri.port != -1) return null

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
            return YouTubeVideo(id, startSeconds, shorts = preserveShorts && path.startsWith("/shorts/"))
        }
    }
}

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

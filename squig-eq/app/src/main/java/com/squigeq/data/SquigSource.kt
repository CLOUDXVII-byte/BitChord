package com.squigeq.data

import java.net.URI
import java.net.URLEncoder

/**
 * A Squiglink database: a host plus the folder that holds its `data/`
 * directory. Every URL the app fetches is derived from these two pieces.
 */
data class SquigSource(
    val id: String,
    val name: String,
    val baseUrl: String,
    val folder: String = "",
    val dbType: String = "IEMs",
) {
    val label: String
        get() = if (folder.isEmpty()) name else "$name · $dbType"

    fun url(relativePath: String): String {
        val builder = StringBuilder(baseUrl.trimEnd('/'))
        val path = (folder.trim('/') + "/" + relativePath.trimStart('/')).trim('/')
        for (segment in path.split('/')) {
            if (segment.isEmpty()) continue
            builder.append('/').append(encodeSegment(segment))
        }
        return builder.toString()
    }

    companion object {
        private fun encodeSegment(segment: String): String =
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

        fun custom(input: String): SquigSource {
            var text = input.trim()
            require(text.isNotEmpty()) { "Enter a Squiglink URL" }
            if (!text.startsWith("http://", true) && !text.startsWith("https://", true)) {
                text = "https://$text"
            }
            val uri = URI(text)
            val host = uri.host ?: throw IllegalArgumentException("That doesn't look like a URL")
            val scheme = (uri.scheme ?: "https").lowercase()
            require(scheme == "http" || scheme == "https") { "Only HTTP(S) URLs are supported" }
            var path = uri.path.orEmpty()
            val dataIndex = path.indexOf("/data/")
            if (dataIndex >= 0) path = path.substring(0, dataIndex)
            path = path.trim('/')
            val folder = if (path.isEmpty()) "" else "$path/"
            return SquigSource(
                id = "custom:$scheme://$host/$folder",
                name = host,
                baseUrl = "$scheme://$host",
                folder = folder,
                dbType = "Custom",
            )
        }

        /** Used when the live registry cannot be reached on a cold start. */
        val BUILT_IN: List<SquigSource> = listOf(
            SquigSource("precog", "Precogvision", "https://precog.squig.link"),
            SquigSource("crinacle:711", "Hangout.Audio", "https://graph.hangout.audio", "iem/711/", "IEMs"),
            SquigSource("crinacle:5128", "Hangout.Audio", "https://graph.hangout.audio", "iem/5128/", "5128"),
            SquigSource("crinacle:hp", "Hangout.Audio", "https://graph.hangout.audio", "headphones/", "Headphones"),
            SquigSource("superreview", "Super* Review", "https://squig.link"),
            SquigSource("superreview:hp", "Super* Review", "https://squig.link", "headphones/", "Headphones"),
            SquigSource("hbb", "Hawaii Bad Boy", "https://hbb.squig.link"),
            SquigSource("vsg", "VSG", "https://vsg.squig.link"),
            SquigSource("nymz", "nymz", "https://nymz.squig.link"),
            SquigSource("kr0mka", "kr0mka", "https://kr0mka.squig.link"),
            SquigSource("bloomaudio", "Bloom Audio", "https://bloomaudio.squig.link"),
            SquigSource("eliseaudio", "Elise Audio", "https://eliseaudio.squig.link"),
            SquigSource("headphonezone", "Headphone Zone", "https://headphonezone.squig.link"),
            SquigSource("joycesreview", "Joyce's Review", "https://joycesreview.squig.link"),
            SquigSource("64audio", "64 Audio", "https://64audio.squig.link"),
        )
    }
}

package com.squigeq.data

import android.content.Context
import com.squigeq.model.Curve
import com.squigeq.model.Point
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Everything that talks to a Squiglink site.
 *
 * Static measurement data is served from each site's `data/` directory. The
 * app caches every response body on disk keyed by URL, so a model that has
 * been opened once stays available offline, and a failed request falls back to
 * the cached copy instead of showing an empty screen.
 */
class SquigRepository(context: Context) {

    private val appContext = context.applicationContext
    private val cacheDir = File(appContext.cacheDir, "squig")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun registry(force: Boolean = false): List<SquigSource> = withContext(Dispatchers.IO) {
        val fetch = fetchText(REGISTRY_URL, force, TTL_REGISTRY)
        val sites = json.decodeFromString<List<RegistrySite>>(fetch.text)
        val sources = sites.flatMap { it.toSources() }.distinctBy { it.id }
        if (sources.isEmpty()) throw IOException("The Squiglink registry is empty")
        sources
    }

    suspend fun phoneBook(source: SquigSource, force: Boolean = false): PhoneBook =
        withContext(Dispatchers.IO) {
            val fetch = fetchText(source.url("data/phone_book.json"), force, TTL_PHONE_BOOK)
            val groups = PhoneBookParser.parse(fetch.text)
            if (groups.isEmpty()) throw IOException("No models found on ${source.name}")
            PhoneBook(groups, fetch.cached)
        }

    suspend fun targets(source: SquigSource, force: Boolean = false): TargetList =
        withContext(Dispatchers.IO) {
            val config = fetchConfig(source, force)
            val parsed = config?.let { TargetParser.parse(it.text) }.orEmpty()
            val names = if (parsed.isEmpty()) COMMON_TARGETS else parsed
            TargetList(names, config?.cached == true)
        }

    /**
     * Subdomain sites expose `config.js` at the root, Hangout exposes
     * `config_premium.js`, lab sites keep theirs in `assets/js/`, and the
     * squig.link root has a shared fallback.
     */
    private fun fetchConfig(source: SquigSource, force: Boolean): Fetch? {
        val candidates = listOf(
            source.url("config.js"),
            source.url("config_premium.js"),
            source.url("assets/js/config.js"),
            "https://squig.link/config.js",
        ).distinct()
        for (url in candidates) {
            val fetch = try {
                fetchText(url, force, TTL_CONFIG)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                continue
            }
            if (TargetParser.parse(fetch.text).isNotEmpty()) return fetch
        }
        return null
    }

    suspend fun measurement(source: SquigSource, fileBase: String): Measurement =
        withContext(Dispatchers.IO) {
            val base = fileBase.trim()
                .removeSuffix(".txt")
                .removeSuffix(" L")
                .removeSuffix(" R")
                .trim()
            val leftUrl = source.url("data/$base L.txt")
            val rightUrl = source.url("data/$base R.txt")

            val leftDeferred = async { runCatching { fetchText(leftUrl, false, TTL_CURVE) } }
            val rightDeferred = async { runCatching { fetchText(rightUrl, false, TTL_CURVE) } }
            val leftFetch = leftDeferred.await()
            val rightFetch = rightDeferred.await()

            val left = leftFetch.getOrNull()?.let { runCatching { CurveParser.parse(it.text) }.getOrNull() }
            val right = rightFetch.getOrNull()?.let { runCatching { CurveParser.parse(it.text) }.getOrNull() }
            if (left == null && right == null) {
                val error = leftFetch.exceptionOrNull() ?: rightFetch.exceptionOrNull()
                throw error ?: IOException("No measurement for $base")
            }
            Measurement(
                left = left,
                right = right,
                averaged = average(left, right),
                cached = leftFetch.getOrNull()?.cached == true || rightFetch.getOrNull()?.cached == true,
            )
        }

    suspend fun targetCurve(source: SquigSource, name: String): Curve =
        withContext(Dispatchers.IO) {
            val path = "data/" + TargetParser.fileName(name)
            val candidates = listOf(source.url(path), "https://squig.link/$path").distinct()
            var failure: Exception? = null
            for (url in candidates) {
                try {
                    return@withContext CurveParser.parse(fetchText(url, false, TTL_CURVE).text)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure = error
                }
            }
            throw failure ?: IOException("Target curve not found")
        }

    private fun average(left: Curve?, right: Curve?): Curve {
        if (left == null && right == null) throw IOException("No measurement channels")
        if (left == null) return right!!
        if (right == null) return left
        val frequencies = (left.points.map { it.freq } + right.points.map { it.freq })
            .distinct()
            .sorted()
        return Curve(frequencies.map { Point(it, (left.valueAt(it) + right.valueAt(it)) / 2.0) })
    }

    private data class Fetch(val text: String, val cached: Boolean)

    private fun fetchText(url: String, force: Boolean, ttlMillis: Long): Fetch {
        val file = cacheFile(url)
        val fresh = file.isFile && System.currentTimeMillis() - file.lastModified() < ttlMillis
        if (!force && fresh) return Fetch(file.readText(), true)

        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/plain,application/json,text/html,*/*")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} · ${url.substringAfterLast('/')}")
                }
                val body = response.body?.string()
                if (body.isNullOrBlank()) throw IOException("Empty response from ${url.substringAfterLast('/')}")
                file.parentFile?.mkdirs()
                val temp = File(file.parentFile, "${file.name}.tmp")
                temp.writeText(body)
                if (!temp.renameTo(file)) {
                    file.writeText(body)
                    temp.delete()
                }
                Fetch(body, false)
            }
        } catch (error: Exception) {
            if (file.isFile) Fetch(file.readText(), true) else throw error
        }
    }

    private fun cacheFile(url: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(cacheDir, "$name.txt")
    }

    companion object {
        private const val REGISTRY_URL = "https://squig.link/squigsites.json"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private const val DAY = 24L * 60L * 60L * 1000L
        private const val TTL_REGISTRY = 3L * DAY
        private const val TTL_PHONE_BOOK = 7L * DAY
        private const val TTL_CONFIG = 7L * DAY
        private const val TTL_CURVE = 30L * DAY

        private val COMMON_TARGETS = listOf(
            "Harman 2019 IEM",
            "IEF Neutral",
            "IEF Comp",
            "Antdroid",
            "Precogvision",
            "Crinacle Neutral",
        )
    }
}

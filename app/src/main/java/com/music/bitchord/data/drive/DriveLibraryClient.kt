package com.music.bitchord.data.drive

import com.music.bitchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * The three Drive REST v3 calls a music library needs: whose account this is,
 * what folders sit in a folder, and what files sit in one.
 *
 * Deliberately narrow and stateless. Tokens are supplied by the caller, so
 * this object has no idea whether a library is connected, which folders were
 * picked, or how a track is eventually played.
 */
object DriveLibraryClient {

    private const val API = "https://www.googleapis.com/drive/v3"

    private const val FILE_FIELDS = "id,name,mimeType,size,modifiedTime,md5Checksum"

    /** Enough to say a scan is running without asking Drive for a total. */
    private const val MAX_TRACKS = 20_000

    private val json = Json { ignoreUnknownKeys = true }

    data class Entry(
        val id: String,
        val name: String,
        val mimeType: String?,
        val sizeBytes: Long,
        val modifiedAt: String,
        val md5: String?,
    ) {
        val isFolder: Boolean get() = mimeType == DriveLibraryConfig.FOLDER_MIME
    }

    data class Profile(val email: String?, val name: String?)

    /** Drive refused the token: the caller mints another and tries once more. */
    class Unauthorized : IOException("Google Drive refused the sign-in")

    class DriveError(val code: Int, message: String) : IOException(message)

    suspend fun profile(token: String): Profile = withContext(Dispatchers.IO) {
        val url = "$API/about".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "user(emailAddress,displayName)")
            .build()
        val user = execute(token, url)["user"]?.jsonObject
        Profile(
            email = user?.get("emailAddress")?.jsonPrimitive?.contentOrNull,
            name = user?.get("displayName")?.jsonPrimitive?.contentOrNull,
        )
    }

    /** Folders directly inside [parentId]. "root" is the listener's My Drive. */
    suspend fun listFolders(token: String, parentId: String): List<Entry> =
        withContext(Dispatchers.IO) {
            listChildren(token, parentId)
                .filter { it.isFolder }
                .sortedBy { it.name.lowercase() }
        }

    /**
     * Every audio file in [folderIds], following subfolders when asked.
     *
     * Drive's query language can filter on `mimeType`, but not on the
     * extension list this app accepts, and Drive stores plenty of audio as
     * `application/octet-stream`. So children are listed and classified here,
     * where both signals are in hand.
     */
    suspend fun listAudio(
        token: String,
        folderIds: List<String>,
        includeSubfolders: Boolean,
        onProgress: (folders: Int, tracks: Int) -> Unit = { _, _ -> },
    ): List<Entry> = withContext(Dispatchers.IO) {
        val queue = ArrayDeque(folderIds)
        val visited = HashSet<String>()
        val found = LinkedHashMap<String, Entry>()
        var folders = 0
        while (queue.isNotEmpty() && found.size < MAX_TRACKS) {
            ensureActive()
            val folderId = queue.removeFirst()
            if (!visited.add(folderId)) continue
            folders++
            onProgress(folders, found.size)
            listChildren(token, folderId).forEach { child ->
                when {
                    child.isFolder -> if (includeSubfolders) queue.add(child.id)
                    DriveLibraryConfig.isAudioFile(child.name, child.mimeType) ->
                        found.putIfAbsent(child.id, child)
                }
            }
        }
        found.values.toList()
    }

    private fun listChildren(token: String, parentId: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        var page: String? = null
        do {
            val query = buildString {
                append("'").append(escape(parentId)).append("' in parents")
                append(" and trashed = false")
            }
            val url = "$API/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "nextPageToken,files($FILE_FIELDS)")
                .addQueryParameter("pageSize", "1000")
                .addQueryParameter("orderBy", "name")
                // Shared drives hold music too, and a listener who put it there
                // expects to find it. Harmless for accounts without any.
                .addQueryParameter("supportsAllDrives", "true")
                .addQueryParameter("includeItemsFromAllDrives", "true")
                .apply { page?.let { addQueryParameter("pageToken", it) } }
                .build()
            val body = execute(token, url)
            body["files"]?.jsonArray?.mapNotNullTo(entries) { it.jsonObject.toEntry() }
            page = body["nextPageToken"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        } while (page != null)
        return entries
    }

    private fun execute(token: String, url: HttpUrl): JsonObject {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        Http.transportClient.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                val text = response.body?.string().orEmpty()
                return json.parseToJsonElement(text).jsonObject
            }
            when (response.code) {
                401 -> throw Unauthorized()
                403 -> throw DriveError(response.code, response.errorMessage() ?: "Google Drive refused access")
                404 -> throw DriveError(response.code, "Google Drive item not found")
                in 500..599 -> throw IOException("Google Drive is having trouble (HTTP ${response.code})")
                else -> throw DriveError(response.code, response.errorMessage() ?: "Google Drive said no (HTTP ${response.code})")
            }
        }
    }

    private fun Response.errorMessage(): String? = runCatching {
        json.parseToJsonElement(body?.string().orEmpty())
            .jsonObject["error"]?.jsonObject
            ?.get("message")?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    private fun JsonObject.toEntry(): Entry? {
        val id = get("id")?.jsonPrimitive?.contentOrNull ?: return null
        return Entry(
            id = id,
            name = get("name")?.jsonPrimitive?.contentOrNull.orEmpty(),
            mimeType = get("mimeType")?.jsonPrimitive?.contentOrNull,
            sizeBytes = get("size")?.jsonPrimitive?.longOrNull ?: 0L,
            modifiedAt = get("modifiedTime")?.jsonPrimitive?.contentOrNull.orEmpty(),
            md5 = get("md5Checksum")?.jsonPrimitive?.contentOrNull,
        )
    }

    /** Drive's query strings quote ids; an id is opaque, so escape what it can hold. */
    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")
}

package com.squigeq.data

import kotlinx.serialization.Serializable

@Serializable
data class RegistrySite(
    val username: String = "",
    val name: String = "",
    val urlType: String = "subdomain",
    val altDomain: String? = null,
    val dbs: List<RegistryDb> = emptyList(),
)

@Serializable
data class RegistryDb(
    val type: String = "",
    val folder: String = "/",
)

/**
 * Turns one squig.link registry entry into one selectable source per database.
 * The registry distinguishes subdomain sites, sites hosted under
 * squig.link/lab/<name>, the squig.link root itself, and sites that moved to an
 * alternate domain (Hangout's graph host is the important one).
 */
fun RegistrySite.toSources(): List<SquigSource> = dbs.map { db ->
    val base = when (urlType) {
        "subdomain" -> "https://$username.squig.link"
        "altDomain" -> altDomain?.trimEnd('/') ?: "https://$username.squig.link"
        "root" -> "https://squig.link"
        "labFolder" -> "https://squig.link/lab/$username"
        else -> "https://$username.squig.link"
    }
    val folder = db.folder.trim('/').let { if (it.isEmpty()) "" else "$it/" }
    SquigSource(
        id = "$username:${db.type}:$folder",
        name = name.ifBlank { username },
        baseUrl = base,
        folder = folder,
        dbType = db.type.ifBlank { "IEMs" },
    )
}

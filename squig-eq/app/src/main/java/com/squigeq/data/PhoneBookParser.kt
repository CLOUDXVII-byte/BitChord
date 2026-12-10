package com.squigeq.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * `phone_book.json` is a brand-grouped array:
 *
 *   [ { "name": "64 Audio",
 *       "phones": [ { "name": "Aspire 1", "file": "64 Audio Aspire 1" } ] } ]
 *
 * `file` may also be an array of variants for one model, and a few sites use a
 * flat list of entries. Both are handled.
 */
object PhoneBookParser {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(text: String): List<BrandGroup> {
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonArray ?: return emptyList()
        val groups = ArrayList<BrandGroup>(root.size)
        val flat = ArrayList<PhoneEntry>()

        for (element in root) {
            val obj = element as? JsonObject ?: continue
            val brand = obj.string("name")?.trim().orEmpty()
            val phonesArray = obj["phones"] as? JsonArray
            if (phonesArray != null) {
                val phones = phonesArray
                    .mapNotNull { it as? JsonObject }
                    .flatMap { parsePhone(it, brand) }
                    .distinctBy { it.fileBase }
                    .sortedBy { it.name.lowercase() }
                if (phones.isNotEmpty()) groups.add(BrandGroup(brand, phones))
            } else {
                flat.addAll(parsePhone(obj, ""))
            }
        }

        if (flat.isNotEmpty()) {
            groups.add(
                BrandGroup(
                    brand = "",
                    phones = flat.distinctBy { it.fileBase }.sortedBy { it.name.lowercase() },
                )
            )
        }

        return groups.sortedBy { it.brand.lowercase() }
    }

    private fun parsePhone(obj: JsonObject, brand: String): List<PhoneEntry> {
        val name = obj.string("name")?.trim().orEmpty()
        if (name.isEmpty()) return emptyList()

        val fileElement = obj["file"]
        val files = when (fileElement) {
            is JsonArray -> fileElement.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(fileElement.contentOrNull)
            else -> emptyList()
        }

        return files.mapNotNull { rawFile ->
            val file = rawFile.trim()
                .removeSuffix(".txt")
                .removeSuffix(" L")
                .removeSuffix(" R")
                .trim()
            if (file.isEmpty()) return@mapNotNull null
            val display = if (files.size <= 1) name else variantName(name, file, brand)
            PhoneEntry(brand = brand, name = display, fileBase = file)
        }.distinctBy { it.fileBase }
    }

    private fun variantName(base: String, file: String, brand: String): String {
        var label = file
        if (brand.isNotEmpty() && label.startsWith("$brand ")) label = label.removePrefix("$brand ")
        if (label.startsWith(base)) {
            val rest = label.removePrefix(base).trim().removeSurrounding("(", ")").trim()
            return if (rest.isEmpty()) base else "$base ($rest)"
        }
        return if (label.equals(base, ignoreCase = true)) base else "$base · $label"
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}

package com.squigeq.data

/**
 * A Squiglink site's `config.js` names its targets in a `targets` array:
 *
 *   { type:"Reference", files:["Harman 2019 IEM","IEF Neutral"] }
 *
 * The files on disk carry a " Target.txt" suffix, which the site's own
 * JavaScript adds. [fileName] does the same, and [canonical] strips it back
 * off for display.
 */
object TargetParser {

    private val filesBlock = Regex("""files\s*:\s*\[([^\]]*)]""")
    private val quoted = Regex("""["']([^"']+)["']""")

    fun parse(configJs: String): List<String> =
        filesBlock.findAll(configJs)
            .flatMap { match -> quoted.findAll(match.groupValues[1]).map { it.groupValues[1] } }
            .map { canonical(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()

    fun canonical(name: String): String = name.trim().removeSuffix(" Target").trim()

    fun fileName(name: String): String = "${canonical(name)} Target.txt"
}

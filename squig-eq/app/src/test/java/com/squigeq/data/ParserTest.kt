package com.squigeq.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserTest {

    @Test
    fun curveParserSkipsRewHeadersAndReadsTabs() {
        val curve = CurveParser.parse(
            """
            * Measurement data measured by REW
            * Source: test rig
            20	85.0	10.0
            100	90.0	5.0
            1000	100.0	0.0
            """.trimIndent(),
        )
        assertEquals(3, curve.points.size)
        assertEquals(85.0, curve.valueAt(20.0), 1e-6)
        assertEquals(100.0, curve.valueAt(1000.0), 1e-6)
    }

    @Test
    fun curveParserAcceptsCommaDecimalMarks() {
        val curve = CurveParser.parse("20,0 85,5\n100,0 90,5\n1000,0 100,0\n")
        assertEquals(85.5, curve.valueAt(20.0), 1e-6)
        assertEquals(100.0, curve.valueAt(1000.0), 1e-6)
    }

    @Test
    fun curveParserAcceptsCommaSeparatedColumns() {
        val curve = CurveParser.parse("20,85.5,12\n100,90.5,4\n")
        assertEquals(85.5, curve.valueAt(20.0), 1e-6)
        assertEquals(90.5, curve.valueAt(100.0), 1e-6)
    }

    @Test
    fun normalizationPutsOneKilohertzAtZeroAndKeepsAbsoluteLevel() {
        val curve = CurveParser.parse("20 80\n1000 100\n20000 70\n")
        val normalized = curve.normalizedAt(1000.0)
        assertEquals(100.0, normalized.referenceDb, 1e-9)
        assertEquals(-20.0, normalized.relativeAt(20.0), 1e-9)
        assertEquals(0.0, normalized.relativeAt(1000.0), 1e-9)
        assertEquals(-30.0, normalized.relativeAt(20000.0), 1e-9)
    }

    @Test
    fun phoneBookReadsGroupsAndVariantArrays() {
        val groups = PhoneBookParser.parse(
            """
            [
              {"name":"64 Audio","phones":[
                {"name":"Aspire 1","file":"64 Audio Aspire 1"},
                {"name":"A3t","file":["64 Audio A3t","64 Audio A3t (foam)"]}
              ]},
              {"name":"Solo","phones":[{"name":"Solo","file":"Solo L"}]}
            ]
            """.trimIndent(),
        )
        assertEquals(2, groups.size)
        assertEquals("64 Audio", groups[0].brand)
        assertEquals(3, groups[0].phones.size)
        assertTrue(groups[0].phones.any { it.fileBase == "64 Audio Aspire 1" })
        val variants = groups[0].phones.filter { it.name.startsWith("A3t") }
        assertEquals(2, variants.size)
        assertTrue(variants.any { it.name == "A3t (foam)" })
        assertEquals("Solo", groups[1].phones[0].fileBase)
    }

    @Test
    fun targetParserReadsConfigArraysAndBuildsFileNames() {
        val names = TargetParser.parse(
            """
            const targets = [
              { type:"Reference", files:["Harman 2019 IEM","IEF Neutral"] },
              { type:"Preference", files:["Antdroid"] }
            ];
            """.trimIndent(),
        )
        assertEquals(listOf("Harman 2019 IEM", "IEF Neutral", "Antdroid"), names)
        assertEquals("Harman 2019 IEM Target.txt", TargetParser.fileName("Harman 2019 IEM"))
        assertEquals("Precog Target.txt", TargetParser.fileName("Precog Target"))
        assertEquals("Precog", TargetParser.canonical("Precog Target"))
    }

    @Test
    fun sourceUrlEncodesSpacesAndKeepsFolders() {
        val source = SquigSource(
            id = "test",
            name = "Test",
            baseUrl = "https://precog.squig.link",
            folder = "headphones/",
        )
        assertEquals(
            "https://precog.squig.link/headphones/data/64%20Audio%20Aspire%201%20L.txt",
            source.url("data/64 Audio Aspire 1 L.txt"),
        )
    }

    @Test
    fun customSourceParsesSiteAndStripsDataPath() {
        val source = SquigSource.custom("https://precog.squig.link/data/phone_book.json")
        assertEquals("https://precog.squig.link", source.baseUrl)
        assertEquals("", source.folder)
        val nested = SquigSource.custom("graph.hangout.audio/headphones/")
        assertEquals("https://graph.hangout.audio", nested.baseUrl)
        assertEquals("headphones/", nested.folder)
    }

    private fun resource(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "Missing $name" }
            .bufferedReader()
            .use { it.readText() }

    @Test
    fun parsesTheRealPrecogPhoneBook() {
        val groups = PhoneBookParser.parse(resource("precog_phone_book.json"))
        assertTrue("Only ${groups.size} groups", groups.size > 50)
        val phones = groups.flatMap { it.phones }
        assertTrue("Only ${phones.size} models", phones.size > 200)
        assertTrue(phones.any { it.fileBase == "64 Audio Aspire 1" })
    }

    @Test
    fun parsesTheRealPrecogTargetList() {
        val names = TargetParser.parse(resource("precog_config.js"))
        assertTrue(names.contains("Harman 2019 IEM"))
        assertTrue(names.contains("IEF Neutral"))
        assertTrue("Only ${names.size} targets", names.size >= 8)
    }

    @Test
    fun parsesTheRealLabTargetList() {
        val names = TargetParser.parse(resource("aquaphobic_config.js"))
        assertTrue(names.contains("IEF Comp"))
        assertTrue(names.contains("IEF Neutral 2023"))
        assertTrue("Only ${names.size} targets", names.size >= 10)
    }

    @Test
    fun targetFileNamesKeepVersionSpacing() {
        assertEquals("Harman IE 2019 v2 Target.txt", TargetParser.fileName("Harman IE 2019 v2"))
        assertEquals("IEF Comp Target.txt", TargetParser.fileName("IEF Comp"))
    }
}

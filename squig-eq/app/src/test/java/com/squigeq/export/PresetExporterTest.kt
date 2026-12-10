package com.squigeq.export

import com.squigeq.model.Band
import com.squigeq.model.FilterType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetExporterTest {

    private val bands = listOf(
        Band(1L, FilterType.PEAK, 1000.0, 4.5, 1.4),
        Band(2L, FilterType.LOW_SHELF, 105.0, 2.0, 0.7),
        Band(3L, FilterType.HIGH_SHELF, 8000.0, -2.0, 0.7),
    )

    @Test
    fun powerampJsonMatchesTheExpectedSchema() {
        val text = PresetExporter.powerampJson("Test (Harman)", -3.0, bands)
        val root = Json.parseToJsonElement(text).jsonArray
        assertEquals(1, root.size)
        val preset = root[0].jsonObject
        assertEquals("Test (Harman)", preset["name"]!!.jsonPrimitive.content)
        assertEquals(-3.0, preset["preamp"]!!.jsonPrimitive.double, 1e-9)
        assertTrue(preset["parametric"]!!.jsonPrimitive.boolean)

        val exported = preset["bands"]!!.jsonArray
        assertEquals(5, exported.size)
        assertEquals(0, exported[0].jsonObject["type"]!!.jsonPrimitive.int)
        assertEquals(1, exported[1].jsonObject["type"]!!.jsonPrimitive.int)
        // Sorted by frequency after the two placeholders: 105 LSQ, 1000 PK, 8000 HSQ.
        assertEquals(4, exported[2].jsonObject["type"]!!.jsonPrimitive.int)
        assertEquals(3, exported[3].jsonObject["type"]!!.jsonPrimitive.int)
        assertEquals(5, exported[4].jsonObject["type"]!!.jsonPrimitive.int)
        assertEquals(1000.0, exported[3].jsonObject["frequency"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(4.5, exported[3].jsonObject["gain"]!!.jsonPrimitive.double, 1e-9)
    }

    @Test
    fun equalizerApoUsesTheStandardTextFormat() {
        val text = PresetExporter.equalizerApo("Test (Harman)", -3.0, bands)
        assertTrue(text.startsWith("# SquigEQ"))
        assertTrue(text.contains("Preamp: -3.0 dB"))
        assertTrue(text.contains("Filter 1: ON LSQ Fc 105 Hz Gain 2.0 dB Q 0.70"))
        assertTrue(text.contains("Filter 2: ON PK Fc 1000 Hz Gain 4.5 dB Q 1.40"))
        assertTrue(text.contains("Filter 3: ON HSQ Fc 8000 Hz Gain -2.0 dB Q 0.70"))
    }

    @Test
    fun fileNamesAreSafe() {
        assertEquals("64_Audio_Aspire_1_Harman_2019_IEM", PresetExporter.safeFileName("64 Audio Aspire 1 (Harman 2019 IEM)"))
    }
}

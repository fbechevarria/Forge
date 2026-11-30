package com.forge.creator5.lan

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Creator5ProtocolTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    @Test
    fun parseUdpDiscoveryPayload_extractsModelAndSerial() {
        val payload = ("Creator 5" + "\u0000".repeat(40) + "SNTEST0000001" + "\u0000".repeat(20))
            .toByteArray(Charsets.UTF_8)

        val printer = FlashForgeDiscovery.parseDiscoveryPayload("192.168.1.100", payload, payload.size)

        assertEquals("192.168.1.100", printer.ip)
        assertEquals("Creator 5", printer.name)
        assertEquals("SNTEST0000001", printer.serialNumber)
    }

    @Test
    fun parseDetailResponse_matchesLiveCreator5Schema() {
        val sampleJson = """
            {
              "code": 0,
              "message": "Success",
              "detail": {
                "name": "Creator 5",
                "model": "Creator 5",
                "firmwareVersion": "2.0.0",
                "measure": "256X256X256",
                "status": "completed",
                "estimatedTime": 0.0,
                "printDuration": 5126.0,
                "platTemp": 21,
                "platTargetTemp": 0,
                "nozzleCnt": 4,
                "nozzleTemps": [22, 24, 24, 24],
                "nozzleTargetTemps": [0, 0, 0, 0],
                "cameraStreamUrl": "http://192.168.1.100:8080/?action=stream",
                "matlStationInfo": {
                  "slotCnt": 4,
                  "slotInfos": [
                    {"slotId": 1, "hasFilament": true, "materialName": "PLA", "materialColor": "#FFFFFF"},
                    {"slotId": 2, "hasFilament": false, "materialName": "", "materialColor": ""},
                    {"slotId": 3, "hasFilament": false, "materialName": "", "materialColor": ""},
                    {"slotId": 4, "hasFilament": true, "materialName": "PLA", "materialColor": "#1B1B1B"}
                  ]
                }
              }
            }
        """.trimIndent()

        val resp = json.decodeFromString<DetailResponse>(sampleJson)
        assertEquals(0, resp.code)
        val detail = resp.detail
        assertNotNull(detail)
        assertEquals("Creator 5", detail!!.model)
        assertEquals(4, detail.nozzleTemps.size)
        assertEquals(22.0, detail.nozzleTemps[0], 0.01)

        val slots = detail.matlStationInfo!!.slotInfos
        assertEquals(4, slots.size)
        assertTrue(slots[0].hasFilament)
        assertEquals("#FFFFFF", slots[0].materialColor)
        assertFalse(slots[1].hasFilament)
        assertTrue(slots[3].hasFilament)
        assertEquals("#1B1B1B", slots[3].materialColor)
    }

    @Test
    fun parseGcodeListResponse_readsMultiToolheadMetadata() {
        val sampleJson = """
            {
              "code": 0,
              "gcodeList": ["FlexiSeal_Multicolor_PLA_6h53m.gcode.3mf"],
              "gcodeListDetail": [
                {
                  "gcodeFileName": "FlexiSeal_Multicolor_PLA_6h53m.gcode.3mf",
                  "gcodeToolCnt": 2,
                  "printingTime": 24778,
                  "totalFilamentWeight": 62.88,
                  "useMatlStation": true,
                  "gcodeToolDatas": [
                    {"toolId": 0, "slotId": 1, "materialName": "PLA", "materialColor": "#FFFFFF", "filamentWeight": 62.88},
                    {"toolId": 1, "slotId": 2, "materialName": "PLA", "materialColor": "#000000", "filamentWeight": 62.88}
                  ]
                }
              ]
            }
        """.trimIndent()

        val resp = json.decodeFromString<GcodeListResponse>(sampleJson)
        assertEquals(1, resp.gcodeListDetail.size)
        val entry = resp.gcodeListDetail[0]
        assertEquals(2, entry.gcodeToolCnt)
        assertEquals(2, entry.gcodeToolDatas.size)
        assertEquals("#000000", entry.gcodeToolDatas[1].materialColor)
    }

    @Test
    fun encodeMaterialMappingsB64_matchesOrcaSlicerFormat() {
        // Empty list encodes to Base64("[]") == "W10="
        assertEquals("W10=", FlashForgeLanClient.encodeMaterialMappingsB64(emptyList()))

        val entries = listOf(
            MaterialMappingEntry(
                toolId = 0,
                slotId = 1,
                materialName = "PLA",
                toolMaterialColor = "#FFFFFF",
                slotMaterialColor = "#FFFFFF"
            )
        )
        val b64 = FlashForgeLanClient.encodeMaterialMappingsB64(entries)
        val decoded = String(java.util.Base64.getDecoder().decode(b64), Charsets.UTF_8)
        assertTrue(decoded.contains("\"toolId\":0"))
        assertTrue(decoded.contains("\"slotId\":1"))
        assertTrue(decoded.contains("\"slotMaterialColor\":\"#FFFFFF\""))
    }
}


package com.forge.creator5.slicer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ThreeMfAndSlicerTest {

    @Test
    fun import3mf_unpacksMultiObjectArchiveIntoAlignedBinaryStls() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <model unit="millimeter" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02">
              <resources>
                <object id="1" name="WhiteBase" type="model">
                  <mesh>
                    <vertices>
                      <vertex x="0" y="0" z="0" />
                      <vertex x="20" y="0" z="0" />
                      <vertex x="0" y="20" z="0" />
                    </vertices>
                    <triangles>
                      <triangle v1="0" v2="1" v3="2" />
                    </triangles>
                  </mesh>
                </object>
                <object id="2" name="BlackLogo" type="model">
                  <mesh>
                    <vertices>
                      <vertex x="5" y="5" z="2" />
                      <vertex x="15" y="5" z="2" />
                      <vertex x="5" y="15" z="4" />
                    </vertices>
                    <triangles>
                      <triangle v1="0" v2="1" v3="2" />
                    </triangles>
                  </mesh>
                </object>
              </resources>
            </model>
        """.trimIndent()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("3D/3dmodel.model"))
                zos.write(xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val outDir = Files.createTempDirectory("forge_3mf_test").toFile()
        try {
            val parts = ThreeMfImporter.import3mf(zipBytes.inputStream(), outDir)
            assertEquals(2, parts.size)

            assertEquals("WhiteBase", parts[0].name)
            assertEquals(0, parts[0].toolhead)
            assertEquals(1, parts[0].triangleCount)
            assertEquals(20f, parts[0].bounds.sizeX, 0.01f)

            assertEquals("BlackLogo", parts[1].name)
            assertEquals(1, parts[1].toolhead)
            assertEquals(2f, parts[1].bounds.sizeZ, 0.01f)

            // Verify binary STL written on disk parses cleanly
            val inspected = StlUtils.inspect(parts[1].stlFile)
            assertTrue(inspected.isBinary)
            assertEquals(1, inspected.triangleCount)
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun buildCommand_generatesValid4ToolheadCuraEngineArgs() {
        val partA = MeshPart("1", "Body", File("/tmp/body.stl"), 100, BoundingBox(0f, 0f, 0f, 20f, 20f, 10f), toolhead = 0)
        val partB = MeshPart("2", "Trim", File("/tmp/trim.stl"), 50, BoundingBox(0f, 0f, 10f, 20f, 20f, 12f), toolhead = 3)

        val config = SliceConfig(
            parts = listOf(partA, partB),
            quality = QualityPreset.STANDARD,
            infillPercent = 20,
            supportMode = SupportMode.BUILDPLATE,
            supportToolhead = 1
        )

        val cmd = CuraEngineRunner.buildCommand(
            engineBinary = File("/data/libcuraengine.so"),
            definitionsDir = File("/data/defs"),
            config = config,
            outputGcode = File("/tmp/out.gcode")
        )

        assertTrue(cmd.contains("slice"))
        assertTrue(cmd.contains("-e0"))
        assertTrue(cmd.contains("-e3"))
        assertTrue(cmd.contains("extruder_nr=0"))
        assertTrue(cmd.contains("extruder_nr=3"))
        assertTrue(cmd.contains("support_extruder_nr=1"))
        assertTrue(cmd.contains("prime_tower_enable=false"))
        assertEquals("/tmp/out.gcode", cmd.last())
    }

    @Test
    fun gcodePreviewParser_extractsMultiToolheadLayersInM83RelativeMode() {
        val sample = """
            M83
            T0
            ;LAYER:0
            G0 X10 Y10 Z0.2
            G1 X30 Y10 E1.2
            G1 X30 Y30 E1.2
            ;LAYER:1
            T1
            G0 X10 Y10 Z0.4
            G1 X30 Y10 E1.2
        """.trimIndent()

        val tempFile = Files.createTempFile("forge_preview_", ".gcode").toFile()
        try {
            tempFile.writeText(sample)
            val preview = GcodePreviewParser.parse(tempFile)
            assertEquals(2, preview.layers.size)
            assertEquals(3, preview.totalSegments)
            assertTrue(preview.layers[0].segmentsByTool.containsKey(0))
            assertTrue(preview.layers[1].segmentsByTool.containsKey(1))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun writeTransformedBinaryStl_rotatesScalesMovesAndDropsToBed() {
        val dir = Files.createTempDirectory("forge_xform_test").toFile()
        try {
            val inFile = File(dir, "in.stl")
            val outFile = File(dir, "out.stl")
            // Single flat triangle: X in [0..10], Y in [0..20], Z = 0
            val bounds = StlUtils.writeBinaryStl(
                inFile,
                "Test",
                floatArrayOf(0f, 0f, 0f, 10f, 0f, 0f, 0f, 20f, 0f)
            )
            // Rotate +90 deg around X (Y becomes Z!), scale 200%, shift X by +15mm
            val transform = PartTransform(rotX = 90f, scalePercent = 200f, offsetX = 15f, offsetY = -10f)
            val rotBounds = StlUtils.computeRotatedBounds(bounds, transform)
            val newBounds = StlUtils.writeTransformedBinaryStl(
                inFile = inFile,
                outFile = outFile,
                pivotX = (bounds.minX + bounds.maxX) / 2f,
                pivotY = (bounds.minY + bounds.maxY) / 2f,
                pivotZ = (bounds.minZ + bounds.maxZ) / 2f,
                transform = transform,
                dropMinZ = rotBounds.minZ
            )

            // X size doubled: 10 -> 20, centered at 0 + 15 = 15 (CuraEngine adds +128 -> 143 on bed)
            assertEquals(20f, newBounds.sizeX, 0.05f)
            assertEquals(15f, (newBounds.minX + newBounds.maxX) / 2f, 0.05f)
            // Y size (20) rotated into Z and doubled -> 40, dropped cleanly onto Z = 0
            assertEquals(0f, newBounds.minZ, 0.05f)
            assertEquals(40f, newBounds.sizeZ, 0.05f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun import3mf_detectsBambuExtruderMappingAndFilamentColors() {
        val projectSettings = """
            {
              "filament_colour": ["#FFFFFF", "#C12E1F", "#0055FF", "#1B1B1B"]
            }
        """.trimIndent()

        val modelSettings = """
            <?xml version="1.0" encoding="UTF-8"?>
            <config>
              <object id="1">
                <metadata key="extruder" value="2"/>
              </object>
              <object id="2">
                <metadata key="extruder" value="4"/>
              </object>
            </config>
        """.trimIndent()

        val modelXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <model unit="millimeter">
              <resources>
                <object id="1" name="RedHat">
                  <mesh>
                    <vertices>
                      <vertex x="0" y="0" z="0"/><vertex x="10" y="0" z="0"/><vertex x="0" y="10" z="0"/>
                    </vertices>
                    <triangles><triangle v1="0" v2="1" v3="2"/></triangles>
                  </mesh>
                </object>
                <object id="2" name="BlackBase">
                  <mesh>
                    <vertices>
                      <vertex x="0" y="0" z="0"/><vertex x="10" y="0" z="0"/><vertex x="0" y="10" z="0"/>
                    </vertices>
                    <triangles><triangle v1="0" v2="1" v3="2"/></triangles>
                  </mesh>
                </object>
              </resources>
            </model>
        """.trimIndent()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("Metadata/project_settings.config"))
                zos.write(projectSettings.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("Metadata/model_settings.config"))
                zos.write(modelSettings.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("3D/3dmodel.model"))
                zos.write(modelXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val outDir = Files.createTempDirectory("forge_3mf_colors").toFile()
        try {
            val parts = ThreeMfImporter.import3mf(zipBytes.inputStream(), outDir)
            assertEquals(2, parts.size)

            // Object 1 -> extruder 2 -> T1, color #C12E1F
            assertEquals(1, parts[0].toolhead)
            assertEquals("#C12E1F", parts[0].sourceColorHex)

            // Object 2 -> extruder 4 -> T3, color #1B1B1B
            assertEquals(3, parts[1].toolhead)
            assertEquals("#1B1B1B", parts[1].sourceColorHex)
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun import3mf_appliesComponentAndBuildTransformsSoPartsDoNotStack() {
        val part1Xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <model unit="millimeter">
              <resources>
                <object id="1" name="Head">
                  <mesh>
                    <vertices>
                      <vertex x="0" y="0" z="0"/><vertex x="10" y="0" z="0"/><vertex x="0" y="10" z="0"/>
                    </vertices>
                    <triangles><triangle v1="0" v2="1" v3="2"/></triangles>
                  </mesh>
                </object>
              </resources>
            </model>
        """.trimIndent()

        val part2Xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <model unit="millimeter">
              <resources>
                <object id="2" name="Tail">
                  <mesh>
                    <vertices>
                      <vertex x="0" y="0" z="0"/><vertex x="10" y="0" z="0"/><vertex x="0" y="10" z="0"/>
                    </vertices>
                    <triangles><triangle v1="0" v2="1" v3="2"/></triangles>
                  </mesh>
                </object>
              </resources>
            </model>
        """.trimIndent()

        val rootXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <model unit="millimeter" xmlns:p="http://schemas.microsoft.com/3dmanufacturing/production/2015/06">
              <resources>
                <object id="10" name="FlexiAnimal">
                  <components>
                    <component p:path="/3D/Objects/part1.model" objectid="1" transform="1 0 0 0 1 0 0 0 1 -50 0 0"/>
                    <component p:path="/3D/Objects/part2.model" objectid="2" transform="1 0 0 0 1 0 0 0 1 50 0 0"/>
                  </components>
                </object>
              </resources>
              <build>
                <item objectid="10" transform="1 0 0 0 1 0 0 0 1 100 100 0"/>
              </build>
            </model>
        """.trimIndent()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("3D/Objects/part1.model"))
                zos.write(part1Xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("3D/Objects/part2.model"))
                zos.write(part2Xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("3D/3dmodel.model"))
                zos.write(rootXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val outDir = Files.createTempDirectory("forge_3mf_flexi").toFile()
        try {
            val parts = ThreeMfImporter.import3mf(zipBytes.inputStream(), outDir)
            assertEquals(2, parts.size)
            // Head: (-50 + 100) = 50..60; Tail: (+50 + 100) = 150..160 -> 100mm apart!
            assertEquals(50f, parts[0].bounds.minX, 0.05f)
            assertEquals(150f, parts[1].bounds.minX, 0.05f)
            assertEquals(100f, parts[0].bounds.minY, 0.05f)
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun postProcessCreator5Gcode_substitutesAllPlaceholders() {
        val dir = Files.createTempDirectory("forge_gcode_post").toFile()
        try {
            val gcode = File(dir, "test.gcode")
            gcode.writeText(
                """
                ;start_gcode
                M140 S{material_bed_temperature_layer_0}
                M104 S{material_print_temperature_layer_0}
                T{initial_extruder_nr}
                M109 S{material_print_temperature_layer_0} T{initial_extruder_nr}
                T1
                M109 S{material_print_temperature} T1
                """.trimIndent()
            )
            val part0 = MeshPart("1", "A", File(dir, "a.stl"), 10, BoundingBox(0f, 0f, 0f, 10f, 10f, 10f), toolhead = 0)
            val part1 = MeshPart("2", "B", File(dir, "b.stl"), 10, BoundingBox(0f, 0f, 0f, 10f, 10f, 10f), toolhead = 1)
            val config = SliceConfig(
                parts = listOf(part0, part1),
                toolheadMaterials = mapOf(0 to MaterialPreset.PLA, 1 to MaterialPreset.PETG)
            )
            val stats = SliceResult(gcode, 120, 1.5, 25)
            CuraEngineRunner.postProcessCreator5Gcode(gcode, config, stats)
            val text = gcode.readText()
            assertTrue("No unresolved placeholders allowed", !text.contains("{") && !text.contains("}"))
            assertTrue(text.contains("M140 S75"))
            assertTrue(text.contains("M104 S210"))
            assertTrue(text.contains("T0"))
            assertTrue(text.contains("M109 S210 T0"))
            assertTrue(text.contains("M109 S240 T1"))
        } finally {
            dir.deleteRecursively()
        }
    }
}


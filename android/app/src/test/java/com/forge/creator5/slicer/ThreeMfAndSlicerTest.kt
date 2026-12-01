package com.forge.creator5.slicer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertTrue(cmd.contains("infill_line_distance=2.0000"))
        assertTrue(cmd.contains("adhesion_extruder_nr=0"))
        assertTrue(cmd.contains("support_extruder_nr=1"))
        assertTrue(cmd.contains("support_infill_extruder_nr=1"))
        assertTrue(cmd.contains("support_roof_enable=true"))
        assertTrue(cmd.contains("support_top_distance=0.2"))
        assertTrue(cmd.contains("material_initial_print_temperature=220"))
        assertTrue(cmd.contains("material_final_print_temperature=220"))
        assertTrue(cmd.contains("cool_fan_speed_min=100"))
        assertTrue(cmd.contains("retraction_retract_speed=30"))
        assertTrue(cmd.contains("switch_extruder_retraction_speed=30"))
        assertTrue(cmd.contains("prime_tower_enable=true"))
        assertTrue(cmd.contains("prime_tower_position_x=242"))
        assertTrue(cmd.contains("prime_tower_brim_enable=true"))
        assertTrue(cmd.contains("material_adhesion_tendency=0"))
        assertTrue(cmd.contains("infill_pattern=gyroid"))
        assertTrue(cmd.contains("switch_extruder_retraction_amount=1.2"))
        assertTrue(cmd.contains("retraction_hop_enabled=true"))
        assertTrue(cmd.contains("retraction_combing=noskin"))
        assertTrue(cmd.contains("layer_height_0=0.2"))
        assertTrue(cmd.contains("bridge_settings_enabled=true"))
        assertTrue(cmd.contains("bridge_skin_speed=25"))
        assertTrue(cmd.contains("bridge_fan_speed_2=100"))
        assertTrue(cmd.contains("acceleration_enabled=true"))
        assertTrue(cmd.contains("acceleration_wall_0=2500"))
        assertTrue(cmd.contains("acceleration_travel=10000"))
        assertTrue(cmd.contains("acceleration_layer_0=1500"))
        assertTrue(cmd.contains("wall_overhang_angle=50"))
        assertTrue(cmd.contains("wall_overhang_speed_factor=35"))
        assertTrue(cmd.contains("cool_min_layer_time=8"))
        assertTrue(cmd.contains("cool_min_speed=20"))
        assertTrue(cmd.contains("alternate_carve_order=false"))
        assertTrue(cmd.contains("infill_mesh_order=1"))
        assertEquals("/tmp/out.gcode", cmd.last())

        // Tree supports + painted inlay mesh carve precedence (infill_mesh_order=0)
        val treeInlayCmd = CuraEngineRunner.buildCommand(
            engineBinary = File("/data/libcuraengine.so"),
            definitionsDir = File("/data/defs"),
            config = config.copy(
                parts = listOf(partA, partB.copy(isPaintedInlay = true)),
                supportStructure = SupportStructure.TREE
            ),
            outputGcode = File("/tmp/out.gcode")
        )
        assertTrue(treeInlayCmd.contains("support_structure=tree"))
        assertTrue(treeInlayCmd.contains("infill_mesh_order=0"))
        assertTrue(treeInlayCmd.contains("support_infill_rate=0"))

        // Verify -e<t> immediately precedes -l <stl> for each mesh part
        val idxBodyL = cmd.indexOf("/tmp/body.stl")
        assertTrue(idxBodyL >= 2)
        assertEquals("-e0", cmd[idxBodyL - 2])
        assertEquals("-l", cmd[idxBodyL - 1])
        val idxTrimL = cmd.indexOf("/tmp/trim.stl")
        assertTrue(idxTrimL >= 2)
        assertEquals("-e3", cmd[idxTrimL - 2])
        assertEquals("-l", cmd[idxTrimL - 1])

        // T2+T3 print with no explicit supportToolhead: no T0 leakage anywhere
        val partT2 = partA.copy(toolhead = 2)
        val t23Config = SliceConfig(
            parts = listOf(partT2, partB),
            quality = QualityPreset.STANDARD,
            infillPercent = 50,
            supportMode = SupportMode.BUILDPLATE,
            supportToolhead = null
        )
        assertEquals(2, CuraEngineRunner.primaryToolhead(t23Config))
        val t23Cmd = CuraEngineRunner.buildCommand(
            engineBinary = File("/data/libcuraengine.so"),
            definitionsDir = File("/data/defs"),
            config = t23Config,
            outputGcode = File("/tmp/out.gcode")
        )
        assertTrue(t23Cmd.contains("adhesion_extruder_nr=2"))
        assertTrue(t23Cmd.contains("support_extruder_nr=2"))
        assertTrue(t23Cmd.contains("support_infill_extruder_nr=2"))
        assertTrue(t23Cmd.contains("support_extruder_nr_layer_0=2"))
        assertTrue(t23Cmd.contains("support_interface_extruder_nr=2"))
        assertTrue(t23Cmd.contains("support_roof_extruder_nr=2"))
        assertTrue(t23Cmd.contains("support_bottom_extruder_nr=2"))
        val e0Idx = t23Cmd.indexOf("-e0")
        val e1Idx = t23Cmd.indexOf("-e1")
        val e2Idx = t23Cmd.indexOf("-e2")
        val e3Idx = t23Cmd.indexOf("-e3")
        assertTrue(t23Cmd.subList(e0Idx, e1Idx).contains("material_adhesion_tendency=10"))
        assertTrue(t23Cmd.subList(e2Idx, e3Idx).contains("material_adhesion_tendency=0"))

        // Prime tower toggle OFF disables it even for multi-toolhead prints
        val noTowerCmd = CuraEngineRunner.buildCommand(
            engineBinary = File("/data/libcuraengine.so"),
            definitionsDir = File("/data/defs"),
            config = config.copy(primeTowerEnabled = false),
            outputGcode = File("/tmp/out.gcode")
        )
        assertTrue(noTowerCmd.contains("prime_tower_enable=false"))

        // Single-toolhead print auto-skips prime tower even when toggle is ON
        val singleToolCmd = CuraEngineRunner.buildCommand(
            engineBinary = File("/data/libcuraengine.so"),
            definitionsDir = File("/data/defs"),
            config = SliceConfig(parts = listOf(partA), primeTowerEnabled = true),
            outputGcode = File("/tmp/out.gcode")
        )
        assertTrue(singleToolCmd.contains("prime_tower_enable=false"))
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
                ;TIME:6666
                ;Filament used: 0m
                ;MINX:2.14748e+06
                ;MAXX:-2.14748e+06
                ;start_gcode
                M140 S{material_bed_temperature_layer_0}
                M104 S{material_print_temperature_layer_0}
                T{initial_extruder_nr}
                M109 S{material_print_temperature_layer_0} T{initial_extruder_nr}
                M109 S{material_print_temperature} T1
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
            assertTrue("Dummy ;TIME:6666 should be stripped", !text.contains(";TIME:6666"))
            assertTrue("Dummy ;Filament used: 0m should be stripped", !text.contains(";Filament used: 0m"))
            assertTrue("Dummy ;MINX should be stripped", !text.contains("2.14748e+06"))
            assertTrue(text.contains("M140 S75"))
            assertTrue(text.contains("M104 S220"))
            assertTrue(text.contains("T0"))
            assertTrue(text.contains("M109 S220 T0"))
            assertTrue(text.contains("M109 S240 T1"))

            val summedMeters = CuraEngineRunner.parseLogFilamentMeters(
                ";Filament used: 0.409386m, 0m, 1.02353m, 0.730367m"
            ) ?: 0.0
            assertEquals(2.163283, summedMeters, 0.0001)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun import3mf_inheritsParentObjectExtruderAndNameForChildParts() {
        val modelXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <model unit="millimeter" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02">
              <resources>
                <object id="1" type="model">
                  <mesh>
                    <vertices>
                      <vertex x="0" y="0" z="0" />
                      <vertex x="10" y="0" z="0" />
                      <vertex x="0" y="10" z="0" />
                    </vertices>
                    <triangles><triangle v1="0" v2="1" v3="2" /></triangles>
                  </mesh>
                </object>
                <object id="3" type="model">
                  <mesh>
                    <vertices>
                      <vertex x="20" y="0" z="0" />
                      <vertex x="30" y="0" z="0" />
                      <vertex x="20" y="10" z="0" />
                    </vertices>
                    <triangles><triangle v1="0" v2="1" v3="2" /></triangles>
                  </mesh>
                </object>
              </resources>
            </model>
        """.trimIndent()

        val modelSettingsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <config>
              <object id="2">
                <metadata key="name" value="Body.stl"/>
                <metadata key="extruder" value="1"/>
                <part id="1" subtype="normal_part">
                  <metadata key="name" value="Body.stl"/>
                </part>
              </object>
              <object id="4">
                <metadata key="name" value="Prop.stl"/>
                <metadata key="extruder" value="1"/>
                <part id="3" subtype="normal_part">
                  <metadata key="name" value="Prop.stl"/>
                </part>
              </object>
            </config>
        """.trimIndent()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("3D/3dmodel.model"))
                zos.write(modelXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("Metadata/model_settings.config"))
                zos.write(modelSettingsXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val outDir = Files.createTempDirectory("forge_3mf_inherit_test").toFile()
        try {
            val parts = ThreeMfImporter.import3mf(zipBytes.inputStream(), outDir)
            assertEquals(2, parts.size)
            assertEquals("Body.stl", parts[0].name)
            assertEquals(0, parts[0].toolhead)
            assertEquals("Prop.stl", parts[1].name)
            assertEquals(0, parts[1].toolhead)
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun import3mf_decodesSubdividedPaintColorIntoWatertightBaseAndThickenedInlayOnly() {
        // Tetrahedron (closed watertight mesh) with 1 unpainted tri, 1 "1C" (T3) tri,
        // 1 "1C00A" (subdivided transition, dominant T3), and 1 "1C0003" (subdivided transition, dominant T0)
        val modelXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <model unit="millimeter" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02">
              <resources>
                <object id="1" name="PaintedMesh" type="model">
                  <mesh>
                    <vertices>
                      <vertex x="0" y="0" z="0" />
                      <vertex x="10" y="0" z="0" />
                      <vertex x="5" y="10" z="0" />
                      <vertex x="5" y="4" z="8" />
                    </vertices>
                    <triangles>
                      <triangle v1="0" v2="2" v3="1" />
                      <triangle v1="0" v2="1" v3="3" paint_color="1C" />
                      <triangle v1="1" v2="2" v3="3" paint_color="1C01C1C3" />
                      <triangle v1="2" v2="0" v3="3" paint_color="1C00A" />
                    </triangles>
                  </mesh>
                </object>
              </resources>
            </model>
        """.trimIndent()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("3D/3dmodel.model"))
                zos.write(modelXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val outDir = Files.createTempDirectory("forge_paint_inlay_test").toFile()
        try {
            val parts = ThreeMfImporter.import3mf(zipBytes.inputStream(), outDir)
            // Must produce ONLY T0 (full 4-tri watertight base) + T3 (closed thickened inlay), zero phantom T1!
            assertEquals(2, parts.size)

            val base = parts[0]
            assertEquals("PaintedMesh", base.name)
            assertEquals(0, base.toolhead)
            assertEquals(false, base.isPaintedInlay)
            assertEquals(4, base.triangleCount)

            val inlay = parts[1]
            assertEquals("PaintedMesh (Color 4)", inlay.name)
            assertEquals(3, inlay.toolhead)
            assertEquals(true, inlay.isPaintedInlay)
            // 2 painted tris -> 2 front + 2 back + 4 boundary edges * 2 wall tris = 12 tris (closed solid!)
            assertEquals(12, inlay.triangleCount)
            assertTrue(StlUtils.inspect(inlay.stlFile).isBinary)
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun postProcessCreator5Gcode_embedsOrcaColorAndConfigMetadata() {
        val byTool = CuraEngineRunner.parseLogFilamentMetersByTool(
            ";Filament used: 0.409386m, 0m, 1.02353m, 0.730367m"
        )!!
        assertEquals(4, byTool.size)
        assertEquals(0.409386, byTool[0], 0.00001)
        assertEquals(0.0, byTool[1], 0.00001)
        assertEquals(1.02353, byTool[2], 0.00001)
        assertEquals(0.730367, byTool[3], 0.00001)

        assertEquals("#FF00AA", CuraEngineRunner.normalizeHexColor("ff00aa"))
        assertEquals("#00FF88", CuraEngineRunner.normalizeHexColor("#00ff88cc"))
        assertNull(CuraEngineRunner.normalizeHexColor("invalid"))

        val dir = Files.createTempDirectory("forge_gcode_colors").toFile()
        try {
            val gcode = File(dir, "multicolor.gcode")
            gcode.writeText(
                """
                ;start_gcode
                M140 S{material_bed_temperature_layer_0}
                T{initial_extruder_nr}
                ;LAYER:0
                G1 X10 Y10 E0.5
                T2
                G1 X20 Y10 E0.5
                """.trimIndent()
            )
            val part0 = MeshPart("1", "PartA", File(dir, "a.stl"), 10, BoundingBox(0f, 0f, 0f, 10f, 10f, 10f), toolhead = 0)
            val part2 = MeshPart(
                "2",
                "PartC",
                File(dir, "c.stl"),
                10,
                BoundingBox(0f, 0f, 0f, 10f, 10f, 10f),
                toolhead = 2,
                sourceColorHex = "#0000ff"
            )
            val config = SliceConfig(
                parts = listOf(part0, part2),
                toolheadMaterials = mapOf(
                    0 to MaterialPreset.PLA,
                    1 to MaterialPreset.PETG,
                    2 to MaterialPreset.PLA,
                    3 to MaterialPreset.ABS
                ),
                toolheadColors = mapOf(
                    0 to "#FF0000",
                    1 to "#00FF00",
                    3 to "#1B1B1B"
                    // Slot 2 intentionally omitted to verify MeshPart.sourceColorHex fallback
                ),
                primeTowerEnabled = true
            )
            val stats = SliceResult(
                gcodeFile = gcode,
                estimatedTimeSeconds = 185,
                filamentUsedMeters = byTool.sum(),
                layerCount = 42,
                filamentUsedMetersByTool = byTool
            )

            CuraEngineRunner.postProcessCreator5Gcode(gcode, config, stats)
            val text = gcode.readText()

            assertTrue("No unresolved placeholders allowed", !text.contains("{") && !text.contains("}"))
            assertTrue(text.contains("; filament_colour: #FF0000;#00FF00;#0000FF;#1B1B1B"))
            assertTrue(text.contains("; filament_type: PLA;PETG;PLA;ABS"))
            assertTrue(text.contains("; filament used [mm] = 409.39, 0.00, 1023.53, 730.37"))
            assertTrue(text.contains("; filament used [cm3] = "))
            assertTrue(text.contains("; filament used [g] = "))
            assertTrue(text.contains("; total filament used [g] = "))

            val execEndIdx = text.indexOf("; EXECUTABLE_BLOCK_END")
            val cfgStartIdx = text.indexOf("; CONFIG_BLOCK_START")
            val cfgEndIdx = text.indexOf("; CONFIG_BLOCK_END")
            assertTrue(execEndIdx >= 0 && cfgStartIdx > execEndIdx && cfgEndIdx > cfgStartIdx)
            assertTrue(text.contains("; filament_colour = #FF0000;#00FF00;#0000FF;#1B1B1B"))
            assertTrue(text.contains("; extruder_colour = #FF0000;#00FF00;#0000FF;#1B1B1B"))
            assertTrue(text.contains("; nozzle_diameter = 0.4,0.4,0.4,0.4"))
            assertTrue(text.contains("; single_extruder_multi_material = 0"))
            assertTrue(text.contains("; printable_area = 0x0,256x0,256x256,0x256"))
            assertTrue(text.contains("; enable_prime_tower = 1"))
        } finally {
            dir.deleteRecursively()
        }
    }
}


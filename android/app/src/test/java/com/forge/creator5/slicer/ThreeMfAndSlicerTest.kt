package com.forge.creator5.slicer

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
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
    fun buildPrusaProfile_generatesValid4ToolheadPrusaConfig() {
        val partA = MeshPart("1", "Body", File("/tmp/body.stl"), 100, BoundingBox(0f, 0f, 0f, 20f, 20f, 10f), toolhead = 0)
        val partB = MeshPart("2", "Trim", File("/tmp/trim.stl"), 50, BoundingBox(0f, 0f, 10f, 20f, 20f, 12f), toolhead = 3)

        val config = SliceConfig(
            parts = listOf(partA, partB),
            machineProfile = BuiltInProfiles.CREATOR_5,
            printProfile = BuiltInProfiles.STANDARD.copy(
                infillPercent = 20,
                supportMode = SupportMode.BUILDPLATE,
                adhesion = AdhesionMode.BRIM
            ),
            supportToolhead = 1
        )

        val profile = ForgeSlicerRunner.buildPrusaProfile(config)
        assertEquals("0x0,256x0,256x256,0x256", profile.printerOptions["bed_shape"])
        assertEquals("256", profile.printerOptions["max_print_height"])
        assertEquals("klipper", profile.printerOptions["gcode_flavor"])
        assertEquals("1", profile.printerOptions["use_relative_e_distances"])
        assertEquals("0", profile.printerOptions["single_extruder_multi_material"])
        assertEquals("0", profile.printerOptions["single_extruder_multi_material_priming"])
        assertEquals("3.0", profile.printerOptions["retract_length_toolchange"])
        assertEquals("", profile.printerOptions["before_layer_gcode"])
        assertTrue(profile.printerOptions["start_gcode"].orEmpty().contains("SET_PRESSURE_ADVANCE"))
        assertTrue(profile.printerOptions["end_gcode"].orEmpty().contains("M104 T3 S0"))
        val toolchangeGcode = profile.printerOptions["toolchange_gcode"].orEmpty()
        assertTrue(toolchangeGcode.contains("M104 T[next_extruder]"))
        assertTrue(toolchangeGcode.contains("T[next_extruder]"))
        assertTrue(toolchangeGcode.indexOf("M104 T[next_extruder]") < toolchangeGcode.indexOf("\nT[next_extruder]"))
        assertTrue(toolchangeGcode.contains("M104 T[previous_extruder] S{idle_temperature[previous_extruder]}"))
        assertTrue(toolchangeGcode.contains("M109 T[next_extruder]"))
        assertTrue(toolchangeGcode.contains("SET_PRESSURE_ADVANCE"))

        assertEquals("0.2", profile.printOptions["layer_height"])
        assertEquals("0.25", profile.printOptions["first_layer_height"])
        assertEquals("2", profile.printOptions["perimeters"])
        assertEquals("5", profile.printOptions["top_solid_layers"])
        assertEquals("3", profile.printOptions["bottom_solid_layers"])
        assertEquals("20%", profile.printOptions["fill_density"])
        assertEquals("gyroid", profile.printOptions["fill_pattern"])
        assertEquals("200", profile.printOptions["external_perimeter_speed"])
        assertEquals("300", profile.printOptions["perimeter_speed"])
        assertEquals("270", profile.printOptions["infill_speed"])
        assertEquals("250", profile.printOptions["solid_infill_speed"])
        assertEquals("10000", profile.printOptions["default_acceleration"])
        assertEquals("500", profile.printOptions["first_layer_acceleration"])
        assertEquals("1", profile.printOptions["only_retract_when_crossing_perimeters"])
        assertEquals("emit_center", profile.printOptions["arc_fitting"])
        assertEquals("0", profile.printOptions["ooze_prevention"])
        assertEquals("0", profile.printOptions["skirts"])
        assertEquals("6", profile.printOptions["brim_width"])
        assertEquals("1", profile.printOptions["support_material"])
        assertEquals("1", profile.printOptions["support_material_buildplate_only"])
        assertEquals("grid", profile.printOptions["support_material_style"])
        // Support toolhead 1 (0-based) -> 2 (1-based in PrusaSlicer)
        assertEquals("2", profile.printOptions["support_material_extruder"])
        assertEquals("2", profile.printOptions["support_material_interface_extruder"])
        assertEquals("1", profile.printOptions["wipe_tower"])
        assertEquals("18", profile.printOptions["wipe_tower_width"])
        assertEquals("2", profile.printOptions["wipe_tower_brim_width"])
        assertEquals("1", profile.printOptions["wipe_tower_no_sparse_layers"])
        assertEquals("0", profile.printOptions["wipe_tower_cone_angle"])
        assertEquals("160%", profile.printOptions["wipe_tower_extra_spacing"])
        assertEquals("0", profile.printOptions["resolution"])
        assertEquals("0.0125", profile.printOptions["gcode_resolution"])
        assertEquals("0.049", profile.printOptions["slice_closing_radius"])
        assertTrue((profile.printOptions["threads"]?.toIntOrNull() ?: 0) in 2..6)

        // Default PLA toolhead aligns with Orca Creator 5 preset
        val plaTool = profile.toolheads[0]
        assertEquals(210, plaTool.nozzleTemp)
        assertEquals(220, plaTool.firstLayerNozzleTemp)
        assertEquals(65, plaTool.bedTemp)
        assertEquals(130, plaTool.idleTemp)
        assertEquals(70, plaTool.fanSpeed)
        assertEquals(18.0, plaTool.maxVolumetricSpeed, 0.001)

        // Organic supports + custom infill pattern
        val organicProfile = ForgeSlicerRunner.buildPrusaProfile(
            config.copy(
                printProfile = config.printProfile.copy(
                    supportStructure = SupportStructure.TREE,
                    infillPattern = InfillPattern.LIGHTNING
                )
            )
        )
        assertEquals("organic", organicProfile.printOptions["support_material_style"])
        assertEquals("lightning", organicProfile.printOptions["fill_pattern"])

        // T2+T3 print with no explicit supportToolhead: defaults support to lowest toolhead (T2 -> 3)
        val t23Config = SliceConfig(
            parts = listOf(partA.copy(toolhead = 2), partB),
            printProfile = BuiltInProfiles.STANDARD.copy(
                infillPercent = 50,
                supportMode = SupportMode.BUILDPLATE
            ),
            supportToolhead = null
        )
        assertEquals(2, ForgeSlicerRunner.primaryToolhead(t23Config))
        val t23Profile = ForgeSlicerRunner.buildPrusaProfile(t23Config)
        assertEquals("3", t23Profile.printOptions["support_material_extruder"])
        assertEquals("3", t23Profile.printOptions["support_material_interface_extruder"])

        // Prime tower toggle OFF or single-toolhead disables wipe_tower
        val noTower = ForgeSlicerRunner.buildPrusaProfile(
            config.copy(printProfile = config.printProfile.copy(primeTowerEnabled = false))
        )
        assertEquals("0", noTower.printOptions["wipe_tower"])
        val singleTool = ForgeSlicerRunner.buildPrusaProfile(
            SliceConfig(
                parts = listOf(partA),
                printProfile = BuiltInProfiles.STANDARD.copy(primeTowerEnabled = true)
            )
        )
        assertEquals("0", singleTool.printOptions["wipe_tower"])
    }

    @Test
    fun writeAssembly3mf_packagesMultiPartBinaryStlsWithExtruderMetadata() {
        val dir = Files.createTempDirectory("forge_assembly_3mf").toFile()
        try {
            val stlA = File(dir, "base.stl")
            val stlB = File(dir, "top.stl")
            val boundsA = StlUtils.writeBinaryStl(
                stlA,
                "Base",
                floatArrayOf(0f, 0f, 0f, 10f, 0f, 0f, 0f, 10f, 0f)
            )
            val boundsB = StlUtils.writeBinaryStl(
                stlB,
                "Top",
                floatArrayOf(0f, 0f, 5f, 10f, 0f, 5f, 0f, 10f, 5f)
            )
            val partA = MeshPart("1", "BasePart", stlA, 1, boundsA, toolhead = 0)
            val partB = MeshPart("2", "TopPart & <Trim>", stlB, 1, boundsB, toolhead = 3)
            val dest3mf = File(dir, "assembly.3mf")

            ForgeSlicerRunner.writeAssembly3mf(listOf(partA, partB), dest3mf)
            assertTrue(dest3mf.exists() && dest3mf.length() > 0)

            ZipFile(dest3mf).use { zip ->
                val objModel = zip.getInputStream(zip.getEntry("3D/Objects/object_1.model"))
                    .bufferedReader().readText()
                val rootModel = zip.getInputStream(zip.getEntry("3D/3dmodel.model"))
                    .bufferedReader().readText()
                val settings = zip.getInputStream(zip.getEntry("Metadata/model_settings.config"))
                    .bufferedReader().readText()

                assertTrue(objModel.contains("<object id=\"1\" type=\"model\">"))
                assertTrue(objModel.contains("<object id=\"2\" type=\"model\">"))
                assertTrue(objModel.contains("<triangle v1=\"0\" v2=\"1\" v3=\"2\"/>"))
                assertTrue(rootModel.contains("objectid=\"1\""))
                assertTrue(rootModel.contains("objectid=\"2\""))
                assertTrue(settings.contains("TopPart &amp; &lt;Trim&gt;"))
                assertTrue(settings.contains("<part id=\"1\" subtype=\"normal_part\">"))
                assertTrue(settings.contains("<metadata key=\"extruder\" value=\"1\"/>"))
                assertTrue(settings.contains("<part id=\"2\" subtype=\"normal_part\">"))
                assertTrue(settings.contains("<metadata key=\"extruder\" value=\"4\"/>"))
            }
        } finally {
            dir.deleteRecursively()
        }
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
    fun gcodePreviewParser_handlesPrusaSlicerLayerChangeAndZComments() {
        val sample = """
            M83
            T0
            ;LAYER_CHANGE
            ;Z:0.20
            ;HEIGHT:0.20
            G1 Z0.200 F1200
            G0 X120 Y120
            G1 X140 Y120 E0.8
            ;LAYER_CHANGE
            ;Z:0.40
            ;HEIGHT:0.20
            G1 Z0.400 F1200
            T2
            G0 X120 Y120
            G1 X140 Y140 E0.9
        """.trimIndent()

        val tempFile = Files.createTempFile("forge_prusa_preview_", ".gcode").toFile()
        try {
            tempFile.writeText(sample)
            val preview = GcodePreviewParser.parse(tempFile)
            assertEquals(2, preview.layers.size)
            assertEquals(0.20f, preview.layers[0].zHeight, 0.001f)
            assertEquals(0.40f, preview.layers[1].zHeight, 0.001f)
            assertTrue(preview.layers[0].segmentsByTool.containsKey(0))
            assertTrue(preview.layers[1].segmentsByTool.containsKey(2))
            assertEquals(2, ForgeSlicerRunner.countLayersInGcode(tempFile))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun writeTransformedBinaryStl_rotatesScalesMovesAndDropsToBedForBinaryAndAscii() {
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
            // Rotate +90 deg around X (Y becomes Z!), scale 200%, shift X by +15mm around bed center (128, 128)
            val transform = PartTransform(rotX = 90f, scalePercent = 200f, offsetX = 15f, offsetY = -10f)
            val rotBounds = StlUtils.computeRotatedBounds(bounds, transform)
            val newBounds = StlUtils.writeTransformedBinaryStl(
                inFile = inFile,
                outFile = outFile,
                pivotX = (bounds.minX + bounds.maxX) / 2f,
                pivotY = (bounds.minY + bounds.maxY) / 2f,
                pivotZ = (bounds.minZ + bounds.maxZ) / 2f,
                transform = transform,
                dropMinZ = rotBounds.minZ,
                bedCenterX = 128f,
                bedCenterY = 128f
            )

            // X size doubled: 10 -> 20, centered at 128 + 15 = 143 on Creator 5 bed
            assertEquals(20f, newBounds.sizeX, 0.05f)
            assertEquals(143f, (newBounds.minX + newBounds.maxX) / 2f, 0.05f)
            // Y size (20) rotated into Z and doubled -> 40, dropped cleanly onto Z = 0
            assertEquals(0f, newBounds.minZ, 0.05f)
            assertEquals(40f, newBounds.sizeZ, 0.05f)

            // Also verify ASCII STL input transforms and writes a binary STL centered at (128, 128)
            val asciiIn = File(dir, "ascii.stl")
            val asciiOut = File(dir, "ascii_out.stl")
            asciiIn.writeText(
                """
                solid tri
                  facet normal 0 0 1
                    outer loop
                      vertex 0 0 5
                      vertex 10 0 5
                      vertex 0 10 5
                    endloop
                  endfacet
                endsolid tri
                """.trimIndent()
            )
            val asciiSummary = StlUtils.inspect(asciiIn)
            val asciiRot = StlUtils.computeRotatedBounds(asciiSummary.bounds, PartTransform())
            val asciiOutBounds = StlUtils.writeTransformedBinaryStl(
                inFile = asciiIn,
                outFile = asciiOut,
                pivotX = (asciiSummary.bounds.minX + asciiSummary.bounds.maxX) / 2f,
                pivotY = (asciiSummary.bounds.minY + asciiSummary.bounds.maxY) / 2f,
                pivotZ = (asciiSummary.bounds.minZ + asciiSummary.bounds.maxZ) / 2f,
                transform = PartTransform(),
                dropMinZ = asciiRot.minZ,
                bedCenterX = 128f,
                bedCenterY = 128f
            )
            assertTrue(StlUtils.inspect(asciiOut).isBinary)
            assertEquals(128f, (asciiOutBounds.minX + asciiOutBounds.maxX) / 2f, 0.05f)
            assertEquals(0f, asciiOutBounds.minZ, 0.05f)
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
            assertEquals(12, inlay.triangleCount)
            assertTrue(StlUtils.inspect(inlay.stlFile).isBinary)
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun postProcessCreator5Gcode_addsHeaderAndConfigBlocksWithColors() {
        assertEquals("#FF00AA", ForgeSlicerRunner.normalizeHexColor("ff00aa"))
        assertEquals("#00FF88", ForgeSlicerRunner.normalizeHexColor("#00ff88cc"))
        assertNull(ForgeSlicerRunner.normalizeHexColor("invalid"))

        val dir = Files.createTempDirectory("forge_gcode_colors").toFile()
        try {
            val gcode = File(dir, "multicolor.gcode")
            gcode.writeText(
                """
                ; generated by  Slice Beam 0.3.0 on 2026-12-01 at 18:53:41 UTC
                ;start_gcode
                M140 S75
                T0
                ;LAYER_CHANGE
                ;Z:0.20
                G1 X10 Y10 E0.5
                ;LAYER_CHANGE
                ;Z:8.40
                T2
                G1 X20 Y10 E0.5
                ; filament used [mm] = 1.00
                ; estimated printing time (normal mode) = 3m 5s
                ; prusaslicer_config = begin
                ; filament_colour = #FFFFFF;#FFFFFF;#FFFFFF;#FFFFFF
                ; perimeter_extrusion_width = 0.45
                ; fuzzy_skin = none
                ; ironing_type = top
                ; gcode_label_objects = disabled
                ; prusaslicer_config = end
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
                printProfile = BuiltInProfiles.STANDARD.copy(primeTowerEnabled = true),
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
                )
            )
            val byTool = listOf(0.409386, 0.0, 1.02353, 0.730367)
            val stats = SliceResult(
                gcodeFile = gcode,
                estimatedTimeSeconds = 185,
                filamentUsedMeters = byTool.sum(),
                layerCount = 42,
                filamentUsedMetersByTool = byTool
            )

            ForgeSlicerRunner.postProcessGcode(gcode, config, stats)
            val text = gcode.readText()

            assertTrue(text.contains("; estimated printing time (normal mode) = 0d 0h 3m 5s"))
            assertTrue(text.contains("; HEADER_BLOCK_START"))
            assertTrue(text.contains("; generated by OrcaSlicer 2.5.2 on "))
            assertFalse(text.contains("Slice Beam"))
            assertFalse(text.contains("prusaslicer_config"))
            assertTrue(text.contains("; filament_density: 1.24,1.27,1.24,1.04"))
            assertTrue(text.contains("; max_z_height: 8.40"))
            assertTrue(text.contains("; filament: 1,3,4"))
            assertTrue(text.contains("; EXECUTABLE_BLOCK_START"))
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
            assertTrue(text.contains("; filament_multi_colour = #FF0000;#00FF00;#0000FF;#1B1B1B"))
            assertTrue(text.contains("; default_filament_colour = ;;;"))
            assertTrue(text.contains("; nozzle_diameter = 0.4,0.4,0.4,0.4"))
            assertTrue(text.contains("; nozzle_temperature = 210,240,210,255"))
            assertTrue(text.contains("; nozzle_temperature_initial_layer = 220,245,220,260"))
            assertTrue(text.contains("; first_layer_temperature = 220"))
            assertTrue(text.contains("; first_layer_bed_temperature = 65"))
            assertTrue(text.contains("; perimeter_extrusion_width = 0.45"))
            assertFalse(text.contains("; fuzzy_skin = none"))
            assertFalse(text.contains("; ironing_type = top"))
            assertFalse(text.contains("; filament_colour = #FFFFFF;#FFFFFF;#FFFFFF;#FFFFFF"))
            assertTrue(text.contains("; ironing_type = no ironing"))
            assertTrue(text.contains("; gcode_label_objects = 0"))
            val widthIdx = text.indexOf("; perimeter_extrusion_width = 0.45")
            assertTrue(widthIdx > cfgStartIdx && widthIdx < cfgEndIdx)
            assertTrue(text.contains("; single_extruder_multi_material = 0"))
            assertTrue(text.contains("; printable_area = 0x0,256x0,256x256,0x256"))
            assertTrue(text.contains("; bed_shape = 0x0,256x0,256x256,0x256"))
            assertTrue(text.contains("; enable_prime_tower = 1"))
            assertTrue(text.contains("; forge_slicer = Forge Mobile Slicer"))
            assertTrue(text.contains("; total filament change = 1"))
            assertTrue(text.contains("; total layers count = 42"))

            val mmLine = "; filament used [mm] = 409.39, 0.00, 1023.53, 730.37"
            val firstMmIdx = text.indexOf(mmLine)
            val lastMmIdx = text.lastIndexOf(mmLine)
            assertTrue(firstMmIdx > cfgEndIdx && firstMmIdx == lastMmIdx)
            assertFalse(text.contains("; filament used [mm] = 1.00"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun buildPrusaProfile_creator5ProEnablesChamberHeaterAndFilterFanForAbsAndPaCf() {
        val part = MeshPart("1", "Bracket", File("/tmp/bracket.stl"), 200, BoundingBox(0f, 0f, 0f, 30f, 30f, 15f), toolhead = 0)
        val materials = mapOf(0 to MaterialPreset.PA_CF)

        val proProfile = ForgeSlicerRunner.buildPrusaProfile(
            SliceConfig(
                parts = listOf(part),
                machineProfile = BuiltInProfiles.CREATOR_5_PRO,
                printProfile = BuiltInProfiles.STRONG,
                toolheadMaterials = materials
            )
        )
        assertEquals("30000", proProfile.printerOptions["machine_max_acceleration_x"])
        assertTrue(proProfile.printerOptions["start_gcode"].orEmpty().contains("M141 S60"))
        assertTrue(proProfile.printerOptions["start_gcode"].orEmpty().contains("M191 S60"))
        assertTrue(proProfile.printerOptions["start_gcode"].orEmpty().contains("M106 P3 S200"))
        assertTrue(proProfile.printerOptions["end_gcode"].orEmpty().contains("M141 S0"))
        assertTrue(proProfile.printerOptions["end_gcode"].orEmpty().contains("M106 P3 S0"))
        assertEquals(60, proProfile.toolheads[0].chamberTemp)
        assertEquals(285, proProfile.toolheads[0].nozzleTemp)

        val stdProfile = ForgeSlicerRunner.buildPrusaProfile(
            SliceConfig(
                parts = listOf(part),
                machineProfile = BuiltInProfiles.CREATOR_5,
                printProfile = BuiltInProfiles.STRONG,
                toolheadMaterials = materials
            )
        )
        assertEquals("30000", stdProfile.printerOptions["machine_max_acceleration_x"])
        assertTrue(stdProfile.printerOptions["start_gcode"].orEmpty().contains("M191 S0"))
        assertTrue(stdProfile.printerOptions["start_gcode"].orEmpty().contains("M106 P3 S0"))
        assertFalse(stdProfile.printerOptions["start_gcode"].orEmpty().contains("M141"))
        assertEquals(0, stdProfile.toolheads[0].chamberTemp)
    }

    @Test
    fun buildPrusaProfile_supportsGenericSingleExtruderMachineProfile() {
        val genericMachine = MachineProfile(
            id = "klipper_220",
            displayName = "Klipper 220",
            modelName = "Generic Klipper 220",
            bedWidthMm = 220.0,
            bedDepthMm = 220.0,
            bedHeightMm = 250.0,
            toolheadCount = 1,
            multiMaterialMode = MultiMaterialMode.SINGLE_EXTRUDER,
            postProcessMode = GcodePostProcessMode.PRUSA_STANDARD,
            isBuiltIn = false
        )
        val part = MeshPart("1", "Cube", File("/tmp/cube.stl"), 12, BoundingBox(0f, 0f, 0f, 20f, 20f, 20f), toolhead = 0)
        val cfg = SliceConfig(
            parts = listOf(part),
            machineProfile = genericMachine,
            printProfile = BuiltInProfiles.STANDARD.copy(primeTowerEnabled = true)
        )
        val profile = ForgeSlicerRunner.buildPrusaProfile(cfg)
        assertEquals("0x0,220x0,220x220,0x220", profile.printerOptions["bed_shape"])
        assertEquals("250", profile.printerOptions["max_print_height"])
        assertEquals(1, profile.toolheads.size)
        assertEquals("0", profile.printOptions["wipe_tower"])
        assertEquals("", profile.printerOptions["toolchange_gcode"])
        assertFalse(profile.printerOptions["start_gcode"].orEmpty().contains("M106 P101"))

        val dir = Files.createTempDirectory("forge_std_gcode").toFile()
        try {
            val gcode = File(dir, "plain.gcode")
            val raw = "G90\nG1 X10 Y10 E1.0\n"
            gcode.writeText(raw)
            ForgeSlicerRunner.postProcessGcode(gcode, cfg, SliceResult(gcode, 30, 0.2, 5))
            assertEquals(raw, gcode.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun builtInProfiles_detectsCreator5VsCreator5ProAndRoundTripsPrintProfileJson() {
        assertEquals(BuiltInProfiles.CREATOR_5.id, BuiltInProfiles.detectMachineProfile("Creator 5", 0).id)
        assertEquals(BuiltInProfiles.CREATOR_5_PRO.id, BuiltInProfiles.detectMachineProfile("Creator 5 Pro", 0).id)
        assertEquals(BuiltInProfiles.CREATOR_5_PRO.id, BuiltInProfiles.detectMachineProfile("Creator 5", 1).id)
        assertEquals(MaterialPreset.PA_CF, MaterialPreset.fromName("PA-CF"))
        assertEquals(MaterialPreset.ASA, MaterialPreset.fromName("ASA"))

        val custom = BuiltInProfiles.STANDARD.copy(
            id = "custom_1",
            name = "My Fast PETG",
            infillPercent = 30,
            infillPattern = InfillPattern.GRID,
            supportMode = SupportMode.EVERYWHERE,
            supportStructure = SupportStructure.TREE,
            adhesion = AdhesionMode.BRIM,
            isBuiltIn = false
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val encoded = json.encodeToString(custom)
        val decoded = json.decodeFromString<PrintProfile>(encoded)
        assertEquals(custom, decoded)
        assertTrue(decoded.hasSameSettingsAs(custom.copy(id = "other", name = "Other")))
        assertFalse(decoded.hasSameSettingsAs(BuiltInProfiles.STANDARD))
    }

    @Test
    fun gcodePreviewParser_supportsMoreThanFourToolheads() {
        val sample = """
            M83
            ;LAYER_CHANGE
            ;Z:0.20
            T0
            G1 X10 Y10 Z0.2 E0.5
            T5
            G1 X20 Y10 Z0.2 E0.5
        """.trimIndent()
        val tempFile = Files.createTempFile("forge_multitool_", ".gcode").toFile()
        try {
            tempFile.writeText(sample)
            val preview = GcodePreviewParser.parse(tempFile)
            assertEquals(1, preview.layers.size)
            assertTrue(preview.layers[0].segmentsByTool.containsKey(0))
            assertTrue(preview.layers[0].segmentsByTool.containsKey(5))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun countLayersInGcode_deduplicatesConsecutiveLayerChangeMarkers() {
        val sample = """
            M83
            T0
            ;LAYER_CHANGE
            ;Z:0.20
            ;HEIGHT:0.20
            G1 X10 Y10 E0.5
            ;LAYER_CHANGE
            ;Z:0.40
            ;HEIGHT:0.20
            ;LAYER_CHANGE
            ;Z:0.40
            ;HEIGHT:0.20
            G1 X20 Y20 E0.5
        """.trimIndent()

        val tempFile = Files.createTempFile("forge_dedup_layers_", ".gcode").toFile()
        try {
            tempFile.writeText(sample)
            assertEquals(2, ForgeSlicerRunner.countLayersInGcode(tempFile))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun writeAssembly3mf_weldsSharedVerticesIntoWatertightIndexedMesh() {
        val dir = Files.createTempDirectory("forge_weld_cube").toFile()
        try {
            val stl = File(dir, "cube.stl")
            val cubeTris = floatArrayOf(
                0f, 0f, 0f, 10f, 10f, 0f, 10f, 0f, 0f,
                0f, 0f, 0f, 0f, 10f, 0f, 10f, 10f, 0f,
                0f, 0f, 10f, 10f, 0f, 10f, 10f, 10f, 10f,
                0f, 0f, 10f, 10f, 10f, 10f, 0f, 10f, 10f,
                0f, 0f, 0f, 10f, 0f, 0f, 10f, 0f, 10f,
                0f, 0f, 0f, 10f, 0f, 10f, 0f, 0f, 10f,
                0f, 10f, 0f, 10f, 10f, 10f, 10f, 10f, 0f,
                0f, 10f, 0f, 0f, 10f, 10f, 10f, 10f, 10f,
                0f, 0f, 0f, 0f, 0f, 10f, 0f, 10f, 10f,
                0f, 0f, 0f, 0f, 10f, 10f, 0f, 10f, 0f,
                10f, 0f, 0f, 10f, 10f, 10f, 10f, 0f, 10f,
                10f, 0f, 0f, 10f, 10f, 0f, 10f, 10f, 10f
            )
            val bounds = StlUtils.writeBinaryStl(stl, "Cube", cubeTris)
            val part = MeshPart("1", "Cube", stl, 12, bounds, toolhead = 0)
            val dest3mf = File(dir, "cube_welded.3mf")

            ForgeSlicerRunner.writeAssembly3mf(listOf(part), dest3mf)

            ZipFile(dest3mf).use { zip ->
                val objModel = zip.getInputStream(zip.getEntry("3D/Objects/object_1.model"))
                    .bufferedReader().readText()
                val vertexCount = Regex("""<vertex\s""").findAll(objModel).count()
                val triMatches = Regex("""<triangle v1="(\d+)" v2="(\d+)" v3="(\d+)"/>""").findAll(objModel).toList()

                assertEquals(8, vertexCount)
                assertEquals(12, triMatches.size)
                for (m in triMatches) {
                    val v1 = m.groupValues[1].toInt()
                    val v2 = m.groupValues[2].toInt()
                    val v3 = m.groupValues[3].toInt()
                    assertTrue(v1 in 0..7 && v2 in 0..7 && v3 in 0..7)
                    assertTrue(v1 != v2 && v2 != v3 && v3 != v1)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun import3mf_skipsNegativeAndOtherHelperVolumesAndTracksSourcePaintExtruder() {
        val modelXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <model unit="millimeter" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02">
              <resources>
                <object id="1" name="Body" type="model">
                  <mesh>
                    <vertices>
                      <vertex x="0" y="0" z="0" />
                      <vertex x="10" y="0" z="0" />
                      <vertex x="5" y="10" z="0" />
                      <vertex x="5" y="4" z="8" />
                    </vertices>
                    <triangles>
                      <triangle v1="0" v2="2" v3="1" />
                      <triangle v1="0" v2="1" v3="3" paint_color="8" />
                      <triangle v1="1" v2="2" v3="3" />
                      <triangle v1="2" v2="0" v3="3" />
                    </triangles>
                  </mesh>
                </object>
                <object id="2" name="HoleCut" type="other">
                  <mesh>
                    <vertices>
                      <vertex x="2" y="2" z="0" />
                      <vertex x="4" y="2" z="0" />
                      <vertex x="3" y="4" z="15" />
                    </vertices>
                    <triangles>
                      <triangle v1="0" v2="1" v3="2" />
                    </triangles>
                  </mesh>
                </object>
              </resources>
            </model>
        """.trimIndent()

        val modelSettingsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <config>
              <object id="10">
                <metadata key="extruder" value="1"/>
                <part id="1" subtype="normal_part">
                  <metadata key="name" value="Body"/>
                </part>
                <part id="2" subtype="negative_part">
                  <metadata key="name" value="HoleCut"/>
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

        val outDir = Files.createTempDirectory("forge_neg_filter_test").toFile()
        try {
            val parts = ThreeMfImporter.import3mf(zipBytes.inputStream(), outDir)
            assertEquals(3, parts.size)
            assertEquals("Body", parts[0].name)
            assertFalse(parts[0].isNegativePart)
            assertNull(parts[0].sourcePaintExtruder)
            assertEquals("Body (Color 2)", parts[1].name)
            assertFalse(parts[1].isNegativePart)
            assertEquals(1, parts[1].toolhead)
            assertEquals(2, parts[1].sourcePaintExtruder)
            assertEquals("HoleCut", parts[2].name)
            assertTrue(parts[2].isNegativePart)
            assertNull(parts[2].sourceColorHex)
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun remapPaintColorAttr_and_remap3mfPaintColors_preserveSubdivisionAndRemapExtruders() {
        assertEquals("1C", ForgeSlicerRunner.remapPaintColorAttr("8", mapOf(2 to 4)))
        assertEquals("8", ForgeSlicerRunner.remapPaintColorAttr("1C", mapOf(4 to 2)))
        assertEquals("800A", ForgeSlicerRunner.remapPaintColorAttr("1C00A", mapOf(4 to 2)))
        assertEquals("80883", ForgeSlicerRunner.remapPaintColorAttr("1C01C1C3", mapOf(4 to 2)))

        val dir = Files.createTempDirectory("forge_remap_3mf_test").toFile()
        try {
            val src = File(dir, "src.3mf")
            val dst = File(dir, "dst.3mf")
            val modelXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <model unit="millimeter">
                  <resources>
                    <object id="1" type="model">
                      <mesh>
                        <vertices><vertex x="0" y="0" z="0"/><vertex x="10" y="0" z="0"/><vertex x="0" y="10" z="0"/></vertices>
                        <triangles><triangle v1="0" v2="1" v3="2" paint_color="8"/></triangles>
                      </mesh>
                    </object>
                  </resources>
                </model>
            """.trimIndent()
            ZipOutputStream(src.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("3D/Objects/object_1.model"))
                zos.write(modelXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("Metadata/custom.txt"))
                zos.write("keep-me".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            ForgeSlicerRunner.remap3mfPaintColors(src, dst, mapOf(2 to 4))

            ZipFile(dst).use { zip ->
                val remappedModel = zip.getInputStream(zip.getEntry("3D/Objects/object_1.model"))
                    .bufferedReader().readText()
                val keptMeta = zip.getInputStream(zip.getEntry("Metadata/custom.txt"))
                    .bufferedReader().readText()
                assertTrue(remappedModel.contains("""paint_color="1C""""))
                assertEquals("keep-me", keptMeta)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gcodePreviewParser_tessellatesG2G3ArcsSkipsCustomPurgeAndPreservesWalls() {
        val sample = """
            M83
            T0
            ;TYPE:Custom
            G1 X256 Y0 Z0.2 F6000
            G1 X216 E10 F300
            ;LAYER_CHANGE
            ;Z:0.25
            ;TYPE:External perimeter
            G0 X120 Y120 Z0.25
            G3 X110 Y130 I-10 J0 E1.2
            G2 X120 Y140 I10 J0 E1.2
            ;TYPE:Internal infill
            G1 X112 Y122 E0.2
            G1 X118 Y122 E0.2
            G1 X112 Y124 E0.2
            G1 X118 Y124 E0.2
        """.trimIndent()

        val tempFile = Files.createTempFile("forge_arc_preview_", ".gcode").toFile()
        try {
            tempFile.writeText(sample)
            val preview = GcodePreviewParser.parse(tempFile, maxTotalSegments = 3)
            assertEquals(1, preview.layers.size)
            val layer = preview.layers[0]
            assertEquals(0.25f, layer.zHeight, 0.001f)
            val segs = layer.segmentsByTool[0]!!
            // Two 90-degree radius-10mm arcs (~15.7mm each) tessellate into ~35 segments each,
            // and wall moves are 100% preserved even with maxTotalSegments = 3
            assertTrue(segs.size / 6 > 40)
            // Custom purge line at Y=0 must be excluded
            for (i in segs.indices step 6) {
                assertTrue(segs[i + 1] > 100f)
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun filamentColorMatcher_remapsModelColorsToClosestLoadedPrinterSlots() {
        val b = BoundingBox(0f, 0f, 0f, 10f, 10f, 10f)
        val parts = listOf(
            MeshPart("1", "Body", File("/tmp/body.stl"), 100, b, toolhead = 0, sourceColorHex = "#FFAAD5"),
            MeshPart("2", "Eyes", File("/tmp/eyes.stl"), 50, b, toolhead = 1, sourceColorHex = "#000000", isPaintedInlay = true, sourcePaintExtruder = 2),
            MeshPart("3", "Cutout", File("/tmp/cut.stl"), 20, b, toolhead = 0, isNegativePart = true)
        )
        val slots = listOf(
            com.forge.creator5.lan.FilamentSlotInfo(slotId = 1, hasFilament = true, materialName = "PLA", materialColor = "#0086D6"),
            com.forge.creator5.lan.FilamentSlotInfo(slotId = 2, hasFilament = true, materialName = "PLA", materialColor = "#FFFFFF"),
            com.forge.creator5.lan.FilamentSlotInfo(slotId = 3, hasFilament = false, materialName = "", materialColor = ""),
            com.forge.creator5.lan.FilamentSlotInfo(slotId = 4, hasFilament = true, materialName = "PLA", materialColor = "#1B1B1B")
        )

        val remapped = FilamentColorMatcher.remapPartsToPrinterSlots(parts, slots, maxToolheads = 4)
        // Pink (#FFAAD5) matches White (#FFFFFF, T1) closer than Blue (#0086D6, T0)
        assertEquals(1, remapped[0].toolhead)
        // Black (#000000) matches Charcoal Black (#1B1B1B, T3)
        assertEquals(3, remapped[1].toolhead)
        // Negative part is left unchanged
        assertEquals(0, remapped[2].toolhead)
        assertTrue(remapped[2].isNegativePart)
    }

    @Test
    fun plateArranger_preservesFlexyGroupRelativePositionsWhileSeparatingGroups() {
        // Flexy dragon group: disconnected head (x=0..10) and tail (x=20..35) sharing groupId "dragon_1"
        val head1 = MeshPart(
            id = "h1",
            name = "Head",
            stlFile = File("/tmp/h1.stl"),
            triangleCount = 10,
            bounds = BoundingBox(0f, 0f, 0f, 10f, 10f, 10f),
            groupId = "dragon_1"
        )
        val tail1 = MeshPart(
            id = "t1",
            name = "Tail",
            stlFile = File("/tmp/t1.stl"),
            triangleCount = 10,
            bounds = BoundingBox(20f, 2f, 0f, 35f, 8f, 10f),
            groupId = "dragon_1"
        )
        // Duplicated dragon group starting at identical coordinates with groupId "dragon_2"
        val head2 = head1.copy(id = "h2", groupId = "dragon_2")
        val tail2 = tail1.copy(id = "t2", groupId = "dragon_2")

        val res = PlateArranger.computeGroupArrange(
            parts = listOf(head1, tail1, head2, tail2),
            bedWidthMm = 256f,
            bedDepthMm = 256f,
            gapMm = 6f
        )
        assertTrue(res.fitsOnBed)
        val s1 = res.shiftsByGroup.getValue("dragon_1")
        val s2 = res.shiftsByGroup.getValue("dragon_2")

        // Both parts of dragon_1 share the exact same shift s1, so head->tail relative gap (10mm) is preserved.
        val g1MinX = head1.bounds.minX + s1.dx
        val g1MaxX = tail1.bounds.maxX + s1.dx
        val g1MinY = minOf(head1.bounds.minY, tail1.bounds.minY) + s1.dy
        val g1MaxY = maxOf(head1.bounds.maxY, tail1.bounds.maxY) + s1.dy

        val g2MinX = head2.bounds.minX + s2.dx
        val g2MaxX = tail2.bounds.maxX + s2.dx
        val g2MinY = minOf(head2.bounds.minY, tail2.bounds.minY) + s2.dy
        val g2MaxY = maxOf(head2.bounds.maxY, tail2.bounds.maxY) + s2.dy

        // Groups must not overlap in 2D
        val separatedX = (g1MaxX + 5.9f <= g2MinX) || (g2MaxX + 5.9f <= g1MinX)
        val separatedY = (g1MaxY + 5.9f <= g2MinY) || (g2MaxY + 5.9f <= g1MinY)
        assertTrue(separatedX || separatedY)
    }

    @Test
    fun stlUtils_translateStl_shiftsBinaryStlAndUpdatesBounds() {
        val dir = Files.createTempDirectory("forge_translate_test").toFile()
        try {
            val inFile = File(dir, "in.stl")
            val outFile = File(dir, "out.stl")
            val tris = floatArrayOf(
                0f, 0f, 0f,
                10f, 0f, 0f,
                0f, 5f, 4f
            )
            StlUtils.writeBinaryStl(inFile, "test", tris)
            val shifted = StlUtils.translateStl(inFile, outFile, dx = 15f, dy = -3f, dz = 2f)
            assertEquals(15f, shifted.minX, 0.001f)
            assertEquals(25f, shifted.maxX, 0.001f)
            assertEquals(-3f, shifted.minY, 0.001f)
            assertEquals(2f, shifted.maxY, 0.001f)
            assertEquals(2f, shifted.minZ, 0.001f)
            assertEquals(6f, shifted.maxZ, 0.001f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gcodePreviewParser_extractsTravelMovesAndOrderedToolheadPath() {
        val sample = """
            M83
            T0
            ; Initial travel before first extrusion must be ignored
            G0 X10 Y10 Z0.2
            ;LAYER_CHANGE
            ;Z:0.20
            ;TYPE:External perimeter
            G1 X30 Y10 E1.0
            ; Travel with Z-hop to another island (must be recorded)
            G1 E-0.8 F1800
            G0 Z0.6
            G0 X50 Y50
            G0 Z0.2
            ; Second island extrusion on T1
            T1
            G1 X70 Y50 E1.0
            ;end_gcode
            G1 X150 Y150 E-1.2 F12000
        """.trimIndent()

        val tempFile = Files.createTempFile("forge_travel_preview_", ".gcode").toFile()
        try {
            tempFile.writeText(sample)
            val preview = GcodePreviewParser.parse(tempFile)
            assertEquals(1, preview.layers.size)
            assertEquals(2, preview.totalSegments)
            assertEquals(3, preview.totalTravelSegments)

            val layer = preview.layers[0]
            assertEquals(5, layer.moveCount)
            assertArrayEquals(intArrayOf(0, -1, -1, -1, 1), layer.orderedMoveMeta)
            assertEquals(3 * 6, layer.travelSegments.size)

            // Move 0 starts at (10, 10, 0.2) with T0; move 2 ends after Z-hop at (50, 50, 0.6) keeping T0
            val tipStart = layer.nozzleTipAt(0)!!
            assertEquals(10f, tipStart[0], 0.001f)
            assertEquals(10f, tipStart[1], 0.001f)
            assertEquals(0.2f, tipStart[2], 0.001f)
            assertEquals(0f, tipStart[3], 0.001f)

            val tipMid = layer.nozzleTipAt(3)!!
            assertEquals(50f, tipMid[0], 0.001f)
            assertEquals(50f, tipMid[1], 0.001f)
            assertEquals(0.6f, tipMid[2], 0.001f)
            assertEquals(0f, tipMid[3], 0.001f)

            val tipEnd = layer.nozzleTipAt(5)!!
            assertEquals(70f, tipEnd[0], 0.001f)
            assertEquals(50f, tipEnd[1], 0.001f)
            assertEquals(0.2f, tipEnd[2], 0.001f)
            assertEquals(1f, tipEnd[3], 0.001f)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun stlUtils_computePreviewStride_strictlyCapsHighPolyMeshes() {
        val triCount = 1_199_999
        val budget = 200_000
        val stride = StlUtils.computePreviewStride(triCount, budget)
        assertEquals(6, stride)
        val kept = (triCount + stride - 1) / stride
        assertTrue("kept=$kept must stay <= $budget", kept <= budget)
        assertEquals(1, StlUtils.computePreviewStride(50_000, budget))
    }

    @Test
    fun stlUtils_inspect_handlesPaddedBinaryAsciiCorruptAndNaN() {
        val dir = Files.createTempDirectory("forge_stl_harden_test").toFile()
        try {
            // 1. Padded binary STL (32 extra trailing footer bytes)
            val paddedFile = File(dir, "padded.stl")
            StlUtils.writeBinaryStl(
                paddedFile,
                "padded",
                floatArrayOf(0f, 0f, 0f, 10f, 0f, 0f, 0f, 5f, 2f)
            )
            paddedFile.appendBytes(ByteArray(32) { 0x2A })
            val paddedSummary = StlUtils.inspect(paddedFile)
            assertTrue(paddedSummary.isBinary)
            assertEquals(1, paddedSummary.triangleCount)
            assertEquals(10f, paddedSummary.bounds.maxX, 0.001f)

            // 2. ASCII STL with tabs and spaces
            val asciiFile = File(dir, "ascii.stl")
            asciiFile.writeText(
                """
                solid sample
                  facet normal 0 0 1
                    outer loop
                      vertex${'\t'}1.0  2.0  0.0
                      vertex 11.0 2.0 0.0
                      vertex 1.0 7.0 4.0
                    endloop
                  endfacet
                endsolid sample
                """.trimIndent()
            )
            val asciiSummary = StlUtils.inspect(asciiFile)
            assertFalse(asciiSummary.isBinary)
            assertEquals(1, asciiSummary.triangleCount)
            assertEquals(1f, asciiSummary.bounds.minX, 0.001f)
            assertEquals(11f, asciiSummary.bounds.maxX, 0.001f)
            assertEquals(4f, asciiSummary.bounds.maxZ, 0.001f)

            // 3. Binary STL containing one finite triangle + one NaN triangle
            val nanFile = File(dir, "nan.stl")
            StlUtils.writeBinaryStl(
                nanFile,
                "nan_test",
                floatArrayOf(
                    0f, 0f, 0f, 8f, 0f, 0f, 0f, 4f, 3f,
                    Float.NaN, 1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f
                )
            )
            val nanSummary = StlUtils.inspect(nanFile)
            assertTrue(nanSummary.isBinary)
            assertEquals(1, nanSummary.triangleCount)
            assertTrue(nanSummary.bounds.maxX.isFinite())
            assertEquals(8f, nanSummary.bounds.maxX, 0.001f)

            // 4. ZIP / corrupt binary bytes renamed .stl must return 0 cleanly
            val corruptZipStl = File(dir, "corrupt_zip.stl")
            corruptZipStl.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(200) { 0x11 })
            val corruptSummary = StlUtils.inspect(corruptZipStl)
            assertEquals(0, corruptSummary.triangleCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun modelComplexityAnalyzer_flagsLargeModelsAndHighLayerCountsWithoutFalsePositives() {
        val smallPart = MeshPart(
            id = "s1",
            name = "SmallCube",
            stlFile = File("/tmp/s1.stl"),
            triangleCount = 12_000,
            bounds = BoundingBox(0f, 0f, 0f, 40f, 40f, 30f)
        )
        assertNull(
            ModelComplexityAnalyzer.analyzeModel(
                parts = listOf(smallPart),
                transform = PartTransform(),
                printProfile = BuiltInProfiles.STANDARD
            )
        )

        val tannenbaumPart = MeshPart(
            id = "tb1",
            name = "Tannenbaum",
            stlFile = File("/tmp/tb1.stl"),
            triangleCount = 7_354,
            bounds = BoundingBox(71.97f, 59.0f, 0f, 184.03f, 197.0f, 55.0f)
        )
        val fineWarning = ModelComplexityAnalyzer.analyzeModel(
            parts = listOf(tannenbaumPart),
            transform = PartTransform(),
            printProfile = BuiltInProfiles.FINE
        )
        assertTrue(fineWarning != null && fineWarning.isHighRisk)
        assertTrue(fineWarning!!.message.contains("459 layers") || fineWarning.message.contains("458 layers"))
        assertTrue(fineWarning.message.contains("unstable"))

        val highPolyPart = smallPart.copy(triangleCount = 500_000)
        val polyWarning = ModelComplexityAnalyzer.analyzeModel(
            parts = listOf(highPolyPart),
            transform = PartTransform(),
            printProfile = BuiltInProfiles.STANDARD
        )
        assertTrue(polyWarning != null && polyWarning.isHighRisk)
    }

    @Test
    fun modelComplexityAnalyzer_detectsHeavyArcGcodeAndSkipsUnsafePreview() {
        val dir = Files.createTempDirectory("forge_gcode_complexity").toFile()
        try {
            val smallGcode = File(dir, "small.gcode")
            smallGcode.writeText(
                """
                M83
                G1 X20 Y20 E1.0
                G2 X30 Y30 I10 J0 E0.8
                """.trimIndent()
            )
            val smallRes = ModelComplexityAnalyzer.analyzeSlicedGcode(smallGcode, layerCount = 20)
            assertFalse(smallRes.skipHeavy3dPreview)
            assertNull(smallRes.warningMessage)

            val largeArcGcode = File(dir, "large_arcs.gcode")
            largeArcGcode.bufferedWriter().use { out ->
                out.write("M83\n")
                repeat(85_000) {
                    out.write("G2 X120 Y120 I5 J5 E0.2\n")
                }
            }
            val largeRes = ModelComplexityAnalyzer.analyzeSlicedGcode(largeArcGcode, layerCount = 300)
            assertFalse(largeRes.skipHeavy3dPreview)
            assertEquals(85_000, largeRes.arcMoveCount)
            assertTrue(largeRes.warningMessage?.contains("Large G-code") == true)

            val extremeArcGcode = File(dir, "extreme_arcs.gcode")
            extremeArcGcode.bufferedWriter().use { out ->
                out.write("M83\n")
                repeat(760_000) {
                    out.write("G2 X120 Y120 I5 J5 E0.2\n")
                }
            }
            val extremeRes = ModelComplexityAnalyzer.analyzeSlicedGcode(extremeArcGcode, layerCount = 500)
            assertTrue(extremeRes.skipHeavy3dPreview)
            assertTrue(extremeRes.warningMessage?.contains("3D layer preview was skipped") == true)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun virtualColorMix_alternatesLayersAndInjectsToolchanges() {
        val mix50 = VirtualColorMix(primaryToolhead = 0, secondaryToolhead = 3, primaryRatio = 0.5f)
        assertEquals(listOf(0, 3, 0, 3, 0, 3), (0..5).map { mix50.pickToolheadForLayer(it) })

        val mix25 = VirtualColorMix(primaryToolhead = 0, secondaryToolhead = 3, primaryRatio = 0.25f)
        assertEquals(listOf(0, 3, 3, 3, 0, 3, 3, 3), (0..7).map { mix25.pickToolheadForLayer(it) })

        val dir = Files.createTempDirectory("forge_virtual_mix").toFile()
        try {
            val gcode = File(dir, "mix.gcode")
            gcode.writeText(
                """
                T0
                ;LAYER_CHANGE
                ;Z:0.25
                G1 X10 Y10 E0.5 ; body layer 0
                M104 T0 S130
                T3
                M109 T3 S210
                G1 X12 Y12 E0.5 ; eyes layer 0
                ;LAYER_CHANGE
                ;Z:0.45
                G1 X14 Y14 E0.5 ; eyes layer 1 (stays T3)
                M104 T3 S130
                T0
                M109 T0 S210
                G1 X20 Y20 E0.5 ; body layer 1 (wants T3!)
                ;LAYER_CHANGE
                ;Z:0.65
                G1 X30 Y30 E0.5 ; body layer 2 (wants T0)
                M104 T0 S130
                T3
                M109 T3 S210
                G1 X32 Y32 E0.5 ; eyes layer 2 (stays T3)
                ;end_gcode
                M104 T0 S0
                """.trimIndent()
            )
            val bodyPart = MeshPart(
                id = "1",
                name = "Body",
                stlFile = File(dir, "body.stl"),
                triangleCount = 12,
                bounds = BoundingBox(0f, 0f, 0f, 20f, 20f, 20f),
                toolhead = 0,
                virtualMix = mix50
            )
            val eyesPart = MeshPart(
                id = "2",
                name = "Eyes",
                stlFile = File(dir, "eyes.stl"),
                triangleCount = 12,
                bounds = BoundingBox(5f, 5f, 5f, 8f, 8f, 8f),
                toolhead = 3,
                virtualMix = null
            )
            val cfg = SliceConfig(
                parts = listOf(bodyPart, eyesPart),
                machineProfile = BuiltInProfiles.CREATOR_5,
                printProfile = BuiltInProfiles.STANDARD
            )
            ForgeSlicerRunner.applyVirtualColorMixToGcode(gcode, cfg)
            val lines = gcode.readLines()
            var active = 0
            var bodyL0 = -1; var eyesL0 = -1
            var eyesL1 = -1; var bodyL1 = -1
            var bodyL2 = -1; var eyesL2 = -1
            for (l in lines) {
                val t = l.trim()
                if (t.startsWith("T") && t.drop(1).all { it.isDigit() }) active = t.drop(1).toInt()
                if (l.contains("body layer 0")) bodyL0 = active
                if (l.contains("eyes layer 0")) eyesL0 = active
                if (l.contains("eyes layer 1")) eyesL1 = active
                if (l.contains("body layer 1")) bodyL1 = active
                if (l.contains("body layer 2")) bodyL2 = active
                if (l.contains("eyes layer 2")) eyesL2 = active
            }
            assertEquals(0, bodyL0)
            assertEquals(3, eyesL0)
            assertEquals(3, eyesL1)
            assertEquals(3, bodyL1)
            assertEquals(0, bodyL2)
            assertEquals(3, eyesL2)
            assertFalse(lines.any { it.contains("{if ") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun optimizeToolchangePreheating_injectsLookaheadSkipsShortCooldownAndShutsOffFinishedTool() {
        val dir = Files.createTempDirectory("forge_preheat_opt").toFile()
        try {
            val gcode = File(dir, "preheat.gcode")
            val sb = StringBuilder()
            sb.appendLine(";start_gcode")
            sb.appendLine("M104 T0 S220")
            sb.appendLine("T0")
            sb.appendLine("M109 T0 S220")
            sb.appendLine(";start_gcode end")
            sb.appendLine("G90")
            sb.appendLine("M83")
            sb.appendLine(";LAYER_CHANGE")
            sb.appendLine(";Z:0.25")
            sb.appendLine("G1 X0 Y0 F600")
            sb.appendLine(";LAYER_CHANGE")
            sb.appendLine(";Z:0.45")

            var x = 0
            // ~46s of T0 printing (40 x 10mm at F600 = 10mm/s)
            repeat(40) {
                x += 10
                sb.appendLine("G1 X$x Y0 E0.5 F600")
            }
            // Switch 0: T0 -> T1 (followed by short ~5.75s T1 block)
            sb.appendLine("M104 T0 S130")
            sb.appendLine("M104 T1 S210")
            sb.appendLine("T1")
            sb.appendLine("M109 T1 S210")
            repeat(5) {
                x += 10
                sb.appendLine("G1 X$x Y10 E0.5 F600")
            }
            // Switch 1: T1 -> T0 (followed by long ~40s T0 block)
            sb.appendLine("M104 T1 S130")
            sb.appendLine("M104 T0 S210")
            sb.appendLine("T0")
            sb.appendLine("M109 T0 S210")
            repeat(35) {
                x += 10
                sb.appendLine("G1 X$x Y0 E0.5 F600")
            }
            // Switch 2: T0 -> T1 (followed by short ~5.75s T1 block)
            sb.appendLine("M104 T0 S130")
            sb.appendLine("M104 T1 S210")
            sb.appendLine("T1")
            sb.appendLine("M109 T1 S210")
            repeat(5) {
                x += 10
                sb.appendLine("G1 X$x Y10 E0.5 F600")
            }
            // Switch 3: T1 -> T0 (final T1 retirement)
            sb.appendLine("M104 T1 S130")
            sb.appendLine("M104 T0 S210")
            sb.appendLine("T0")
            sb.appendLine("M109 T0 S210")
            sb.appendLine(";end_gcode")
            sb.appendLine("M104 T0 S0")

            gcode.writeText(sb.toString())

            val partA = MeshPart("1", "Body", File(dir, "a.stl"), 12, BoundingBox(0f, 0f, 0f, 20f, 20f, 20f), toolhead = 0)
            val partB = MeshPart("2", "Eyes", File(dir, "b.stl"), 12, BoundingBox(5f, 5f, 5f, 8f, 8f, 8f), toolhead = 1)
            val cfg = SliceConfig(
                parts = listOf(partA, partB),
                machineProfile = BuiltInProfiles.CREATOR_5,
                printProfile = BuiltInProfiles.STANDARD
            )

            ForgeSlicerRunner.optimizeToolchangePreheating(gcode, cfg, preheatLeadSeconds = 20.0)
            val outLines = gcode.readLines()

            val startEndIdx = outLines.indexOfFirst { it.startsWith(";start_gcode end") }
            val preheat1Idx = outLines.indexOfFirst { it.contains("preheat T1 (30s lookahead)") }
            val firstT1SwitchIdx = outLines.indexOfFirst { it.trim() == "T1" }
            val secondSwitchIdx = outLines.withIndex().first { it.index > firstT1SwitchIdx && it.value.trim() == "T0" }.index
            val preheat2Idx = outLines.indexOfFirst { it.contains("preheat T1 (20s lookahead)") }
            val secondT1SwitchIdx = outLines.withIndex().first { it.index > firstT1SwitchIdx && it.value.trim() == "T1" }.index

            assertTrue("First T1 preheat should be injected after start_gcode end", preheat1Idx > startEndIdx)
            assertTrue("First T1 preheat should appear before first T1 switch", preheat1Idx < firstT1SwitchIdx)
            assertTrue("Second T1 preheat should appear after T1 parked", preheat2Idx > secondSwitchIdx)
            assertTrue("Second T1 preheat should appear before second T1 switch", preheat2Idx < secondT1SwitchIdx)

            // Short T1 eye gaps keep T0 hot (both M104 T0 S130 cooldowns removed)
            assertEquals(0, outLines.count { it.trim() == "M104 T0 S130" })
            // Long T0 gap cools T1 to 130, and final T1 switch shuts T1 completely off (S0)
            assertEquals(1, outLines.count { it.trim() == "M104 T1 S130" })
            assertEquals(1, outLines.count { it.contains("M104 T1 S0 ; tool T1 finished") })
        } finally {
            dir.deleteRecursively()
        }
    }
}


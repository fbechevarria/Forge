package com.forge.creator5.slicer

import org.junit.Assert.assertEquals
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
    fun buildCreator5Profile_generatesValid4ToolheadPrusaConfig() {
        val partA = MeshPart("1", "Body", File("/tmp/body.stl"), 100, BoundingBox(0f, 0f, 0f, 20f, 20f, 10f), toolhead = 0)
        val partB = MeshPart("2", "Trim", File("/tmp/trim.stl"), 50, BoundingBox(0f, 0f, 10f, 20f, 20f, 12f), toolhead = 3)

        val config = SliceConfig(
            parts = listOf(partA, partB),
            quality = QualityPreset.STANDARD,
            infillPercent = 20,
            supportMode = SupportMode.BUILDPLATE,
            supportToolhead = 1,
            adhesion = AdhesionMode.BRIM
        )

        val profile = ForgeSlicerRunner.buildCreator5Profile(config)
        assertEquals("0x0,256x0,256x256,0x256", profile.printerOptions["bed_shape"])
        assertEquals("256", profile.printerOptions["max_print_height"])
        assertEquals("klipper", profile.printerOptions["gcode_flavor"])
        assertEquals("1", profile.printerOptions["use_relative_e_distances"])
        assertEquals("0", profile.printerOptions["single_extruder_multi_material"])
        assertTrue(profile.printerOptions["before_layer_gcode"].orEmpty().contains(";LAYER_CHANGE"))
        assertTrue(profile.printerOptions["before_layer_gcode"].orEmpty().contains(";Z:[layer_z]"))
        assertTrue(profile.printerOptions["start_gcode"].orEmpty().contains("SET_PRESSURE_ADVANCE"))
        assertTrue(profile.printerOptions["end_gcode"].orEmpty().contains("M104 T3 S0"))
        assertEquals("T[next_extruder]", profile.printerOptions["toolchange_gcode"])

        assertEquals("0.2", profile.printOptions["layer_height"])
        assertEquals("20%", profile.printOptions["fill_density"])
        assertEquals("gyroid", profile.printOptions["fill_pattern"])
        assertEquals("0", profile.printOptions["skirts"])
        assertEquals("6", profile.printOptions["brim_width"])
        assertEquals("1", profile.printOptions["support_material"])
        assertEquals("1", profile.printOptions["support_material_buildplate_only"])
        assertEquals("grid", profile.printOptions["support_material_style"])
        // Support toolhead 1 (0-based) -> 2 (1-based in PrusaSlicer)
        assertEquals("2", profile.printOptions["support_material_extruder"])
        assertEquals("2", profile.printOptions["support_material_interface_extruder"])
        assertEquals("1", profile.printOptions["wipe_tower"])

        // Organic supports
        val organicProfile = ForgeSlicerRunner.buildCreator5Profile(
            config.copy(supportStructure = SupportStructure.TREE)
        )
        assertEquals("organic", organicProfile.printOptions["support_material_style"])

        // T2+T3 print with no explicit supportToolhead: defaults support to lowest toolhead (T2 -> 3)
        val t23Config = SliceConfig(
            parts = listOf(partA.copy(toolhead = 2), partB),
            quality = QualityPreset.STANDARD,
            infillPercent = 50,
            supportMode = SupportMode.BUILDPLATE,
            supportToolhead = null
        )
        assertEquals(2, ForgeSlicerRunner.primaryToolhead(t23Config))
        val t23Profile = ForgeSlicerRunner.buildCreator5Profile(t23Config)
        assertEquals("3", t23Profile.printOptions["support_material_extruder"])
        assertEquals("3", t23Profile.printOptions["support_material_interface_extruder"])

        // Prime tower toggle OFF or single-toolhead disables wipe_tower
        val noTower = ForgeSlicerRunner.buildCreator5Profile(config.copy(primeTowerEnabled = false))
        assertEquals("0", noTower.printOptions["wipe_tower"])
        val singleTool = ForgeSlicerRunner.buildCreator5Profile(
            SliceConfig(parts = listOf(partA), primeTowerEnabled = true)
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
                ;start_gcode
                M140 S75
                T0
                ;LAYER_CHANGE
                ;Z:0.20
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
            val byTool = listOf(0.409386, 0.0, 1.02353, 0.730367)
            val stats = SliceResult(
                gcodeFile = gcode,
                estimatedTimeSeconds = 185,
                filamentUsedMeters = byTool.sum(),
                layerCount = 42,
                filamentUsedMetersByTool = byTool
            )

            ForgeSlicerRunner.postProcessCreator5Gcode(gcode, config, stats)
            val text = gcode.readText()

            assertTrue(text.contains("; estimated printing time (normal mode) = 0d 0h 3m 5s"))
            assertTrue(text.contains("; HEADER_BLOCK_START"))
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
            assertTrue(text.contains("; nozzle_diameter = 0.4,0.4,0.4,0.4"))
            assertTrue(text.contains("; single_extruder_multi_material = 0"))
            assertTrue(text.contains("; printable_area = 0x0,256x0,256x256,0x256"))
            assertTrue(text.contains("; enable_prime_tower = 1"))
        } finally {
            dir.deleteRecursively()
        }
    }
}


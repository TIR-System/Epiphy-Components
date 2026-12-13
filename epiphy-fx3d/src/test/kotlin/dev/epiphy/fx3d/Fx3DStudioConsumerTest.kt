// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d

import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7OperationMatrix
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.fx3d.client.EpiphyFx3DClientBootstrap
import dev.epiphy.fx3d.common.Fx3DShapeKind
import dev.epiphy.fx3d.common.Fx3DWorldEnvelopeParser
import dev.epiphy.fx3d.common.PointInstanceShape
import dev.epiphy.fx3d.server.Fx3DCommands
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Fx3DStudioConsumerTest {

    @Test
    fun `fx3d world target produces valid V7 step, flat command, preset and round-trip import`() {
        val worldTarget = EpiphyFx3DClientBootstrap.Fx3DWorldStudioTarget
        val bundle = worldTarget.exportAll(
            mapOf(
                "shape" to "helix",
                "color" to "#5D8AA8",
                "radius" to 4.5,
                "height" to 6.0,
                "stay" to 9.0,
                "speed" to -2.5,
                "blend" to "translucent",
                "seeThrough" to true
            )
        )
        assertTrue(bundle.v7StepJson.isNotBlank())
        assertTrue(bundle.flatCommand.startsWith("/epiphy fx3d here helix"))
        assertTrue(bundle.definePresetJson.isNotBlank())
        assertTrue(bundle.kubeJsSnippet.contains("EpiphyFX3D.sendNear"))

        val v7Obj = JsonParser.parseString(bundle.v7StepJson).asJsonObject
        val rule = V7OperationMatrix.resolve(v7Obj.get("on").asString, v7Obj.get("op").asString)
        assertNotNull(rule)

        val flatTail = bundle.flatCommand.removePrefix("/epiphy fx3d here ").trim()
        val parsedFlat = V7FlatSpecParser.parse(flatTail, Fx3DCommands.SPEC_SCHEMA)
        assertEquals("helix", parsedFlat.freeText().trim())
        val env = Fx3DWorldEnvelopeParser.parsePureEnvelope(parsedFlat.rawValues() + ("kind" to parsedFlat.freeText().trim()))
        assertEquals(Fx3DShapeKind.HELIX, env.shapes.first().kind)

        val fromV7 = worldTarget.importFromText(bundle.v7StepJson)
        assertNotNull(fromV7)
        assertEquals("helix", fromV7!!["shape"])
        assertEquals(-2.5, (fromV7["speed"] as Double), 1e-6)
        assertEquals("translucent", fromV7["blend"])

        val fromFlat = worldTarget.importFromText(bundle.flatCommand)
        assertNotNull(fromFlat)
        assertEquals("helix", fromFlat!!["shape"])
        assertEquals(4.5, (fromFlat["radius"] as Double), 1e-6)
        assertEquals(true, fromFlat["seeThrough"])

        val worldPush = worldTarget.exportAll(
            mapOf(
                "op" to "push",
                "slotId" to "boss_ring",
                "lifeMode" to "persistent",
                "shape" to "poly_ring",
                "radius" to 6.0,
                "stay" to 12.0,
                "blend" to "translucent",
                "color" to "#D65A31"
            )
        )
        val pushProg = V7ProgramParser.parseUntrusted(
            mapOf(
                "format" to 7,
                "owner" to "studio",
                "programId" to "studio:fx3d_push",
                "run" to listOf(Gson().fromJson(worldPush.v7StepJson, Map::class.java) as Map<*, *>)
            )
        )
        assertEquals("push", pushProg.run.single().op)
        assertEquals("boss_ring", pushProg.run.single().target)

        val worldPatch = worldTarget.exportAll(mapOf("op" to "patch", "slotId" to "boss_ring", "radius" to 8.0, "color" to "#FFFFFF"))
        assertEquals("", worldPatch.flatCommand)
        assertEquals("patch", JsonParser.parseString(worldPatch.v7StepJson).asJsonObject.get("op").asString)

        val worldStop = worldTarget.exportAll(mapOf("op" to "stop", "slotId" to "boss_ring"))
        assertTrue(worldStop.flatCommand.contains("/epiphy fx3d stop"))
        assertEquals("stop", worldTarget.importFromText(worldStop.flatCommand)!!["op"])

        // KubeJS 导出回读与查询/非法操作拒绝验证
        val fromKjsSend = worldTarget.importFromText(bundle.kubeJsSnippet)
        assertNotNull(fromKjsSend)
        assertEquals("helix", fromKjsSend!!["shape"])
        assertEquals(4.5, (fromKjsSend["radius"] as Number).toDouble(), 1e-6)
        val fromKjsPatch = worldTarget.importFromText(worldPatch.kubeJsSnippet)
        assertNotNull(fromKjsPatch)
        assertEquals("patch", fromKjsPatch!!["op"])
        assertEquals("boss_ring", fromKjsPatch["slotId"])
        assertTrue(worldTarget.parseImport("/epiphy fx3d status") is dev.epiphy.api.panel.StudioImportOutcome.Rejected)
        assertTrue(worldTarget.parseImport("/epiphy fx3d presets") is dev.epiphy.api.panel.StudioImportOutcome.Rejected)
    }

    @Test
    fun `fx3d point preset target exports define-only manifest with real enum shapes`() {
        val pointTarget = EpiphyFx3DClientBootstrap.Fx3DPointPresetStudioTarget
        val bundle = pointTarget.exportAll(
            mapOf(
                "name" to "ice_crystals",
                "shape" to PointInstanceShape.OCTA.wireName,
                "count" to 24.0,
                "radius" to 5.0,
                "color" to "#4BA8D8"
            )
        )
        assertEquals("", bundle.v7StepJson)
        assertEquals("", bundle.flatCommand)
        assertTrue(bundle.definePresetJson.isNotBlank())
        assertTrue(bundle.kubeJsSnippet.contains("EpiphyNative.upsertV7Program"))

        val root = JsonParser.parseString(bundle.definePresetJson).asJsonObject
        val preset = root.getAsJsonObject("define").getAsJsonObject("presets").getAsJsonObject("studio:ice_crystals")
        assertEquals("fx3d.point_instance", preset.get("capability").asString)
        assertEquals("octa", preset.get("shape").asString)
        assertEquals(24, preset.get("count").asInt)

        val domain = PresetRegistry.domain<Map<String, Any?>>("fx3d.point_instance")
        val tempPresetId = "studio:temp_test_point_preset"
        domain.register(tempPresetId, mapOf("shape" to "quad", "count" to 12))
        try {
            val presetSpec = pointTarget.buildParams().first { it.paramId == "pointPreset" } as StudioParamSpec.PresetRef
            assertTrue(presetSpec.optionsSupplier().any { it.presetId == tempPresetId })
        } finally {
            domain.unregister(tempPresetId)
        }

        val defineManifestMap = Gson().fromJson(bundle.definePresetJson, Map::class.java) as Map<*, *>
        val parsedDefine = V7ProgramParser.parseUntrusted(defineManifestMap)
        assertTrue(parsedDefine.define.presets.containsKey("studio:ice_crystals"))

        val imported = pointTarget.importFromText(bundle.definePresetJson)
        assertNotNull(imported)
        assertEquals("ice_crystals", imported!!["name"])
        assertEquals("octa", imported["shape"])
        assertEquals(24.0, (imported["count"] as Double), 1e-6)
    }

    @Test
    fun `fx3d item target supports bind and unbind without fabricating flat commands`() {
        val itemTarget = EpiphyFx3DClientBootstrap.Fx3DItemStudioTarget
        val bindBundle = itemTarget.exportAll(
            mapOf(
                "target" to "minecraft:netherite_sword",
                "op" to "bind",
                "style" to "ribbon_helix",
                "color" to "#D65A31",
                "scale" to 1.6,
                "speed" to 2.25,
                "glow" to false
            )
        )
        assertEquals("", bindBundle.flatCommand)
        assertTrue(bindBundle.v7StepJson.isNotBlank())
        assertEquals("", bindBundle.definePresetJson)

        val stepObj = JsonParser.parseString(bindBundle.v7StepJson).asJsonObject
        val bindRule = V7OperationMatrix.resolve(stepObj.get("on").asString, stepObj.get("op").asString)
        assertNotNull(bindRule)
        assertTrue(bindRule!!.requiresTarget)
        assertEquals("minecraft:netherite_sword", stepObj.get("target").asString)
        val firstLayer = stepObj.getAsJsonObject("params").getAsJsonArray("layers").get(0).asJsonObject
        assertTrue(firstLayer.getAsJsonObject("geometry").get("radius").asString.endsWith(" px@16"))
        val itemProg = V7ProgramParser.parseUntrusted(
            mapOf(
                "format" to 7,
                "owner" to "studio",
                "programId" to "studio:fx3d_item",
                "run" to listOf(Gson().fromJson(bindBundle.v7StepJson, Map::class.java) as Map<*, *>)
            )
        )
        assertEquals("fx3d.item", itemProg.run.single().on.capabilityId)

        val spriteBundle = itemTarget.exportAll(
            mapOf(
                "target" to "minecraft:diamond_sword",
                "op" to "bind",
                "style" to "sprite_cluster",
                "spreadRadius" to 5.5,
                "count" to 12.0,
                "scale" to 1.0
            )
        )
        val spriteLayer = JsonParser.parseString(spriteBundle.v7StepJson).asJsonObject
            .getAsJsonObject("params").getAsJsonArray("layers").get(0).asJsonObject
        assertEquals(12, spriteLayer.getAsJsonObject("geometry").get("count").asInt)
        assertTrue(spriteLayer.getAsJsonObject("geometry").get("spreadRadius").asString.endsWith(" px@16"))

        val importedBind = itemTarget.importFromText(bindBundle.v7StepJson)
        assertNotNull(importedBind)
        assertEquals("bind", importedBind!!["op"])
        assertEquals("minecraft:netherite_sword", importedBind["target"])
        assertEquals("ribbon_helix", importedBind["style"])
        assertFalse(importedBind["glow"] as Boolean)

        val unbindBundle = itemTarget.exportAll(mapOf("target" to "minecraft:diamond_sword", "op" to "unbind"))
        assertEquals("", unbindBundle.flatCommand)
        assertEquals("", unbindBundle.definePresetJson)
        val unbindObj = JsonParser.parseString(unbindBundle.v7StepJson).asJsonObject
        val unbindRule = V7OperationMatrix.resolve(unbindObj.get("on").asString, unbindObj.get("op").asString)
        assertNotNull(unbindRule)
        assertTrue(unbindRule!!.requiresTarget)
    }
}

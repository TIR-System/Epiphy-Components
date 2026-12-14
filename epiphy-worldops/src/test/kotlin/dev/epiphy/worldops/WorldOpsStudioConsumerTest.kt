// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops

import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7OperationMatrix
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.worldops.panel.WorldOpsPanelContributions
import dev.epiphy.worldops.server.WorldOpsCommands
import dev.epiphy.worldops.server.WorldOpsJsFacade
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WorldOpsStudioConsumerTest {

    private fun countTopLevelArgs(argBody: String): Int {
        if (argBody.isBlank()) return 0
        var count = 1
        var braceDepth = 0
        var parenDepth = 0
        var inQuote = false
        var escaped = false
        for (ch in argBody) {
            if (escaped) {
                escaped = false
                continue
            }
            if (inQuote) {
                if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inQuote = false
                }
                continue
            }
            when (ch) {
                '"' -> inQuote = true
                '{' -> braceDepth++
                '}' -> braceDepth--
                '(' -> parenDepth++
                ')' -> parenDepth--
                ',' -> if (braceDepth == 0 && parenDepth == 0) count++
            }
        }
        return count
    }

    @Test
    fun `world ops studio target exports valid v7, flat commands, real facade calls and round-trips across all 8 ops`() {
        val target = WorldOpsPanelContributions.WorldOpsStudioTarget
        val ops = listOf(
            "purge_fluid",
            "sweep_fluid",
            "replace_blocks",
            "surface_contour",
            "carve",
            "place_structure",
            "cancel",
            "undo"
        )
        val facadeMethods = WorldOpsJsFacade::class.java.declaredMethods
            .groupBy { it.name }
            .mapValues { (_, list) -> list.map { it.parameterCount }.toSet() }
        val kjsCallRegex = Regex("""^EpiphyWorldOps\.([A-Za-z0-9_]+)\((.*)\);$""")

        for (op in ops) {
            val bundle = target.exportAll(
                mapOf(
                    "op" to op,
                    "radius" to 24.0,
                    "padding" to 6.0,
                    "depth" to 10.0,
                    "block" to "minecraft:obsidian",
                    "template" to "minecraft:igloo/top",
                    "jobId" to 42.0,
                    "undo" to true
                )
            )
            assertTrue(bundle.v7StepJson.isNotBlank(), "Empty V7 JSON for $op")
            assertTrue(bundle.flatCommand.startsWith("/epiphy worldops "), "Bad flat cmd for $op: ${bundle.flatCommand}")
            assertEquals("", bundle.definePresetJson)

            val callMatch = kjsCallRegex.matchEntire(bundle.kubeJsSnippet.trim())
            assertNotNull(callMatch, "Invalid KubeJS snippet for $op: ${bundle.kubeJsSnippet}")
            val methodName = callMatch!!.groupValues[1]
            val argCount = countTopLevelArgs(callMatch.groupValues[2])
            val availableArities = facadeMethods[methodName].orEmpty()
            assertTrue(
                argCount in availableArities,
                "KubeJS call $methodName($argCount args) missing on WorldOpsJsFacade (found $availableArities)"
            )

            val v7 = JsonParser.parseString(bundle.v7StepJson).asJsonObject
            val rule = V7OperationMatrix.resolve(v7.get("on").asString, v7.get("op").asString)
            assertNotNull(rule, "Missing V7OperationMatrix rule for world.ops op=$op")
            val stepMap = Gson().fromJson(bundle.v7StepJson, Map::class.java) as Map<*, *>
            val parsedProg = V7ProgramParser.parseUntrusted(
                mapOf(
                    "format" to 7,
                    "owner" to "studio",
                    "programId" to "studio:worldops_$op",
                    "run" to listOf(stepMap)
                )
            )
            assertEquals(op, parsedProg.run.single().op)

            val paramsObj = v7.getAsJsonObject("params")
            if (op == "place_structure") {
                assertEquals("minecraft:igloo/top", paramsObj.get("structure").asString)
            }
            if (op == "sweep_fluid") {
                assertTrue(bundle.flatCommand.startsWith("/epiphy worldops sweep "))
            }

            val afterPrefix = bundle.flatCommand.removePrefix("/epiphy worldops ").trim()
            val tail = afterPrefix.substringAfter(' ', "")
            if (op !in setOf("cancel", "undo")) {
                val optsTail = if (op == "place_structure") tail.substringAfter(' ', "") else tail
                val parsedFlat = V7FlatSpecParser.parse(optsTail, WorldOpsCommands.SPEC_SCHEMA)
                assertEquals(true, parsedFlat.getBoolean("undo", false))
            }

            val fromV7 = target.importFromText(bundle.v7StepJson)
            assertNotNull(fromV7)
            assertEquals(op, fromV7!!["op"])

            val fromFlat = target.importFromText(bundle.flatCommand)
            assertNotNull(fromFlat)
            assertEquals(op, fromFlat!!["op"])
            if (op !in setOf("cancel", "undo")) {
                assertEquals(true, fromFlat["undo"])
            }
        }

        val dirtyBundle = target.exportAll(
            mapOf(
                "op" to "place_structure",
                "template" to "evil/struct\";\nconsole.log(1)",
                "block" to "bad\"block\ninject",
                "jobId" to 999999.0
            )
        )
        assertFalse(dirtyBundle.kubeJsSnippet.contains('\n') || dirtyBundle.kubeJsSnippet.contains('\r'))
        val dirtyJson = JsonParser.parseString(dirtyBundle.v7StepJson).asJsonObject
        assertEquals("minecraft:igloo/top", dirtyJson.getAsJsonObject("params").get("structure").asString)
    }

    @Test
    fun `F03 & P1-05 - world ops preserves custom contour width thickness, structure rotation snap, 64-bit jobIds and rejects queries or invalid inputs`() {
        val target = WorldOpsPanelContributions.WorldOpsStudioTarget

        // 1. surface_contour 自定义 width / thickness 在 V7、Flat、KubeJS 三格式往返保真
        val contourBundle = target.exportAll(
            mapOf(
                "op" to "surface_contour",
                "radius" to 28.0,
                "width" to 7.0,
                "thickness" to 5.0,
                "block" to "minecraft:blackstone",
                "undo" to false
            )
        )
        for (exported in listOf(contourBundle.v7StepJson, contourBundle.flatCommand, contourBundle.kubeJsSnippet)) {
            val outcome = target.parseImport(exported)
            assertTrue(outcome is dev.epiphy.api.panel.StudioImportOutcome.Accepted, "Expected Accepted for: $exported, got $outcome")
            val vals = (outcome as dev.epiphy.api.panel.StudioImportOutcome.Accepted).values
            assertEquals("surface_contour", vals["op"])
            assertEquals(28.0, (vals["radius"] as Number).toDouble(), 1e-6)
            assertEquals(7.0, (vals["width"] as Number).toDouble(), 1e-6)
            assertEquals(5.0, (vals["thickness"] as Number).toDouble(), 1e-6)
            assertEquals("minecraft:blackstone", vals["block"])
            assertEquals(false, vals["undo"])
        }

        // 2. place_structure 完整保留 rotation (270°) 与 snap=false
        val structBundle = target.exportAll(
            mapOf(
                "op" to "place_structure",
                "template" to "minecraft:pillager_outpost/watchtower",
                "rotation" to "270",
                "snap" to false,
                "undo" to true
            )
        )
        for (exported in listOf(structBundle.v7StepJson, structBundle.flatCommand, structBundle.kubeJsSnippet)) {
            val outcome = target.parseImport(exported)
            assertTrue(outcome is dev.epiphy.api.panel.StudioImportOutcome.Accepted, "Expected Accepted for: $exported, got $outcome")
            val vals = (outcome as dev.epiphy.api.panel.StudioImportOutcome.Accepted).values
            assertEquals("place_structure", vals["op"])
            assertEquals("minecraft:pillager_outpost/watchtower", vals["template"])
            assertEquals("270", vals["rotation"])
            assertEquals(false, vals["snap"])
            assertEquals(true, vals["undo"])
        }

        // 3. 大于 10000 的 64-bit 递增 Long 作业编号在 cancel / undo 三格式下完整保留不截断，且 forceUndo 冲突策略三向保真往返
        val bigJobId = "987654321123"
        for (lifeOp in listOf("cancel", "undo")) {
            val lifeBundle = target.exportAll(mapOf("op" to lifeOp, "jobId" to bigJobId, "forceUndo" to false))
            assertTrue(lifeBundle.v7StepJson.contains(bigJobId))
            assertTrue(lifeBundle.flatCommand.contains(bigJobId))
            assertTrue(lifeBundle.kubeJsSnippet.contains(bigJobId))
            for (exported in listOf(lifeBundle.v7StepJson, lifeBundle.flatCommand, lifeBundle.kubeJsSnippet)) {
                val outcome = target.parseImport(exported)
                assertTrue(outcome is dev.epiphy.api.panel.StudioImportOutcome.Accepted, "Expected Accepted for $lifeOp: $exported")
                val vals = (outcome as dev.epiphy.api.panel.StudioImportOutcome.Accepted).values
                assertEquals(lifeOp, vals["op"])
                assertEquals(bigJobId, vals["jobId"].toString())
                if (lifeOp == "undo") {
                    assertEquals(false, vals["forceUndo"])
                }
            }
        }

        val forcedUndoBundle = target.exportAll(mapOf("op" to "undo", "jobId" to bigJobId, "forceUndo" to true))
        assertTrue(forcedUndoBundle.flatCommand.endsWith(" force"))
        assertTrue(forcedUndoBundle.kubeJsSnippet.contains(", true);"))
        for (exported in listOf(forcedUndoBundle.v7StepJson, forcedUndoBundle.flatCommand, forcedUndoBundle.kubeJsSnippet)) {
            val outcome = target.parseImport(exported)
            assertTrue(outcome is dev.epiphy.api.panel.StudioImportOutcome.Accepted, "Expected Accepted for forced undo: $exported")
            val vals = (outcome as dev.epiphy.api.panel.StudioImportOutcome.Accepted).values
            assertEquals("undo", vals["op"])
            assertEquals(bigJobId, vals["jobId"].toString())
            assertEquals(true, vals["forceUndo"])
        }

        // 4. P1-05: 查询指令、批量取消、未知操作与越界参数一律返回 Rejected 且决不回退成 purge_fluid
        val mustRejectSamples = listOf(
            "/epiphy worldops status",
            "/epiphy worldops list",
            "/epiphy worldops help",
            "/epiphy worldops cancel all",
            "/epiphy worldops cancel all confirm",
            "/epiphy worldops unknown_nuke r=32",
            "/epiphy worldops purge r=9999",
            "/epiphy worldops structure \"minecraft:igloo/top\" rotation=45",
            """{"on":"world.ops","op":"unknown_op","params":{"radius":"16 block"}}""",
            """EpiphyWorldOps.cancelAll();"""
        )
        for (bad in mustRejectSamples) {
            val outcome = target.parseImport(bad)
            assertTrue(
                outcome is dev.epiphy.api.panel.StudioImportOutcome.Rejected,
                "Expected Rejected for '$bad', but got $outcome"
            )
            org.junit.jupiter.api.Assertions.assertNull(target.importFromText(bad))
            assertTrue((outcome as dev.epiphy.api.panel.StudioImportOutcome.Rejected).reasonKey.startsWith("epiphy_worldops.studio.import."))
        }

        // 非 world.ops 领域的文本返回 Unmatched（供其他模块能力匹配）
        assertEquals(
            dev.epiphy.api.panel.StudioImportOutcome.Unmatched,
            target.parseImport("/epiphy audio stopall")
        )
    }
}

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
            // Compare editable non-default fields through both consumers.
            val expected = when (op) {
                "cancel", "undo" -> mapOf("jobId" to 42.0)
                "place_structure" -> mapOf("template" to "minecraft:igloo/top")
                "carve" -> mapOf("radius" to 24.0, "depth" to 10.0)
                "replace_blocks", "surface_contour" -> mapOf("radius" to 24.0, "block" to "minecraft:obsidian")
                else -> mapOf("radius" to 24.0, "padding" to 6.0)
            }
            for ((field, value) in expected) {
                assertEquals(value, fromV7[field], "$op V7 field $field")
                assertEquals(value, fromFlat[field], "$op flat field $field")
            }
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
}

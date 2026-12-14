// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio

import dev.epiphy.audio.common.AudioCategory
import dev.epiphy.audio.common.AudioFalloff
import dev.epiphy.audio.server.AudioServerScheduler
import dev.epiphy.audio.server.AudioServerScheduler.AudioPlayRequest
import dev.epiphy.audio.server.AudioServerScheduler.BlockAudioBinding
import java.util.UUID

/**
 * 横向审计 AudioServerScheduler 对声源标识符（soundId / key / tag / group / ownerProgramId / BlockAudioBinding）的存取与停止契约一致性：
 * - Control：无首尾空白的标准标识符在播放、查找及按 tag/group/ownerProgram/soundId/player 停止时均能准确命中并回收句柄；
 * - Red：当入参携带首尾空白（play / bindBlock 本身接受该输入并建立了活跃声源）时，所有按规范化名称执行的查询、
 *   替换清理、分组停止与程序解绑必须作用于同一规范化标识，不得因索引已 trim 而句柄存原串造成残留泄漏或停止失灵。
 */
object AudioIdentifierAudit {
    @JvmStatic
    fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val audio = AudioServerScheduler
        audio.stopAll(fadeOutMs = 0, maxPriority = Int.MAX_VALUE)
        val listener = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val failures = ArrayList<String>()

        try {
            // === 1. Control: 干净无首尾空白的各维选择器均可正常命中并停止 ===
            val cKey = audio.play(AudioPlayRequest("epiphy:ctrl_sfx", key = "ctrl_key", loop = true))
            check(cKey > 0 && audio.findHandle("ctrl_key")?.id == cKey && audio.stopByKey("ctrl_key", 0))
            check(audio.findHandle("ctrl_key") == null)

            val cTag = audio.play(AudioPlayRequest("epiphy:ctrl_sfx", tag = "ctrl_tag", loop = true))
            check(cTag > 0 && audio.stopByTag("ctrl_tag", 0) == 1)

            val cGrp = audio.play(AudioPlayRequest("epiphy:ctrl_sfx", group = "ctrl_group", loop = true))
            check(cGrp > 0 && audio.stopByGroup("ctrl_group", 0) == 1)

            val cProg = audio.play(AudioPlayRequest("epiphy:ctrl_sfx", ownerProgramId = "ctrl_prog", loop = true))
            check(cProg > 0 && audio.stopByOwnerProgram("ctrl_prog", 0) == 1)

            val cSnd = audio.play(AudioPlayRequest("epiphy:ctrl_sound", loop = true))
            check(cSnd > 0)
            checkNotNull(audio.findHandle(cSnd.toString())).activeListeners.add(listener)
            check(audio.stopForPlayers(setOf(listener), "epiphy:ctrl_sound", 0) == 1)
            check(audio.stopBySoundId("epiphy:ctrl_sound", fadeOutMs = 0) == 1)
            check(audio.snapshotHandles().isEmpty())
            println("Control: canonical clean identifiers match and clean up across all stop selectors")

            // === 2. 等价首尾空白输入：验证存储规范化与全部兄弟停止入口的一致性 ===
            val kId = audio.play(AudioPlayRequest(" epiphy:padded_key_sfx ", key = " padded_key ", loop = true))
            check(kId > 0 && audio.findHandle("padded_key")?.id == kId)
            val storedKeyHandle = checkNotNull(audio.findHandle(kId.toString()))
            if (storedKeyHandle.request.key != "padded_key" || storedKeyHandle.request.soundId != "epiphy:padded_key_sfx") {
                failures.add(
                    "Stored AudioHandle retained untrimmed key/soundId ('${storedKeyHandle.request.key}', '${storedKeyHandle.request.soundId}'), " +
                        "causing removeHandleLocked keyIndex mismatch and replacement fade mismatch"
                )
            }
            audio.stopById(kId, 0)

            val tId = audio.play(AudioPlayRequest("epiphy:pad_sfx", tag = " pad_tag ", loop = true))
            check(tId > 0)
            if (audio.stopByTag("pad_tag", 0) != 1 || audio.findHandle(tId.toString()) != null) {
                failures.add("stopByTag('pad_tag') failed to stop handle registered with tag=' pad_tag '")
                audio.stopById(tId, 0)
            }

            val gId = audio.play(AudioPlayRequest("epiphy:pad_sfx", group = " pad_group ", loop = true))
            check(gId > 0)
            if (audio.stopByGroup("pad_group", 0) != 1 || audio.findHandle(gId.toString()) != null) {
                failures.add("stopByGroup('pad_group') failed to stop handle registered with group=' pad_group '")
                audio.stopById(gId, 0)
            }

            val pId = audio.play(AudioPlayRequest("epiphy:pad_sfx", ownerProgramId = " pad_prog ", loop = true))
            check(pId > 0)
            val boundOk = audio.bindBlock(
                BlockAudioBinding(
                    blockId = "minecraft:note_block",
                    ownerProgramId = " pad_prog ",
                    soundId = " epiphy:pad_block_sfx ",
                    group = " pad_group ",
                    category = AudioCategory.RECORDS,
                    falloff = AudioFalloff.LINEAR,
                    volume = 1.0f,
                    pitch = 1.0f,
                    range = 16.0f,
                    loop = true,
                    fadeInMs = 0,
                    fadeOutMs = 100,
                    duckVanillaMusic = false,
                    priority = 2,
                    mergeClusters = true
                )
            )
            check(boundOk)
            val stoppedByProg = audio.stopByOwnerProgram("pad_prog", 0)
            val stillBound = audio.unbindBlock("minecraft:note_block")
            if (stoppedByProg < 2 || stillBound || audio.findHandle(pId.toString()) != null) {
                failures.add(
                    "stopByOwnerProgram('pad_prog') missed padded handle or BlockAudioBinding " +
                        "(stoppedCount=$stoppedByProg, blockBindingLeaked=$stillBound)"
                )
                audio.stopById(pId, 0)
            }

            val sId = audio.play(AudioPlayRequest(" epiphy:padded_target_sfx ", loop = true))
            check(sId > 0)
            checkNotNull(audio.findHandle(sId.toString())).activeListeners.add(listener)
            val stoppedForPlayer = audio.stopForPlayers(setOf(listener), "epiphy:padded_target_sfx", 0)
            val stoppedBySound = audio.stopBySoundId("epiphy:padded_target_sfx", fadeOutMs = 0)
            if (stoppedForPlayer != 1 || stoppedBySound != 1 || audio.findHandle(sId.toString()) != null) {
                failures.add(
                    "stopForPlayers / stopBySoundId missed handle registered with padded soundId " +
                        "(stoppedForPlayer=$stoppedForPlayer, stoppedBySound=$stoppedBySound)"
                )
                audio.stopById(sId, 0)
            }

            println("Padded identifier audit completed with ${failures.size} failure(s)")
            if (failures.isNotEmpty()) {
                throw IllegalStateException("Audio identifier normalization contract violated:\n  - " + failures.joinToString("\n  - "))
            }
        } finally {
            audio.unbindBlock("minecraft:note_block")
            audio.stopAll(fadeOutMs = 0, maxPriority = Int.MAX_VALUE)
        }
    }
}

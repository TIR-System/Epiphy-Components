package dev.epiphy.audio

import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.audio.server.AudioServerScheduler
import dev.epiphy.audio.server.AudioServerScheduler.AudioPlayRequest

/** Run in a fresh JVM. A rejected replacement must preserve the old handle and its key. */
object AudioReplacementAudit {
    @JvmStatic
    fun main(args: Array<String>) {
        val audio = AudioServerScheduler
        val previous = AudioPlayRequest("epiphy:review", key = "replaced", loop = true)
        val first = audio.play(previous)
        check(first > 0)
        val second = audio.play(previous)
        check(second > 0 && second != first && audio.findHandle("replaced")?.id == second)
        println("Control: accepted same-key update selects the new handle")

        repeat(AudioConstants.MAX_PLAYER_HANDLES_SERVER) { i ->
            check(audio.play(previous.copy(key = "reserved-$i", isPlayerTier = true, priority = 8)) > 0)
        }
        val weak = previous.copy(isPlayerTier = true, priority = 1)
        check(audio.play(weak.copy(key = "other")) == -1)
        check(audio.findHandle("replaced")?.id == second)
        println("Control: unrelated rejection preserves active playback")

        val outcome = audio.play(weak)
        val current = audio.findHandle("replaced")?.id
        println("Same-key replacement: result=$outcome old=$second current=$current")
        check(outcome == -1 && current == second && audio.findHandle(second.toString()) != null) {
            "Rejected same-key replacement lost previous handle or key"
        }
    }
}

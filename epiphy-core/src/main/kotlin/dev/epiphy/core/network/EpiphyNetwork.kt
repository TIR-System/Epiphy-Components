// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.network
import dev.epiphy.core.util.runCatchingNonFatal

import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.core.EpiphyRuntime
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.network.NetworkDirection
import net.minecraftforge.network.NetworkEvent
import net.minecraftforge.network.NetworkRegistry
import net.minecraftforge.network.PacketDistributor
import net.minecraftforge.network.simple.SimpleChannel
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Supplier

/**
 * `epiphy:main` 原生二进制多路复用网络主通道。
 *
 * 工作机制：
 * 1. 基于单一 `SimpleChannel` 提供按规范化 `subChannel` 路由的双向二进制帧（`MuxS2CPacket` 与 `MuxC2SPacket`），
 *    各独立模块（如 `epiphy-surface2d`、`epiphy-bus`、`epiphy-fx3d`）各自注册子通道回调而无需相互引用；
 * 2. 在编解码层强制约束子通道名长度与单帧最大字节数（S2C 上限 [MAX_S2C_FRAME_BYTES]，C2S 上限 [MAX_C2S_FRAME_BYTES]），
 *    并在服务端对每个玩家维护每秒 C2S 收包配额窗口，超限包直接丢弃并记录限频告警；
 * 3. 收包后统一通过 `NetworkEvent.Context.enqueueWork` 投递至对应端主线程执行。
 *
 * 已知边界：
 * - 单帧载荷若超过对应方向字节上限会在编码侧抛出 `IllegalArgumentException` 或在解码侧截断拒绝，大体积静态资源应走资源包而非实时网络帧；
 * - 未完成 [register]（`FMLCommonSetupEvent`）且未挂载单元测试环回钩子时调用发送方法会安全返回 `false`。
 */
object EpiphyNetwork {
    const val MAX_SUBCHANNEL_LEN: Int = 64
    const val MAX_S2C_FRAME_BYTES: Int = 262_144
    const val MAX_C2S_FRAME_BYTES: Int = 65_536
    const val MAX_C2S_PACKETS_PER_SEC: Int = 48

    private val SUBCHANNEL_REGEX = Regex("""^[a-z0-9_.:/-]{1,64}$""")

    fun interface S2CFrameHandler {
        fun onClientFrame(subChannel: String, payload: ByteArray)
    }

    fun interface C2SFrameHandler {
        fun onServerFrame(sender: ServerPlayer, subChannel: String, payload: ByteArray)
    }

    data class MuxS2CPacket(
        val subChannel: String,
        val payload: ByteArray
    )

    data class MuxC2SPacket(
        val subChannel: String,
        val payload: ByteArray
    )

    private class PlayerRateWindow(
        @Volatile var windowStartMs: Long,
        @Volatile var count: Int
    )

    @Volatile
    private var initialized = false

    lateinit var channel: SimpleChannel
        private set

    private val s2cHandlers = ConcurrentHashMap<String, S2CFrameHandler>()
    private val c2sHandlers = ConcurrentHashMap<String, C2SFrameHandler>()
    private val c2sRateWindows = ConcurrentHashMap<String, PlayerRateWindow>()

    @Volatile
    internal var s2cLoopbackForTest: ((ServerPlayer?, String, ByteArray) -> Unit)? = null

    @Volatile
    internal var c2sLoopbackForTest: ((String, ByteArray) -> Unit)? = null

    fun normalizeSubChannel(raw: String): String {
        val norm = raw.trim().lowercase(Locale.ROOT)
        require(SUBCHANNEL_REGEX.matches(norm)) {
            "Invalid EpiphyNetwork subChannel '$raw' (must match ${SUBCHANNEL_REGEX.pattern})"
        }
        return norm
    }

    fun registerS2CHandler(subChannel: String, handler: S2CFrameHandler) {
        s2cHandlers[normalizeSubChannel(subChannel)] = handler
    }

    fun unregisterS2CHandler(subChannel: String) {
        s2cHandlers.remove(subChannel.trim().lowercase(Locale.ROOT))
    }

    fun registerC2SHandler(subChannel: String, handler: C2SFrameHandler) {
        c2sHandlers[normalizeSubChannel(subChannel)] = handler
    }

    fun unregisterC2SHandler(subChannel: String) {
        c2sHandlers.remove(subChannel.trim().lowercase(Locale.ROOT))
    }

    fun clearPlayerRateWindow(uuidKey: String) {
        if (uuidKey.isNotEmpty()) {
            c2sRateWindows.remove(uuidKey)
        }
    }

    fun clearAllRateWindows() {
        c2sRateWindows.clear()
    }

    @Synchronized
    fun register() {
        if (initialized) return
        val ver = EpiphyProtocolSpec.MAIN_NETWORK_PROTOCOL_VERSION
        val ch = NetworkRegistry.newSimpleChannel(
            ResourceLocation.tryParse(EpiphyProtocolSpec.MAIN_NETWORK_CHANNEL)!!,
            { ver },
            { remote -> remote == ver || remote == NetworkRegistry.ABSENT.version() || remote == NetworkRegistry.ACCEPTVANILLA },
            { remote -> remote == ver || remote == NetworkRegistry.ABSENT.version() || remote == NetworkRegistry.ACCEPTVANILLA }
        )

        ch.messageBuilder(MuxS2CPacket::class.java, 0, NetworkDirection.PLAY_TO_CLIENT)
            .encoder(::encodeS2C)
            .decoder(::decodeS2C)
            .consumerNetworkThread(::handleS2C)
            .add()
        ch.messageBuilder(MuxC2SPacket::class.java, 1, NetworkDirection.PLAY_TO_SERVER)
            .encoder(::encodeC2S)
            .decoder(::decodeC2S)
            .consumerNetworkThread(::handleC2S)
            .add()

        channel = ch
        initialized = true
    }

    fun sendToPlayer(player: ServerPlayer, subChannel: String, payload: ByteArray): Boolean {
        val norm = normalizeSubChannel(subChannel)
        require(payload.size <= MAX_S2C_FRAME_BYTES) {
            "S2C payload on '$norm' (${payload.size} bytes) exceeds cap $MAX_S2C_FRAME_BYTES"
        }
        return sendNormalizedToPlayer(player, norm, payload)
    }

    private fun sendNormalizedToPlayer(player: ServerPlayer, normSubChannel: String, payload: ByteArray): Boolean {
        val loopback = s2cLoopbackForTest
        if (loopback != null) {
            loopback.invoke(player, normSubChannel, payload.copyOf())
            return true
        }
        if (!initialized) return false
        channel.send(PacketDistributor.PLAYER.with { player }, MuxS2CPacket(normSubChannel, payload))
        return true
    }

    fun sendNear(
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        subChannel: String,
        payload: ByteArray
    ): Int {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !radius.isFinite() || radius <= 0.0) return 0
        val norm = normalizeSubChannel(subChannel)
        require(payload.size <= MAX_S2C_FRAME_BYTES) {
            "S2C payload on '$norm' (${payload.size} bytes) exceeds cap $MAX_S2C_FRAME_BYTES"
        }
        val rSq = radius * radius
        var sent = 0
        for (p in level.players()) {
            if (p.isRemoved) continue
            val dx = p.x - x
            val dy = p.y - y
            val dz = p.z - z
            if (dx * dx + dy * dy + dz * dz <= rSq) {
                if (sendNormalizedToPlayer(p, norm, payload)) {
                    sent++
                }
            }
        }
        return sent
    }

    fun sendToDimension(level: ServerLevel, subChannel: String, payload: ByteArray): Int {
        val norm = normalizeSubChannel(subChannel)
        require(payload.size <= MAX_S2C_FRAME_BYTES) {
            "S2C payload on '$norm' (${payload.size} bytes) exceeds cap $MAX_S2C_FRAME_BYTES"
        }
        var sent = 0
        for (p in level.players()) {
            if (!p.isRemoved && sendNormalizedToPlayer(p, norm, payload)) {
                sent++
            }
        }
        return sent
    }

    fun sendToServer(subChannel: String, payload: ByteArray): Boolean {
        val norm = normalizeSubChannel(subChannel)
        require(payload.size <= MAX_C2S_FRAME_BYTES) {
            "C2S payload on '$norm' (${payload.size} bytes) exceeds cap $MAX_C2S_FRAME_BYTES"
        }
        val loopback = c2sLoopbackForTest
        if (loopback != null) {
            loopback.invoke(norm, payload.copyOf())
            return true
        }
        if (!initialized) return false
        channel.sendToServer(MuxC2SPacket(norm, payload))
        return true
    }

    /**
     * 供无头单元测试直接触发已注册的客户端 S2C 帧回调（受 JUnit 调用栈门禁保护）。
     */
    fun dispatchS2CForTest(subChannel: String, payload: ByteArray): Boolean {
        requireJUnitTestStack()
        val norm = normalizeSubChannel(subChannel)
        val handler = s2cHandlers[norm] ?: return false
        handler.onClientFrame(norm, payload.copyOf())
        return true
    }

    /**
     * 供无头单元测试挂载内存收发环回钩子（受 JUnit 调用栈门禁保护）。
     */
    fun setLoopbackHooksForTest(
        s2cHook: ((ServerPlayer?, String, ByteArray) -> Unit)?,
        c2sHook: ((String, ByteArray) -> Unit)? = null
    ) {
        requireJUnitTestStack()
        s2cLoopbackForTest = s2cHook
        c2sLoopbackForTest = c2sHook
    }

    private fun requireJUnitTestStack() {
        val inJUnit = StackWalker.getInstance().walk { frames ->
            frames.anyMatch { it.className.startsWith("org.junit.") }
        }
        if (!inJUnit) {
            throw SecurityException("Test-only EpiphyNetwork hook invoked outside JUnit test runner")
        }
    }

    private fun encodeS2C(pkt: MuxS2CPacket, buf: FriendlyByteBuf) {
        buf.writeUtf(pkt.subChannel, MAX_SUBCHANNEL_LEN)
        buf.writeByteArray(pkt.payload)
    }

    internal fun validateWireSubChannelOrNull(raw: String): String? {
        val norm = raw.trim().lowercase(Locale.ROOT)
        return if (SUBCHANNEL_REGEX.matches(norm)) norm else null
    }

    private fun decodeS2C(buf: FriendlyByteBuf): MuxS2CPacket {
        val sub = validateWireSubChannelOrNull(buf.readUtf(MAX_SUBCHANNEL_LEN)).orEmpty()
        val data = buf.readByteArray(MAX_S2C_FRAME_BYTES)
        return MuxS2CPacket(sub, data)
    }

    private fun handleS2C(pkt: MuxS2CPacket, ctxSupplier: Supplier<NetworkEvent.Context>) {
        val ctx = ctxSupplier.get()
        if (pkt.subChannel.isEmpty()) {
            ctx.packetHandled = true
            return
        }
        ctx.enqueueWork {
            val handler = s2cHandlers[pkt.subChannel]
            if (handler != null) {
                runCatchingNonFatal { handler.onClientFrame(pkt.subChannel, pkt.payload) }
                    .onFailure { ex ->
                        EpiphyRuntime.ensureInitialized()
                        EpiphyRuntime.logEngine.warn(
                            "EpiphyNetwork",
                            "S2CHandlerError:${pkt.subChannel}",
                            "Client frame handler for '${pkt.subChannel}' failed: ${ex.message ?: ex::class.java.simpleName}"
                        )
                    }
            }
        }
        ctx.packetHandled = true
    }

    private fun encodeC2S(pkt: MuxC2SPacket, buf: FriendlyByteBuf) {
        buf.writeUtf(pkt.subChannel, MAX_SUBCHANNEL_LEN)
        buf.writeByteArray(pkt.payload)
    }

    private fun decodeC2S(buf: FriendlyByteBuf): MuxC2SPacket {
        val sub = validateWireSubChannelOrNull(buf.readUtf(MAX_SUBCHANNEL_LEN)).orEmpty()
        val data = buf.readByteArray(MAX_C2S_FRAME_BYTES)
        return MuxC2SPacket(sub, data)
    }

    private fun handleC2S(pkt: MuxC2SPacket, ctxSupplier: Supplier<NetworkEvent.Context>) {
        val ctx = ctxSupplier.get()
        val sender = ctx.sender
        if (sender == null || pkt.subChannel.isEmpty()) {
            ctx.packetHandled = true
            return
        }
        if (!allowPlayerC2SRate(sender.stringUUID)) {
            EpiphyRuntime.ensureInitialized()
            EpiphyRuntime.logEngine.warn(
                "EpiphyNetwork",
                "C2SRateLimit:${sender.stringUUID}",
                "Dropped C2S packet on '${pkt.subChannel}' from '${sender.gameProfile.name}': exceeded $MAX_C2S_PACKETS_PER_SEC pkt/s"
            )
            ctx.packetHandled = true
            return
        }
        ctx.enqueueWork {
            if (sender.isRemoved) return@enqueueWork
            val handler = c2sHandlers[pkt.subChannel] ?: return@enqueueWork
            runCatchingNonFatal { handler.onServerFrame(sender, pkt.subChannel, pkt.payload) }
                .onFailure { ex ->
                    EpiphyRuntime.ensureInitialized()
                    EpiphyRuntime.logEngine.warn(
                        "EpiphyNetwork",
                        "C2SHandlerError:${pkt.subChannel}",
                        "Server frame handler for '${pkt.subChannel}' failed: ${ex.message ?: ex::class.java.simpleName}"
                    )
                }
        }
        ctx.packetHandled = true
    }

    internal fun allowPlayerC2SRate(uuidKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (c2sRateWindows.size > 512) {
            c2sRateWindows.entries.removeIf { nowMs - it.value.windowStartMs > 10_000L }
        }
        val win = c2sRateWindows.computeIfAbsent(uuidKey) { PlayerRateWindow(nowMs, 0) }
        synchronized(win) {
            if (nowMs - win.windowStartMs >= 1_000L) {
                win.windowStartMs = nowMs
                win.count = 1
                return true
            }
            if (win.count >= MAX_C2S_PACKETS_PER_SEC) {
                return false
            }
            win.count++
            return true
        }
    }
}

// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.StudioMediaAssetEntry
import dev.epiphy.surface2d.client.panel.PanelIndustrialWidgets
import dev.epiphy.surface2d.client.panel.PanelMotionController
import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.ScissorStack
import dev.epiphy.surface2d.client.panel.tr
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.resources.ResourceLocation
import net.minecraft.sounds.SoundEvent
import net.minecraft.world.item.RecordItem
import net.minecraftforge.registries.ForgeRegistries
import org.lwjgl.glfw.GLFW
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * 三源可视化音频浏览器弹窗：原版与 Mod 音效（读取字幕本地化/唱片名与路径分类）、客户端本地 `file:` 目录扫描与外部别名编辑器、服务端 `server:` 共享资产。
 *
 * 架构与已知边界：
 * - 通过 `:epiphy-api` 的 `StudioMediaHostSpi` 零耦合对接音频模块；
 * - 当未安装 `epiphy-audio` 时，原版/Mod 标签页仍可通过原版 `SoundManager` 执行基础 UI 试听；
 * - 已知边界：首次展开服务端标签页会按需触发一次目录查询，目录数据受服务端限流刷新频率约束。
 */
class AudioBrowserModal(
    initialSoundId: String,
    private val scissorStack: ScissorStack,
    private val readOnlyLocked: Boolean = false,
    private val onSelect: (soundId: String) -> Unit,
    private val onCancel: () -> Unit
) {

    enum class SourceTab { VANILLA_MOD, LOCAL_FILE, SERVER_SHARED }

    private var activeTab: SourceTab = when {
        initialSoundId.startsWith("file:", ignoreCase = true) -> SourceTab.LOCAL_FILE
        initialSoundId.startsWith("server:", ignoreCase = true) -> SourceTab.SERVER_SHARED
        else -> SourceTab.VANILLA_MOD
    }

    private val motion = PanelMotionController()
    private val wipeScratch = FloatArray(2)
    private val listScrollbar = PanelIndustrialWidgets.PanelScrollbar()

    private val vanillaEntries: List<StudioMediaAssetEntry>
    private var displayedEntries: List<StudioMediaAssetEntry> = emptyList()
    private var selectedSoundId: String = initialSoundId.trim()
    private var searchQuery: String = ""
    private var aliasInput: String = ""
    private var focusedField: Int = 0 // 0=search, 1=alias
    private var scrollRow: Int = 0
    private var lastFallbackSound: SimpleSoundInstance? = null
    private var lastCatalogVersion: Long = 0L

    private var modalX = 0
    private var modalY = 0
    private var modalW = 460
    private var modalH = 296
    private var listX = 0
    private var listY = 0
    private var listW = 440
    private var listH = 160
    private val visibleRows: Int get() = max(3, listH / 18)

    private data class ClickBox(val x: Int, val y: Int, val w: Int, val h: Int, val action: () -> Unit)
    private val clickBoxes = ArrayList<ClickBox>()

    init {
        vanillaEntries = buildVanillaCatalog()
        val host = ControlPanelRegistry.studioMediaHost()
        lastCatalogVersion = host?.serverSharedCatalogVersion() ?: 0L
        if (activeTab == SourceTab.SERVER_SHARED) {
            host?.requestRefreshServerSharedAudio()
        }
        rebuildDisplayedList()
    }

    private fun buildVanillaCatalog(): List<StudioMediaAssetEntry> {
        val mc = Minecraft.getInstance()
        val sm = mc.soundManager
        // 从 RecordItem 收集唱片物品名补全 music_disc.* 描述
        val discTitles = HashMap<String, String>()
        for (entry in ForgeRegistries.ITEMS.entries) {
            val item = entry.value
            if (item is RecordItem) {
                val rl = ForgeRegistries.SOUND_EVENTS.getKey(item.sound) ?: continue
                discTitles[rl.toString()] = item.displayName.string
            }
        }
        val out = ArrayList<StudioMediaAssetEntry>(512)
        for (entry in ForgeRegistries.SOUND_EVENTS.entries) {
            val rl = entry.key.location()
            val id = rl.toString()
            val subtitle = sm.getSoundEvent(rl)?.subtitle?.string?.takeIf { it.isNotBlank() }
            val discName = discTitles[id]
            val category = rl.path.substringBefore('.')
            val display = subtitle ?: discName ?: id.substringAfter(':')
            val detail = "${rl.namespace} · $category"
            out.add(StudioMediaAssetEntry(id = id, sourceKind = "vanilla", displayName = display, detail = detail))
        }
        return out.sortedBy { it.id }
    }

    private fun rebuildDisplayedList() {
        val host = ControlPanelRegistry.studioMediaHost()
        val raw = when (activeTab) {
            SourceTab.VANILLA_MOD -> vanillaEntries
            SourceTab.LOCAL_FILE -> {
                val files = host?.listLocalAudioFiles().orEmpty()
                val aliases = host?.listLocalAudioAliases().orEmpty()
                val aliasEntries = aliases.map { (k, v) ->
                    StudioMediaAssetEntry(id = "alias:$k", sourceKind = "alias", displayName = "[$k] -> $v", detail = "ALIAS", cachedLocally = true)
                }
                aliasEntries + files
            }
            SourceTab.SERVER_SHARED -> host?.listServerSharedAudio().orEmpty()
        }
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        displayedEntries = if (q.isEmpty()) raw else raw.filter {
            it.id.lowercase(Locale.ROOT).contains(q) ||
                it.displayName.lowercase(Locale.ROOT).contains(q) ||
                it.detail.lowercase(Locale.ROOT).contains(q)
        }
        val maxScroll = max(0, displayedEntries.size - visibleRows)
        scrollRow = scrollRow.coerceIn(0, maxScroll)
    }

    fun render(g: GuiGraphics, font: Font, screenW: Int, screenH: Int, mouseX: Int, mouseY: Int) {
        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetTabX = 0.0,
            targetTabW = 0.0,
            targetScrollY = 0.0,
            toastVisible = false
        )
        clickBoxes.clear()
        val host = ControlPanelRegistry.studioMediaHost()
        if (activeTab == SourceTab.SERVER_SHARED && host != null) {
            val ver = host.serverSharedCatalogVersion()
            if (ver != lastCatalogVersion) {
                lastCatalogVersion = ver
                rebuildDisplayedList()
            }
        }
        modalW = min(screenW - 24, 480)
        modalH = min(screenH - 24, 304)
        modalX = (screenW - modalW) / 2
        modalY = (screenH - modalH) / 2

        g.fill(0, 0, screenW, screenH, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, modalX, modalY, modalW, modalH, anchorColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(font, tr("epiphy_surface2d.studio.audio.browserTitle"), modalX + 10, modalY + 8, PanelTheme.TEXT_INK, false)
        drawBtn(g, font, modalX + modalW - 26, modalY + 5, 16, 16, "×", false, mouseX, mouseY) {
            stopAnyAudition()
            onCancel()
        }

        // 三源标签页
        val tabs = listOf(
            SourceTab.VANILLA_MOD to tr("epiphy_surface2d.studio.audio.tabVanilla"),
            SourceTab.LOCAL_FILE to tr("epiphy_surface2d.studio.audio.tabLocal"),
            SourceTab.SERVER_SHARED to tr("epiphy_surface2d.studio.audio.tabServer")
        )
        var tx = modalX + 10
        val ty = modalY + 23
        val tabW = (modalW - 20 - 8) / 3
        for ((tab, lbl) in tabs) {
            val sel = activeTab == tab
            drawBtn(g, font, tx, ty, tabW, 16, lbl, sel, mouseX, mouseY) {
                activeTab = tab
                scrollRow = 0
                if (tab == SourceTab.SERVER_SHARED) {
                    ControlPanelRegistry.studioMediaHost()?.requestRefreshServerSharedAudio()
                }
                rebuildDisplayedList()
            }
            tx += tabW + 4
        }

        // 搜索栏 + 辅助操作按钮（本地标签页含刷新与打开目录，服务端含刷新）
        val searchY = modalY + 44
        val refreshLabel = tr("epiphy_surface2d.panel.eom.refreshBtn")
        val refreshBtnW = if (activeTab == SourceTab.LOCAL_FILE) min(64, font.width(refreshLabel) + 12) else 0
        val extraBtnLabel = when (activeTab) {
            SourceTab.LOCAL_FILE -> tr("epiphy_surface2d.studio.audio.openFolderBtn")
            SourceTab.SERVER_SHARED -> refreshLabel
            else -> tr("epiphy_surface2d.studio.audio.stopAuditionBtn")
        }
        val extraW = min(110, font.width(extraBtnLabel) + 12)
        val extraGap = if (refreshBtnW > 0) refreshBtnW + 4 else 0
        val searchW = modalW - 20 - extraW - extraGap - 6
        val searchX = modalX + 10
        g.fill(searchX, searchY, searchX + searchW, searchY + 16, PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(
            g,
            searchX,
            searchY,
            searchW,
            16,
            if (focusedField == 0) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
        )
        val searchDisp = if (searchQuery.isEmpty() && focusedField != 0) tr("epiphy_surface2d.studio.audio.searchHint") else (searchQuery + if (focusedField == 0) "|" else "")
        g.drawString(font, font.plainSubstrByWidth(searchDisp, searchW - 8), searchX + 4, searchY + 4, if (searchQuery.isEmpty() && focusedField != 0) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK, false)
        clickBoxes.add(ClickBox(searchX, searchY, searchW, 16) { focusedField = 0 })

        var actionX = searchX + searchW + 6
        if (refreshBtnW > 0) {
            drawBtn(g, font, actionX, searchY, refreshBtnW, 16, refreshLabel, false, mouseX, mouseY) {
                rebuildDisplayedList()
            }
            actionX += refreshBtnW + 4
        }
        drawBtn(g, font, actionX, searchY, extraW, 16, extraBtnLabel, false, mouseX, mouseY) {
            when (activeTab) {
                SourceTab.LOCAL_FILE -> host?.openLocalAudioDirectory()
                SourceTab.SERVER_SHARED -> {
                    host?.requestRefreshServerSharedAudio()
                    rebuildDisplayedList()
                }
                else -> stopAnyAudition()
            }
        }

        // 若是 Local File Tab，展示列表并仅在非只读模式下提供别名编辑器
        val showAliasBar = activeTab == SourceTab.LOCAL_FILE && host != null && !readOnlyLocked
        listX = modalX + 10
        listY = modalY + 64
        listW = modalW - 20
        listH = modalH - (if (showAliasBar) 124 else 98)

        g.fill(listX, listY, listX + listW, listY + listH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, listX, listY, listW, listH, PanelTheme.LINE_CARD_BORDER)

        val innerListW = listW - 10
        val activePlaying = host?.activeAuditionSoundId()
        if (displayedEntries.isEmpty()) {
            val emptyKey = when (activeTab) {
                SourceTab.LOCAL_FILE -> "epiphy_surface2d.studio.audio.emptyLocal"
                SourceTab.SERVER_SHARED -> "epiphy_surface2d.studio.audio.emptyServer"
                else -> "epiphy_surface2d.studio.audio.emptyVanilla"
            }
            g.drawString(font, font.plainSubstrByWidth(tr(emptyKey), innerListW - 16), listX + 8, listY + 12, PanelTheme.TEXT_CAPTION, false)
        } else {
            scissorStack.pushRect(g, listX + 1, listY + 1, innerListW, listH - 2)
            try {
                val endIdx = min(displayedEntries.size, scrollRow + visibleRows)
                for (i in scrollRow until endIdx) {
                    val item = displayedEntries[i]
                    val ry = listY + (i - scrollRow) * 18 + 2
                    val selected = item.id == selectedSoundId
                    val hasDeleteBtn = item.sourceKind == "alias" && !readOnlyLocked && host != null
                    val actionsW = if (hasDeleteBtn) 44 else 26
                    val hovered = mouseX in listX until (listX + innerListW - actionsW) && mouseY in ry until (ry + 16)
                    val rowBg = when {
                        selected -> PanelTheme.ACCENT_ORANGE
                        hovered -> PanelTheme.PAPER_CARD_HOVER
                        else -> PanelTheme.PAPER_CARD
                    }
                    g.fill(listX + 2, ry, listX + innerListW - actionsW, ry + 16, rowBg)
                    val fg = if (selected) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_INK
                    val subFg = if (selected) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_CAPTION
                    val sizeSuffix = if (item.sizeBytes > 0L) " · ${formatBytes(item.sizeBytes)}" else ""
                    val badge = when (item.sourceKind) {
                        "alias" -> " [${tr("epiphy_surface2d.studio.audio.badgeAlias")}]"
                        "server" -> if (item.cachedLocally) " [${tr("epiphy_surface2d.studio.audio.badgeCached")}]" else " [${tr("epiphy_surface2d.studio.audio.badgeRemote")}]"
                        else -> ""
                    }
                    val mainTxt = "${item.displayName} (${item.id})$sizeSuffix$badge"
                    g.drawString(font, font.plainSubstrByWidth(mainTxt, innerListW - actionsW - 84), listX + 6, ry + 4, fg, false)
                    val detailW = font.width(item.detail)
                    if (detailW < 76) {
                        g.drawString(font, item.detail, listX + innerListW - actionsW - detailW - 2, ry + 4, subFg, false)
                    }
                    clickBoxes.add(ClickBox(listX + 2, ry, innerListW - actionsW - 2, 16) {
                        selectedSoundId = item.id
                    })

                    if (hasDeleteBtn) {
                        drawBtn(g, font, listX + innerListW - 42, ry, 16, 16, "×", false, mouseX, mouseY) {
                            val aliasKey = item.id.removePrefix("alias:")
                            if (host?.deleteLocalAudioAlias(aliasKey) == true) {
                                if (selectedSoundId == item.id) {
                                    selectedSoundId = ""
                                }
                                rebuildDisplayedList()
                            }
                        }
                    }

                    // 每行自带 ▶ / ■ 试听按钮
                    val isPlayingThis = activePlaying != null && activePlaying == item.id
                    val audLbl = if (isPlayingThis) "■" else "▶"
                    drawBtn(g, font, listX + innerListW - 24, ry, 20, 16, audLbl, isPlayingThis, mouseX, mouseY) {
                        if (isPlayingThis) {
                            stopAnyAudition()
                        } else {
                            playAudition(item.id)
                        }
                    }
                }
            } finally {
                g.flush()
                scissorStack.pop(g)
            }
        }
        listScrollbar.render(
            g = g,
            x = listX + listW - 8,
            y = listY + 2,
            trackH = listH - 4,
            viewportH = visibleRows,
            contentH = max(visibleRows, displayedEntries.size),
            scrollY = scrollRow.toDouble(),
            mouseX = mouseX,
            mouseY = mouseY
        )

        // 本地外部音频别名定义行
        if (showAliasBar) {
            val aliasY = listY + listH + 6
            val aliasLabel = tr("epiphy_surface2d.studio.audio.aliasLabel")
            val lblW = min(90, font.width(aliasLabel) + 6)
            g.drawString(font, aliasLabel, modalX + 10, aliasY + 4, PanelTheme.TEXT_BODY, false)
            val inpX = modalX + 10 + lblW
            val bindBtnW = 72
            val inpW = max(60, modalW - 20 - lblW - bindBtnW - 6)
            g.fill(inpX, aliasY, inpX + inpW, aliasY + 16, PanelTheme.PAPER_INPUT)
            PanelTheme.drawOutline(
                g,
                inpX,
                aliasY,
                inpW,
                16,
                if (focusedField == 1) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
            )
            val aDisp = if (aliasInput.isEmpty() && focusedField != 1) tr("epiphy_surface2d.studio.audio.aliasHint") else (aliasInput + if (focusedField == 1) "|" else "")
            g.drawString(font, font.plainSubstrByWidth(aDisp, inpW - 8), inpX + 4, aliasY + 4, if (aliasInput.isEmpty() && focusedField != 1) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK, false)
            clickBoxes.add(ClickBox(inpX, aliasY, inpW, 16) { focusedField = 1 })

            drawBtn(g, font, inpX + inpW + 6, aliasY, bindBtnW, 16, tr("epiphy_surface2d.studio.audio.bindAliasBtn"), false, mouseX, mouseY) {
                val targetRef = selectedSoundId.takeIf { it.startsWith("file:") || it.startsWith("server:") }
                if (targetRef != null && aliasInput.isNotBlank() && host?.upsertLocalAudioAlias(aliasInput, targetRef) == true) {
                    aliasInput = ""
                    rebuildDisplayedList()
                }
            }
        }

        // 底部确认 / 取消
        val btnY = modalY + modalH - 22
        val btnW = 68
        val confirmX = modalX + modalW - btnW - 10
        val cancelX = confirmX - btnW - 8
        drawBtn(g, font, cancelX, btnY, btnW, 16, tr("epiphy_surface2d.panel.footer.cancelBtn"), false, mouseX, mouseY) {
            stopAnyAudition()
            onCancel()
        }
        drawBtn(g, font, confirmX, btnY, btnW, 16, tr("epiphy_surface2d.studio.picker.confirmBtn"), true, mouseX, mouseY) {
            stopAnyAudition()
            if (selectedSoundId.isNotBlank()) onSelect(selectedSoundId) else onCancel()
        }
    }

    private fun playAudition(soundId: String) {
        val host = ControlPanelRegistry.studioMediaHost()
        if (host != null) {
            host.auditionSound(soundId, 1.0f, 1.0f, 24.0f, "smooth", false)
            return
        }
        // 未安装 epiphy-audio 时的原版音效安全试听降级
        val rl = ResourceLocation.tryParse(soundId) ?: return
        val evt: SoundEvent = ForgeRegistries.SOUND_EVENTS.getValue(rl) ?: return
        stopAnyAudition()
        val inst = SimpleSoundInstance.forUI(evt, 1.0f, 1.0f)
        lastFallbackSound = inst
        Minecraft.getInstance().soundManager.play(inst)
    }

    private fun stopAnyAudition() {
        ControlPanelRegistry.studioMediaHost()?.stopAudition()
        val prev = lastFallbackSound
        lastFallbackSound = null
        if (prev != null) {
            Minecraft.getInstance().soundManager.stop(prev)
        }
    }

    private fun drawBtn(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        label: String,
        primary: Boolean,
        mx: Int,
        my: Int,
        onClick: () -> Unit
    ) {
        val hov = mx in x until (x + w) && my in y until (y + h)
        PanelIndustrialWidgets.drawChamferButton(
            g = g,
            font = font,
            motion = motion,
            wipeSpanScratch = wipeScratch,
            id = "aud.$x.$y.$w",
            label = label,
            x = x,
            y = y,
            w = w,
            h = h,
            hovered = hov,
            primary = primary
        )
        clickBoxes.add(ClickBox(x, y, w, h, onClick))
    }

    fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return true
        if (listScrollbar.mouseClicked(mouseX, mouseY, scrollRow.toDouble()) { next ->
                val maxScroll = max(0, displayedEntries.size - visibleRows)
                scrollRow = kotlin.math.round(next).toInt().coerceIn(0, maxScroll)
            }
        ) {
            return true
        }
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        if (mx < modalX - 6 || mx > modalX + modalW + 6 || my < modalY - 6 || my > modalY + modalH + 6) {
            stopAnyAudition()
            onCancel()
            return true
        }
        val hit = clickBoxes.asReversed().firstOrNull { mx in it.x until (it.x + it.w) && my in it.y until (it.y + it.h) }
        hit?.action?.invoke()
        return true
    }

    fun mouseDragged(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return false
        if (listScrollbar.dragging) {
            listScrollbar.mouseDragged(mouseY) { next ->
                val maxScroll = max(0, displayedEntries.size - visibleRows)
                scrollRow = kotlin.math.round(next).toInt().coerceIn(0, maxScroll)
            }
            return true
        }
        return false
    }

    fun mouseReleased() {
        listScrollbar.mouseReleased()
    }

    fun mouseScrolled(delta: Double): Boolean {
        val maxScroll = max(0, displayedEntries.size - visibleRows)
        val step = if (delta > 0) -2 else 2
        scrollRow = (scrollRow + step).coerceIn(0, maxScroll)
        return true
    }

    fun charTyped(codePoint: Char): Boolean {
        if (!SharedConstants.isAllowedChatCharacter(codePoint)) return true
        if (focusedField == 1) {
            aliasInput = (aliasInput + codePoint).take(48)
        } else {
            searchQuery = (searchQuery + codePoint).take(96)
            scrollRow = 0
            rebuildDisplayedList()
        }
        return true
    }

    fun keyPressed(keyCode: Int): Boolean {
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            stopAnyAudition()
            onCancel()
            return true
        }
        if (keyCode == GLFW.GLFW_KEY_BACKSPACE) {
            if (focusedField == 1) {
                aliasInput = aliasInput.dropLast(1)
            } else {
                searchQuery = searchQuery.dropLast(1)
                scrollRow = 0
                rebuildDisplayedList()
            }
            return true
        }
        if (Screen.isPaste(keyCode)) {
            val pasted = Minecraft.getInstance().keyboardHandler.clipboard.filter(SharedConstants::isAllowedChatCharacter)
            if (focusedField == 1) {
                aliasInput = (aliasInput + pasted).take(48)
            } else {
                searchQuery = (searchQuery + pasted).take(96)
                scrollRow = 0
                rebuildDisplayedList()
            }
            return true
        }
        if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
            if (selectedSoundId.isNotBlank()) {
                stopAnyAudition()
                onSelect(selectedSoundId)
            }
        }
        return true
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1fMB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "${bytes / 1024L}KB"
        else -> "${bytes}B"
    }
}

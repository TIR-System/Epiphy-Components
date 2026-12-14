// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.core.storage.EpiphyDataManager
import dev.epiphy.surface2d.client.EpiphySurface2DClientBootstrap
import dev.epiphy.surface2d.client.panel.studio.StudioDraftStorage
import dev.epiphy.surface2d.client.panel.studio.StudioViewModel
import java.nio.file.Files

/**
 * 校验 Studio「另存为副本」（suggestNonConflictingTitle + saveDraftAsCopy）的数据不覆盖契约：
 * - Control：对 ASCII 标题、Unicode 标题及已生成的副本连续执行另存为副本时，始终创建新草稿并完整保留所有既有草稿数据与目标归属；
 * - Red：当候选槽位饱和或在同一毫秒连续派生副本时，suggestNonConflictingTitle 返回的任何非空名称均不得与磁盘已有草稿冲突，
 *   saveDraftAsCopy 更不得静默覆写任何既有草稿的内容或 targetId（若确实无可用槽位，允许显式返回失败而保持原草稿完好）。
 */
object DraftCopySafetyAudit {
    @JvmStatic
    fun main(args: Array<String>) {
        val tempRoot = Files.createTempDirectory("epiphy_draft_copy_audit_")
        val mgr = EpiphyDataManager(tempRoot)
        StudioDraftStorage.setDataManagerForTest(mgr)
        val failures = ArrayList<String>()

        try {
            val hudTarget = EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget
            val blkTarget = EpiphySurface2DClientBootstrap.Surface2DBlockStudioTarget
            val vm = StudioViewModel(
                modeProvider = { BusOperatingMode.GOVERNED_CORE_BUS },
                targetsSupplier = { listOf(hudTarget, blkTarget) }
            )
            vm.initialize("surface2d.hud")

            // Exercise the interval between publication and the caller recording its receipt.
            for (kind in listOf("create", "copy", "restore")) {
                val name = "receipt_$kind"
                val peer = mapOf("title" to "B")
                if (kind == "restore") {
                    check(StudioDraftStorage.saveDraft(name, "surface2d.hud", mapOf("title" to "A")))
                    check(StudioDraftStorage.deleteDraft(name))
                }
                vm.setParamValue("surface2d.hud", "title", "A")
                StudioDraftStorage.setExclusiveIoHooksForTest(publisher = { tmp, dest ->
                    Files.createLink(dest, tmp)
                    check(StudioDraftStorage.saveDraft(name, "surface2d.hud", peer))
                })
                try {
                    when (kind) {
                        "restore" -> if (StudioDraftStorage.restoreLastDeletedDraft()?.values?.get("title") != "A")
                            failures.add("restore returned the next writer's data")
                        "copy" -> check(vm.saveDraftAsCopy(name))
                        else -> check(vm.requestSaveDraftInteractive(name))
                    }
                } finally {
                    StudioDraftStorage.setExclusiveIoHooksForTest()
                }
                if (kind != "restore") {
                    vm.setParamValue("surface2d.hud", "title", "C")
                    if (vm.requestSaveDraftInteractive(name) || vm.pendingOverwriteDraftTitle != name ||
                        StudioDraftStorage.loadDraft(name)?.values?.get("title") != "B")
                        failures.add("$kind adopted the next writer's revision")
                    vm.cancelOverwriteDraft()
                }
            }
            val conflict = "changed_twice"
            fun otherWrite(text: String) = check(StudioDraftStorage.saveDraft(conflict, "surface2d.hud", mapOf("title" to text)))
            otherWrite("first")
            check(!vm.requestSaveDraftInteractive(conflict))
            otherWrite("second")
            if (vm.confirmOverwriteDraft() || StudioDraftStorage.loadDraft(conflict)?.values?.get("title") != "second")
                failures.add("confirmation overwrote an unseen revision")
            vm.cancelOverwriteDraft()
            check(vm.loadDraft(conflict))
            otherWrite("third")
            if (vm.deleteDraft(conflict) || !StudioDraftStorage.draftExists(conflict))
                failures.add("deleted a newer revision than the loaded session")
            val listed = StudioDraftStorage.listDraftSummaries().single { it.fileSlug == conflict }
            otherWrite("fourth")
            check(!vm.deleteDraft(conflict, listed.revisionToken))
            check(StudioDraftStorage.loadDraft(conflict)?.values?.get("title") == "fourth")
            check(vm.deleteDraft(conflict, StudioDraftStorage.readDraftRevisionToken(conflict)))
            check(StudioDraftStorage.restoreLastDeletedDraft()?.values?.get("title") == "fourth")
            var publications = 0
            for (i in 1..12) check(StudioDraftStorage.saveDraft(if (i == 1) "dense" else "dense_$i", "surface2d.hud", mapOf("title" to "busy")))
            StudioDraftStorage.setExclusiveIoHooksForTest(publisher = { tmp, dest ->
                publications++
                Files.createLink(dest, tmp)
            })
            try {
                check(vm.saveDraftAsCopy("dense"))
                if (publications != 1) failures.add("occupied names caused $publications publication attempts")
            } finally {
                StudioDraftStorage.setExclusiveIoHooksForTest()
            }

            // === 1. Control: ASCII、中文标题与跨目标同名基底下的副本派生均保留全部原草稿 ===
            check(StudioDraftStorage.saveDraft("banner", "surface2d.block", mapOf("title" to "ORIG_BLOCK_BANNER")))
            check(StudioDraftStorage.saveDraft("开场标牌", "surface2d.hud", mapOf("title" to "ORIG_CN_HUD")))

            vm.setParamValue("surface2d.hud", "title", "HUD_COPY_1")
            check(vm.saveDraftAsCopy("banner"))
            val firstCopySlug = checkNotNull(vm.loadedDraftSlug)

            vm.setParamValue("surface2d.hud", "title", "HUD_COPY_2")
            check(vm.saveDraftAsCopy(vm.currentDraftTitle))
            val secondCopySlug = checkNotNull(vm.loadedDraftSlug)

            vm.setParamValue("surface2d.hud", "title", "CN_COPY_1")
            check(vm.saveDraftAsCopy("开场标牌"))

            check(firstCopySlug != "banner" && secondCopySlug != firstCopySlug)
            val origBlock = checkNotNull(StudioDraftStorage.loadDraft("banner"))
            val origCn = checkNotNull(StudioDraftStorage.loadDraft("开场标牌"))
            check(origBlock.targetId == "surface2d.block" && origBlock.values["title"] == "ORIG_BLOCK_BANNER")
            check(origCn.targetId == "surface2d.hud" && origCn.values["title"] == "ORIG_CN_HUD")
            check(StudioDraftStorage.loadDraft(firstCopySlug)?.values?.get("title") == "HUD_COPY_1")
            check(StudioDraftStorage.loadDraft(secondCopySlug)?.values?.get("title") == "HUD_COPY_2")
            println("Control: normal ASCII, Unicode, and chained draft copies preserve all existing drafts")

            // === 2. 候选编号饱和与连续副本派生时的防覆盖契约 ===
            val expectedContentBySlug = LinkedHashMap<String, String>()
            fun seedProtectedDraft(title: String, marker: String) {
                check(StudioDraftStorage.saveDraft(title, "surface2d.block", mapOf("title" to marker)))
                val slug = checkNotNull(StudioDraftStorage.sanitizeDraftName(title))
                expectedContentBySlug[slug] = marker
            }

            seedProtectedDraft("clip", "PROTECTED_BASE")
            for (idx in 2..999) {
                seedProtectedDraft("clip_$idx", "PROTECTED_$idx")
            }

            // 连续执行最多 6 次副本保存：无论内部采用扩展序号、随机后缀还是耗尽后拒绝，
            // (a) suggestNonConflictingTitle 返回的非空标题绝不能指向已存在的草稿；
            // (b) 之前已落盘的任何草稿（含刚刚上一步成功创建的副本）绝不能被下一步 saveDraftAsCopy 覆写！
            for (attempt in 1..6) {
                val probed = StudioDraftStorage.suggestNonConflictingTitle("clip")
                if (probed != null && StudioDraftStorage.draftExists(probed)) {
                    failures.add(
                        "suggestNonConflictingTitle('clip') returned already-existing draft '$probed' on attempt $attempt"
                    )
                }
                val newMarker = "COPY_ATTEMPT_$attempt"
                vm.setParamValue("surface2d.hud", "title", newMarker)
                val saved = vm.saveDraftAsCopy("clip")
                if (saved) {
                    val savedSlug = checkNotNull(vm.loadedDraftSlug)
                    val previousMarker = expectedContentBySlug[savedSlug]
                    if (previousMarker != null) {
                        val onDiskNow = StudioDraftStorage.loadDraft(savedSlug)?.values?.get("title")
                        failures.add(
                            "saveDraftAsCopy('clip') silently overwrote existing draft '$savedSlug' " +
                                "(was '$previousMarker', now '$onDiskNow')"
                        )
                    } else {
                        expectedContentBySlug[savedSlug] = newMarker
                    }
                }
            }

            println("Saturated draft copy safety check completed with ${failures.size} violation(s)")

            // 2. Exclusive create vs overwrite storage contract + concurrent TOCTOU non-overwrite stress
            val createdFirst = StudioDraftStorage.createNewDraftExclusive(
                "exclusive_probe",
                "surface2d.hud",
                mapOf("title" to "ORIGINAL_BYTES")
            )
            if (createdFirst != StudioDraftStorage.ExclusiveCreateStatus.CREATED) {
                failures.add("createNewDraftExclusive failed on non-existent target: $createdFirst")
            }
            val duplicateReject = StudioDraftStorage.createNewDraftExclusive(
                "exclusive_probe",
                "surface2d.hud",
                mapOf("title" to "INTRUDER_OVERWRITE")
            )
            if (duplicateReject != StudioDraftStorage.ExclusiveCreateStatus.ALREADY_EXISTS) {
                failures.add("createNewDraftExclusive did not reject existing target with ALREADY_EXISTS: $duplicateReject")
            }
            val intact = StudioDraftStorage.loadDraft("exclusive_probe")?.values?.get("title")
            if (intact != "ORIGINAL_BYTES") {
                failures.add("createNewDraftExclusive mutated existing draft bytes: got '$intact'")
            }

            // Concurrent saveDraftAsCopyExclusive: 8 threads race on the exact same base name; zero overwrites permitted
            val raceThreads = 8
            val copiesPerThread = 6
            val readyLatch = java.util.concurrent.CountDownLatch(raceThreads)
            val goLatch = java.util.concurrent.CountDownLatch(1)
            val createdBySlug = java.util.concurrent.ConcurrentHashMap<String, String>()
            val raceErrors = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val racePool = java.util.concurrent.Executors.newFixedThreadPool(raceThreads)
            try {
                val futs = (0 until raceThreads).map { tid ->
                    racePool.submit {
                        readyLatch.countDown()
                        goLatch.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        for (k in 0 until copiesPerThread) {
                            val marker = "RACE_T${tid}_K${k}"
                            val created = StudioDraftStorage.saveDraftAsCopyExclusive(
                                "race_clip",
                                "surface2d.hud",
                                mapOf("title" to marker)
                            )
                            if (created == null) {
                                raceErrors.add("Concurrent saveDraftAsCopyExclusive returned null for $marker")
                            } else {
                                val prev = createdBySlug.putIfAbsent(created.fileSlug, marker)
                                if (prev != null) {
                                    raceErrors.add("Concurrent saveDraftAsCopyExclusive collided on slug '${created.fileSlug}' ($prev vs $marker)")
                                }
                            }
                        }
                    }
                }
                readyLatch.await(10, java.util.concurrent.TimeUnit.SECONDS)
                goLatch.countDown()
                futs.forEach { it.get() }
            } finally {
                racePool.shutdownNow()
            }
            if (raceErrors.isNotEmpty()) {
                failures.addAll(raceErrors)
            }
            for ((slug, expectedMarker) in createdBySlug) {
                val diskMarker = StudioDraftStorage.loadDraft(slug)?.values?.get("title")
                if (diskMarker != expectedMarker) {
                    failures.add("Concurrent copy '$slug' content corrupted/overwritten: expected '$expectedMarker', got '$diskMarker'")
                }
            }

            // Concurrent restoreLastDeletedDraft vs external creator occupying the same slug
            if (StudioDraftStorage.createNewDraftExclusive("restore_race", "surface2d.hud", mapOf("title" to "DELETED_ORIG"))
                != StudioDraftStorage.ExclusiveCreateStatus.CREATED
            ) {
                failures.add("Failed to seed restore_race draft")
            }
            if (!StudioDraftStorage.deleteDraft("restore_race")) {
                failures.add("Failed to delete restore_race draft")
            }
            if (StudioDraftStorage.createNewDraftExclusive("restore_race", "surface2d.hud", mapOf("title" to "EXTERNAL_NEW_OWNER"))
                != StudioDraftStorage.ExclusiveCreateStatus.CREATED
            ) {
                failures.add("Failed to seed external conflicting draft on restore_race")
            }
            val restored = StudioDraftStorage.restoreLastDeletedDraft()
            if (restored == null) {
                failures.add("restoreLastDeletedDraft failed when original slug was concurrently occupied")
            } else {
                val externalNow = StudioDraftStorage.loadDraft("restore_race")?.values?.get("title")
                if (externalNow != "EXTERNAL_NEW_OWNER") {
                    failures.add("restoreLastDeletedDraft overwrote externally created draft: now '$externalNow'")
                }
                if (restored.fileSlug == "restore_race" || restored.values["title"] != "DELETED_ORIG") {
                    failures.add("restoreLastDeletedDraft did not relocate intact backup to non-conflicting slug: $restored")
                }
            }

            // 3. Ownership & failure-mode contracts:
            // 3a. Open denied (AccessDeniedException before ownership acquired) must NOT delete existing draft
            if (StudioDraftStorage.createNewDraftExclusive("owned_guard", "surface2d.hud", mapOf("title" to "PRECIOUS_EXISTING"))
                != StudioDraftStorage.ExclusiveCreateStatus.CREATED
            ) {
                failures.add("Failed to seed owned_guard draft")
            }
            try {
                StudioDraftStorage.setExclusiveIoHooksForTest(
                    opener = { p -> throw java.nio.file.AccessDeniedException(p.toString(), null, "simulated open denial") }
                )
                val openDeniedStatus = StudioDraftStorage.createNewDraftExclusive("owned_guard", "surface2d.hud", mapOf("title" to "OVERWRITE_ATTEMPT"))
                if (openDeniedStatus != StudioDraftStorage.ExclusiveCreateStatus.INVALID_OR_IO_ERROR) {
                    failures.add("Expected INVALID_OR_IO_ERROR on AccessDeniedException during open, got $openDeniedStatus")
                }
            } finally {
                StudioDraftStorage.setExclusiveIoHooksForTest()
            }
            val afterOpenDenied = StudioDraftStorage.loadDraft("owned_guard")?.values?.get("title")
            if (afterOpenDenied != "PRECIOUS_EXISTING") {
                failures.add("Open-phase AccessDeniedException deleted or altered existing draft 'owned_guard': now '$afterOpenDenied'")
            }

            // 3b. Partial write after ownership acquired MUST clean up newly created incomplete file
            try {
                StudioDraftStorage.setExclusiveIoHooksForTest(
                    opener = { p ->
                        val real = java.nio.file.Files.newByteChannel(
                            p,
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE
                        )
                        object : java.nio.channels.SeekableByteChannel by real {
                            override fun write(src: java.nio.ByteBuffer): Int {
                                // Write a partial prefix then fail with IOException
                                val half = src.slice().limit(minOf(4, src.remaining()))
                                real.write(half)
                                throw java.io.IOException("simulated mid-write disk error")
                            }
                        }
                    }
                )
                val partialStatus = StudioDraftStorage.createNewDraftExclusive("partial_fail_target", "surface2d.hud", mapOf("title" to "HALF_WRITTEN"))
                if (partialStatus != StudioDraftStorage.ExclusiveCreateStatus.INVALID_OR_IO_ERROR) {
                    failures.add("Expected INVALID_OR_IO_ERROR on partial write failure, got $partialStatus")
                }
            } finally {
                StudioDraftStorage.setExclusiveIoHooksForTest()
            }
            if (StudioDraftStorage.draftExists("partial_fail_target")) {
                failures.add("Partial write failure left uncleaned half-written draft 'partial_fail_target' on disk")
            }

            // 3c. Cleanup failure after partial write must not mask INVALID_OR_IO_ERROR or throw uncaught exception
            try {
                StudioDraftStorage.setExclusiveIoHooksForTest(
                    opener = { p ->
                        val real = java.nio.file.Files.newByteChannel(
                            p,
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE
                        )
                        object : java.nio.channels.SeekableByteChannel by real {
                            override fun write(src: java.nio.ByteBuffer): Int {
                                throw java.io.IOException("simulated write failure")
                            }
                        }
                    },
                    cleanupDeleter = { p -> throw java.io.IOException("simulated cleanup delete failure for $p") }
                )
                val cleanupFailStatus = StudioDraftStorage.createNewDraftExclusive("cleanup_fail_target", "surface2d.hud", mapOf("title" to "X"))
                if (cleanupFailStatus != StudioDraftStorage.ExclusiveCreateStatus.INVALID_OR_IO_ERROR) {
                    failures.add("Cleanup failure masked INVALID_OR_IO_ERROR: got $cleanupFailStatus")
                }
            } finally {
                StudioDraftStorage.setExclusiveIoHooksForTest()
                StudioDraftStorage.deleteDraft("cleanup_fail_target")
            }

            // 3d. saveDraftAsCopyExclusive must stop immediately on non-conflict I/O error instead of retrying 10,000 candidates
            val attempts = java.util.concurrent.atomic.AtomicInteger(0)
            try {
                StudioDraftStorage.setExclusiveIoHooksForTest(
                    publisher = { _, _ ->
                        val n = attempts.incrementAndGet()
                        if (n <= 2) {
                            throw java.nio.file.FileAlreadyExistsException("simulated concurrent slug collision #$n")
                        }
                        throw java.io.IOException("simulated non-conflict disk full")
                    }
                )
                val copyRes = StudioDraftStorage.saveDraftAsCopyExclusive("io_abort_base", "surface2d.hud", mapOf("title" to "DATA"))
                if (copyRes != null) {
                    failures.add("saveDraftAsCopyExclusive unexpectedly succeeded under non-conflict IOException: $copyRes")
                }
                if (attempts.get() != 3) {
                    failures.add("saveDraftAsCopyExclusive did not stop immediately on non-conflict I/O error: attempts=${attempts.get()} (expected 3)")
                }
            } finally {
                StudioDraftStorage.setExclusiveIoHooksForTest()
            }

            // 3e. Reproduced interleaving: Writer A fails write and closes its handle -> Writer B commits a valid draft
            // under the same slug -> Writer A runs cleanup -> Writer B's committed draft MUST survive intact.
            try {
                StudioDraftStorage.setExclusiveIoHooksForTest(
                    opener = { p ->
                        val real = java.nio.file.Files.newByteChannel(
                            p,
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE
                        )
                        object : java.nio.channels.SeekableByteChannel by real {
                            override fun write(src: java.nio.ByteBuffer): Int {
                                throw java.io.IOException("writer A mid-write failure")
                            }
                        }
                    },
                    cleanupDeleter = { cleanupPath ->
                        // Before A performs cleanup, Writer B commits a valid draft to the same slug "cleanup_race"
                        val committedB = StudioDraftStorage.saveDraft(
                            "cleanup_race",
                            "surface2d.hud",
                            mapOf("title" to "WRITER_B_COMMITTED")
                        )
                        if (!committedB || StudioDraftStorage.loadDraft("cleanup_race")?.values?.get("title") != "WRITER_B_COMMITTED") {
                            failures.add("Failed to observe Writer B committed draft before Writer A cleanup")
                        }
                        java.nio.file.Files.deleteIfExists(cleanupPath)
                    }
                )
                val resA = StudioDraftStorage.createNewDraftExclusive("cleanup_race", "surface2d.hud", mapOf("title" to "WRITER_A_FAILED"))
                if (resA != StudioDraftStorage.ExclusiveCreateStatus.INVALID_OR_IO_ERROR) {
                    failures.add("Expected INVALID_OR_IO_ERROR for failed writer A, got $resA")
                }
            } finally {
                StudioDraftStorage.setExclusiveIoHooksForTest()
            }
            val afterCleanupB = StudioDraftStorage.loadDraft("cleanup_race")?.values?.get("title")
            if (afterCleanupB != "WRITER_B_COMMITTED") {
                failures.add("Writer A failure cleanup deleted or altered Writer B's committed draft 'cleanup_race': afterCleanup='$afterCleanupB'")
            }

            // 4. Exit batch save encountering concurrent ALREADY_EXISTS must preserve pendingOverwriteDraftTitle & return ConflictRequiresResolution
            vm.updateDraftTitleInput("exit_race_target")
            vm.setParamValue("surface2d.hud", "title", "EXIT_SESSION_VALUE")
            try {
                StudioDraftStorage.setExclusiveIoHooksForTest(
                    publisher = { _, dest ->
                        throw java.nio.file.FileAlreadyExistsException(dest.toString())
                    }
                )
                val exitOutcome = vm.requestSaveDirtySessionsForExit()
                if (exitOutcome !is StudioViewModel.ExitSaveOutcome.ConflictRequiresResolution) {
                    failures.add("requestSaveDirtySessionsForExit did not return ConflictRequiresResolution on concurrent ALREADY_EXISTS: got $exitOutcome")
                }
                if (vm.pendingOverwriteDraftTitle != "exit_race_target") {
                    failures.add(
                        "requestSaveDirtySessionsForExit cleared pendingOverwriteDraftTitle after concurrent conflict: got '${vm.pendingOverwriteDraftTitle}'"
                    )
                }
                if (vm.activeModal != StudioViewModel.ModalState.DraftDrawer) {
                    failures.add("requestSaveDirtySessionsForExit did not open DraftDrawer on concurrent conflict: got ${vm.activeModal}")
                }
            } finally {
                StudioDraftStorage.setExclusiveIoHooksForTest()
                vm.cancelOverwriteDraft()
            }

            // 5. Filesystem fallback path: when Files.createLink throws FileSystemException (e.g. FAT32/exFAT/SMB/FUSE),
            // 8-thread concurrent saveDraftAsCopyExclusive via synchronized move fallback must remain 100% exclusive with zero overwrites.
            try {
                StudioDraftStorage.setExclusiveIoHooksForTest(
                    linkCreator = { dest, _ ->
                        throw java.nio.file.FileSystemException(dest.toString(), null, "simulated hardlink unsupported on filesystem")
                    }
                )
                val fbThreads = 8
                val fbCopiesPerThread = 5
                val fbReady = java.util.concurrent.CountDownLatch(fbThreads)
                val fbGo = java.util.concurrent.CountDownLatch(1)
                val fbCreated = java.util.concurrent.ConcurrentHashMap<String, String>()
                val fbErrors = java.util.concurrent.ConcurrentLinkedQueue<String>()
                val fbPool = java.util.concurrent.Executors.newFixedThreadPool(fbThreads)
                try {
                    val futs = (0 until fbThreads).map { tid ->
                        fbPool.submit {
                            fbReady.countDown()
                            fbGo.await(10, java.util.concurrent.TimeUnit.SECONDS)
                            for (k in 0 until fbCopiesPerThread) {
                                val marker = "FS_FALLBACK_T${tid}_K${k}"
                                val created = StudioDraftStorage.saveDraftAsCopyExclusive(
                                    "fs_fb_clip",
                                    "surface2d.hud",
                                    mapOf("title" to marker)
                                )
                                if (created == null) {
                                    fbErrors.add("Fallback exclusive copy returned null for $marker")
                                } else {
                                    val prev = fbCreated.putIfAbsent(created.fileSlug, marker)
                                    if (prev != null) {
                                        fbErrors.add("Fallback exclusive copy collided on slug '${created.fileSlug}' ($prev vs $marker)")
                                    }
                                }
                            }
                        }
                    }
                    fbReady.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    fbGo.countDown()
                    futs.forEach { it.get() }
                } finally {
                    fbPool.shutdownNow()
                }
                if (fbErrors.isNotEmpty()) {
                    failures.addAll(fbErrors)
                }
                for ((slug, expectedMarker) in fbCreated) {
                    val onDisk = StudioDraftStorage.loadDraft(slug)?.values?.get("title")
                    if (onDisk != expectedMarker) {
                        failures.add("Fallback exclusive copy '$slug' overwritten: expected '$expectedMarker', got '$onDisk'")
                    }
                }
            } finally {
                StudioDraftStorage.setExclusiveIoHooksForTest()
            }

            // 6. Revision-bound loaded draft identity: external delete + recreate under the exact same slug must require overwrite confirmation
            if (StudioDraftStorage.createNewDraftExclusive("rev_identity", "surface2d.hud", mapOf("title" to "V1_LOADED"))
                != StudioDraftStorage.ExclusiveCreateStatus.CREATED
            ) {
                failures.add("Failed to seed rev_identity V1 draft")
            }
            if (!vm.loadDraft("rev_identity")) {
                failures.add("Failed to load rev_identity V1 draft into StudioViewModel")
            }
            vm.setParamValue("surface2d.hud", "title", "V1_EDITED_BY_SESSION")
            // External actor deletes and recreates "rev_identity" with different content & revision
            StudioDraftStorage.deleteDraft("rev_identity")
            if (StudioDraftStorage.createNewDraftExclusive("rev_identity", "surface2d.hud", mapOf("title" to "V2_EXTERNAL_RECREATED"))
                != StudioDraftStorage.ExclusiveCreateStatus.CREATED
            ) {
                failures.add("Failed to externally recreate rev_identity V2 draft")
            }
            val unconfirmedSave = vm.saveDraft("rev_identity", allowConfirmedOverwrite = false)
            if (unconfirmedSave) {
                failures.add("Session silently overwrote externally recreated draft 'rev_identity' based solely on matching filename")
            }
            if (vm.pendingOverwriteDraftTitle != "rev_identity") {
                failures.add("Revision mismatch did not prompt overwrite confirmation for 'rev_identity': got '${vm.pendingOverwriteDraftTitle}'")
            }
            val externalStillIntact = StudioDraftStorage.loadDraft("rev_identity")?.values?.get("title")
            if (externalStillIntact != "V2_EXTERNAL_RECREATED") {
                failures.add("Externally recreated draft 'rev_identity' was altered before confirmation: now '$externalStillIntact'")
            }
            // Control: explicit user confirmation succeeds and updates session revision token
            if (!vm.confirmOverwriteDraft()) {
                failures.add("Explicit confirmOverwriteDraft() failed after revision conflict")
            }
            val afterConfirm = StudioDraftStorage.loadDraft("rev_identity")?.values?.get("title")
            if (afterConfirm != "V1_EDITED_BY_SESSION") {
                failures.add("Confirmed overwrite did not persist session value: got '$afterConfirm'")
            }

            // 7. In-place external edit preserving the exact original JSON `revision` field must STILL trigger overwrite confirmation
            if (StudioDraftStorage.createNewDraftExclusive("rev_inplace", "surface2d.hud", mapOf("title" to "V1_INPLACE"))
                != StudioDraftStorage.ExclusiveCreateStatus.CREATED
            ) {
                failures.add("Failed to seed rev_inplace draft")
            }
            if (!vm.loadDraft("rev_inplace")) {
                failures.add("Failed to load rev_inplace into StudioViewModel")
            }
            vm.setParamValue("surface2d.hud", "title", "SESSION_UNCONFIRMED_EDIT")
            val inplaceFile = tempRoot.resolve("epiphy-data").resolve("studio-drafts").resolve("rev_inplace.json")
            val origJsonText = java.nio.file.Files.readString(inplaceFile, java.nio.charset.StandardCharsets.UTF_8)
            val mutatedSameRevisionJson = origJsonText.replace("V1_INPLACE", "V2_EXTERNAL_SAME_REV")
            if (mutatedSameRevisionJson == origJsonText) {
                failures.add("Test setup error: failed to replace V1_INPLACE in JSON")
            }
            java.nio.file.Files.writeString(inplaceFile, mutatedSameRevisionJson, java.nio.charset.StandardCharsets.UTF_8)
            val unconfirmedInplaceSave = vm.saveDraft("rev_inplace", allowConfirmedOverwrite = false)
            if (unconfirmedInplaceSave) {
                failures.add("Session silently overwrote externally edited draft whose JSON revision field remained unchanged")
            }
            if (vm.pendingOverwriteDraftTitle != "rev_inplace") {
                failures.add("In-place external edit did not prompt overwrite confirmation: got '${vm.pendingOverwriteDraftTitle}'")
            }
            val externalInplaceIntact = StudioDraftStorage.loadDraft("rev_inplace")?.values?.get("title")
            if (externalInplaceIntact != "V2_EXTERNAL_SAME_REV") {
                failures.add("Externally edited draft 'rev_inplace' was overwritten before confirmation: now '$externalInplaceIntact'")
            }
            vm.cancelOverwriteDraft()

            // 8. Real cross-process OS FileLock verification: separate child JVM holds .studio-drafts.lock, mutates draft, then releases lock.
            if (StudioDraftStorage.createNewDraftExclusive("xproc_lock", "surface2d.hud", mapOf("title" to "XPROC_V1"))
                != StudioDraftStorage.ExclusiveCreateStatus.CREATED
            ) {
                failures.add("Failed to seed xproc_lock draft")
            }
            val expectedV1Token = StudioDraftStorage.readDraftRevisionToken("xproc_lock")
            val draftsDir = tempRoot.resolve("epiphy-data").resolve("studio-drafts")
            val xprocFile = draftsDir.resolve("xproc_lock.json")
            val javaBin = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val cp = System.getProperty("java.class.path")
            val childProc = ProcessBuilder(
                javaBin,
                "-cp",
                cp,
                "dev.epiphy.surface2d.DraftCopySafetyAudit\$CrossProcessLockHelper",
                draftsDir.resolve(".studio-drafts.lock").toString(),
                xprocFile.toString()
            ).redirectErrorStream(true).start()
            try {
                val readyLine = childProc.inputStream.bufferedReader().readLine()
                if (readyLine != "LOCKED") {
                    failures.add("Cross-process lock helper failed to acquire lock: output='$readyLine'")
                } else {
                    val t0 = System.nanoTime()
                    val condResult = StudioDraftStorage.saveDraftIfRevisionMatches(
                        "xproc_lock",
                        "surface2d.hud",
                        mapOf("title" to "PARENT_STALE_WRITE"),
                        expectedV1Token
                    )
                    val waitedMs = (System.nanoTime() - t0) / 1_000_000L
                    val exitCode = childProc.waitFor()
                    if (exitCode != 0) {
                        failures.add("Cross-process lock helper exited with code $exitCode")
                    }
                    if (condResult != StudioDraftStorage.ConditionalSaveResult.RevisionConflict) {
                        failures.add("Cross-process saveDraftIfRevisionMatches did not detect child JVM mutation as RevisionConflict: got $condResult (waited=${waitedMs}ms)")
                    }
                    if (waitedMs < 120L) {
                        failures.add("Parent saveDraftIfRevisionMatches did not block on cross-process OS FileLock (waited=${waitedMs}ms < 120ms)")
                    }
                    val onDiskAfterChild = StudioDraftStorage.loadDraft("xproc_lock")?.values?.get("title")
                    if (onDiskAfterChild != "CHILD_PROCESS_V2") {
                        failures.add("Child JVM draft mutation was overwritten or lost: now '$onDiskAfterChild'")
                    }
                }
            } finally {
                childProc.destroyForcibly()
            }

            if (failures.isNotEmpty()) {
                throw IllegalStateException("Studio draft copy non-overwrite contract violated:\n  - " + failures.joinToString("\n  - "))
            }
        } finally {
            StudioDraftStorage.setDataManagerForTest(null)
            tempRoot.toFile().deleteRecursively()
        }
    }

    object CrossProcessLockHelper {
        @JvmStatic
        fun main(args: Array<String>) {
            val lockPath = java.nio.file.Path.of(args[0])
            val draftPath = java.nio.file.Path.of(args[1])
            java.nio.channels.FileChannel.open(
                lockPath,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE
            ).use { ch ->
                ch.lock().use {
                    println("LOCKED")
                    System.out.flush()
                    Thread.sleep(220L)
                    val raw = java.nio.file.Files.readString(draftPath, java.nio.charset.StandardCharsets.UTF_8)
                    val updated = raw.replace("XPROC_V1", "CHILD_PROCESS_V2")
                    java.nio.file.Files.writeString(draftPath, updated, java.nio.charset.StandardCharsets.UTF_8)
                }
            }
        }
    }
}

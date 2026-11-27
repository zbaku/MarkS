package com.marks.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ContainerBackupManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class JvmZipEngine : BackupArchiveEngine {
        val afterSwapResults = mutableListOf<Boolean>()
        val concurrentOps = AtomicInteger(0)
        val maxConcurrentOps = AtomicInteger(0)

        private inline fun <T> trackConcurrency(block: () -> T): T {
            val cur = concurrentOps.incrementAndGet()
            maxConcurrentOps.updateAndGet { maxOf(it, cur) }
            try {
                Thread.sleep(25L)
                return block()
            } finally {
                concurrentOps.decrementAndGet()
            }
        }

        override fun estimateBytes(persistDir: File, subPaths: List<String>): Long =
            subPaths.sumOf { sp ->
                File(persistDir, sp).walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }

        override fun packTarGz(persistDir: File, subPaths: List<String>, outTarGz: File): Int = trackConcurrency {
            var count = 0
            ZipOutputStream(FileOutputStream(outTarGz)).use { zos ->
                subPaths.forEach { sp ->
                    val root = File(persistDir, sp)
                    root.walkTopDown().filter { it.isFile }.forEach { f ->
                        val rel = f.relativeTo(persistDir).path.replace(File.separatorChar, '/')
                        zos.putNextEntry(ZipEntry(rel))
                        f.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                        count++
                    }
                }
            }
            count
        }

        override fun unpackTarGz(inTarGz: File, destDir: File): Int = trackConcurrency {
            var count = 0
            ZipInputStream(FileInputStream(inTarGz)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val out = File(destDir, entry.name)
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { zis.copyTo(it) }
                    count++
                }
            }
            count
        }

        override fun copyOverlay(srcDir: File, dstDir: File): Boolean =
            runCatching { srcDir.copyRecursively(dstDir, overwrite = true) }.getOrDefault(false)

        override fun moveDir(srcDir: File, dstDir: File): Boolean {
            if (dstDir.exists()) dstDir.deleteRecursively()
            return srcDir.renameTo(dstDir)
        }

        var postSwapError: String? = null
        var postSwapException: RuntimeException? = null

        override fun deleteDir(dir: File): Boolean = !dir.exists() || dir.deleteRecursively()

        override fun afterLiveSwap(restoredOk: Boolean): String? {
            afterSwapResults += restoredOk
            postSwapException?.let { throw it }
            return postSwapError
        }
    }

    @Test
    fun rejectsLowDiskSpaceDetectsTamperingAndRollsBackIntactOnMidRestoreFailure() {
        val filesDir = tempFolder.newFolder("app_files")
        val persist = File(filesDir, "persist").apply { mkdirs() }
        val userMarker = File(persist, "root/persist-check.txt").apply {
            parentFile?.mkdirs()
            writeText("original-version-1-data")
        }
        File(persist, "home/user.txt").apply { parentFile?.mkdirs(); writeText("home-file") }

        val lowSpaceMgr = ContainerBackupManager(filesDir, JvmZipEngine(), minFreeMarginBytes = 10_000L) { 5_000L }
        val lowErr = runCatching { lowSpaceMgr.createBackup(BackupScope.FULL_PERSIST) }.exceptionOrNull()
        assertTrue(lowErr is IllegalArgumentException)

        val mgr = ContainerBackupManager(filesDir, JvmZipEngine(), minFreeMarginBytes = 0L) { 10L * 1024L * 1024L }
        val manifest = mgr.createBackup(BackupScope.FULL_PERSIST)
        assertTrue(mgr.verifyBackup(manifest.id).ok)

        // Modify live file to v2, then force a failure mid-restore and verify rollback restores v2 bit-identically.
        userMarker.writeText("modified-v2-precious")
        val failedRestore = mgr.restoreBackup(manifest.id) { throw IllegalStateException("simulated power loss") }
        assertFalse(failedRestore.ok)
        assertTrue(failedRestore.rolledBack)
        assertEquals("modified-v2-precious", File(filesDir, "persist/root/persist-check.txt").readText())
        assertFalse(File(filesDir, "persist.staging").exists())

        // Happy-path restore reverts cleanly to v1.
        val okRestore = mgr.restoreBackup(manifest.id)
        assertTrue(okRestore.ok)
        assertFalse(okRestore.rolledBack)
        assertEquals("original-version-1-data", File(filesDir, "persist/root/persist-check.txt").readText())

        // Verify afterLiveSwap is called on both failed rollback (false) and successful restore (true).
        val trackedEngine = JvmZipEngine()
        val trackedMgr = ContainerBackupManager(filesDir, trackedEngine, minFreeMarginBytes = 0L) { 10L * 1024L * 1024L }
        val m2 = trackedMgr.createBackup(BackupScope.FULL_PERSIST)
        assertFalse(trackedMgr.restoreBackup(m2.id) { throw IllegalStateException("boom") }.ok)
        assertTrue(trackedMgr.restoreBackup(m2.id).ok)
        assertEquals(listOf(false, true), trackedEngine.afterSwapResults)

        // Tamper archive byte -> SHA-256 verification rejects before touching persist.
        val arch = File(filesDir, "backups/${manifest.id}/${manifest.archiveName}")
        val bytes = arch.readBytes()
        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        arch.writeBytes(bytes)
        val verifyBad = mgr.verifyBackup(manifest.id)
        assertFalse(verifyBad.ok)
        val rejected = mgr.restoreBackup(manifest.id)
        assertFalse(rejected.ok)
        assertFalse(rejected.rolledBack)
    }

    @Test
    fun concurrentBackupAndRestore_areSerializedByBackupLock() {
        val filesDir = tempFolder.newFolder("concurrent_files")
        val persist = File(filesDir, "persist").apply { mkdirs() }
        File(persist, "root/data.txt").apply { parentFile?.mkdirs(); writeText("v1") }

        val engine = JvmZipEngine()
        val mgr = ContainerBackupManager(filesDir, engine, minFreeMarginBytes = 0L) { 10L * 1024L * 1024L }
        val base = mgr.createBackup(BackupScope.FULL_PERSIST)

        val pool = Executors.newFixedThreadPool(4)
        val startLatch = CountDownLatch(1)
        val errors = mutableListOf<Throwable>()
        val futures = (0 until 6).map { idx ->
            pool.submit {
                startLatch.await()
                runCatching {
                    if (idx % 2 == 0) mgr.createBackup(BackupScope.FULL_PERSIST) else mgr.restoreBackup(base.id)
                }.onFailure { synchronized(errors) { errors += it } }
            }
        }
        startLatch.countDown()
        futures.forEach { it.get(15, TimeUnit.SECONDS) }
        pool.shutdownNow()

        assertTrue("Unexpected errors: $errors", errors.isEmpty())
        assertEquals(1, engine.maxConcurrentOps.get())
        assertEquals("v1", File(filesDir, "persist/root/data.txt").readText())
        assertFalse(File(filesDir, "persist.staging").exists())
    }

    @Test
    fun failsRestoreWhenDaemonRestartReportsErrorOrThrowsAfterLiveSwap() {
        val filesDir = tempFolder.newFolder("daemon_fail_files")
        val persist = File(filesDir, "persist").apply { mkdirs() }
        File(persist, "root/data.txt").apply { parentFile?.mkdirs(); writeText("v1") }

        val engine = JvmZipEngine()
        val mgr = ContainerBackupManager(filesDir, engine, minFreeMarginBytes = 0L) { 10L * 1024L * 1024L }
        val manifest = mgr.createBackup(BackupScope.FULL_PERSIST)

        engine.postSwapError = "守护进程重启失败: 启动后未响应"
        val res1 = mgr.restoreBackup(manifest.id)
        assertFalse(res1.ok)
        assertFalse(res1.rolledBack)
        assertTrue(res1.message.contains("守护进程重启失败"))

        engine.postSwapError = null
        engine.postSwapException = IllegalStateException("rootd.sock missing")
        val res2 = mgr.restoreBackup(manifest.id)
        assertFalse(res2.ok)
        assertTrue(res2.message.contains("rootd.sock missing"))
    }

    @Test
    fun recoversV2PersistDataAfterSimulatedSigkillBetweenMoveAndSwap() {
        val filesDir = tempFolder.newFolder("sigkill_files")
        val persist = File(filesDir, "persist").apply { mkdirs() }
        val dataFile = File(persist, "root/persist-check.txt").apply {
            parentFile?.mkdirs()
            writeText("v1-backup-source")
        }
        val engine = JvmZipEngine()
        val mgr = ContainerBackupManager(filesDir, engine, minFreeMarginBytes = 0L) { 10L * 1024L * 1024L }
        val manifest = mgr.createBackup(BackupScope.FULL_PERSIST)

        // Advance user data to v2, then simulate SIGKILL right after moveDir(persist -> persist.prev).
        dataFile.writeText("v2-precious-after-backup")
        val prevDir = File(filesDir, "persist.prev")
        val journalFile = File(filesDir, ContainerBackupManager.RESTORE_JOURNAL_NAME)
        assertTrue(engine.moveDir(persist, prevDir))
        journalFile.writeText(manifest.id)
        assertFalse(persist.exists())
        assertTrue(prevDir.exists())

        // Case A: Startup recovery puts persist.prev back into persist without touching backups.
        assertTrue(mgr.recoverInterruptedRestore())
        assertTrue(persist.exists())
        assertFalse(prevDir.exists())
        assertFalse(journalFile.exists())
        assertEquals("v2-precious-after-backup", File(filesDir, "persist/root/persist-check.txt").readText())

        // Case B: Simulate SIGKILL mid-CONFIG_ONLY overlay (partial persist + prev + journal), then immediately retry restoreBackup which itself fails mid-swap -> must still keep v2!
        assertTrue(engine.moveDir(persist, prevDir))
        persist.mkdirs()
        File(persist, "root/corrupt-partial.txt").apply { parentFile?.mkdirs(); writeText("partial") }
        journalFile.writeText(manifest.id)

        val failedSecondRestore = mgr.restoreBackup(manifest.id) {
            throw IllegalStateException("second restore failed")
        }
        assertFalse(failedSecondRestore.ok)
        assertTrue(failedSecondRestore.rolledBack)
        assertTrue(persist.exists())
        assertFalse(prevDir.exists())
        assertFalse(journalFile.exists())
        assertEquals("v2-precious-after-backup", File(filesDir, "persist/root/persist-check.txt").readText())
        assertFalse(File(filesDir, "persist/root/corrupt-partial.txt").exists())
    }
}

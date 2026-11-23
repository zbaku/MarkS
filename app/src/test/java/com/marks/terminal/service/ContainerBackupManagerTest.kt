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
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ContainerBackupManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class JvmZipEngine : BackupArchiveEngine {
        override fun estimateBytes(persistDir: File, subPaths: List<String>): Long =
            subPaths.sumOf { sp ->
                File(persistDir, sp).walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }

        override fun packTarGz(persistDir: File, subPaths: List<String>, outTarGz: File): Int {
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
            return count
        }

        override fun unpackTarGz(inTarGz: File, destDir: File): Int {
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
            return count
        }

        override fun copyOverlay(srcDir: File, dstDir: File): Boolean =
            runCatching { srcDir.copyRecursively(dstDir, overwrite = true) }.getOrDefault(false)

        override fun moveDir(srcDir: File, dstDir: File): Boolean {
            if (dstDir.exists()) dstDir.deleteRecursively()
            return srcDir.renameTo(dstDir)
        }

        override fun deleteDir(dir: File): Boolean = !dir.exists() || dir.deleteRecursively()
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
}

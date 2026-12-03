package com.example.sdcard_encryption

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Manages staging in internal storage and atomic, SHA-256 verified backup
 * to an adopted (encrypted) SD card volume.
 */
class SdCardManager(private val context: Context) {

    private val storageManager =
        context.getSystemService(Context.STORAGE_SERVICE) as StorageManager

    data class StorageReport(
        val summaryText: String,
        val adoptedVolume: StorageVolume?,
        val writableSdVaultDir: File?,
        val needsAppMoveOrMigrate: Boolean
    )

    data class BackupResult(
        val success: Boolean,
        val message: String
    )

    /**
     * Inspects all mounted volumes and resolves whether an app-writable path
     * exists on the adopted (encrypted) SD card.
     */
    fun inspectStorage(): StorageReport {
        val sb = StringBuilder()
        val volumes = storageManager.storageVolumes

        var adoptedVolume: StorageVolume? = null
        var portableVolume: StorageVolume? = null
        val mountedExpandUuid = findMountedExpandUuid()

        sb.appendLine("=== Detected Storage Volumes ===")
        for (vol in volumes) {
            val dirPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                vol.directory?.absolutePath ?: "null"
            } else {
                "API<30"
            }
            val matchesExpandMount = mountedExpandUuid != null && vol.uuid == mountedExpandUuid
            val isAdopted = vol.state == Environment.MEDIA_MOUNTED &&
                vol.uuid != null &&
                (dirPath.startsWith("/mnt/expand/") || matchesExpandMount)

            val isPortable = !vol.isPrimary &&
                vol.state == Environment.MEDIA_MOUNTED &&
                vol.uuid != null &&
                !isAdopted

            if (isAdopted) adoptedVolume = vol
            if (isPortable) portableVolume = vol

            sb.appendLine("• ${vol.getDescription(context)}")
            sb.appendLine("  primary=${vol.isPrimary}, removable=${vol.isRemovable}, state=${vol.state}")
            sb.appendLine("  uuid=${vol.uuid}, dir=$dirPath, adopted=$isAdopted")
        }

        val internalUuid = safeGetVolumeUuid(context.filesDir)
        val hasAllFilesAccess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        sb.appendLine()
        sb.appendLine("=== App Directory Mapping ===")
        sb.appendLine("• filesDir: ${context.filesDir.absolutePath} (uuid=$internalUuid)")
        sb.appendLine("• All-Files Access (MANAGE_EXTERNAL_STORAGE): $hasAllFilesAccess")

        var writableSdDir: File? = null
        var missingAllFilesPermission = false
        val targetUuid = adoptedVolume?.uuid ?: mountedExpandUuid

        // 1. Prefer app-independent Documents/ATM_Vault on the adopted SD volume
        //    so data survives app uninstall, clear-data, and reinstall.
        val publicDocs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val publicDocsUuid = safeGetVolumeUuid(publicDocs)
        sb.appendLine("• publicDocs: ${publicDocs.absolutePath} (uuid=$publicDocsUuid)")

        if (targetUuid != null && publicDocsUuid == targetUuid) {
            if (hasAllFilesAccess) {
                val candidate = File(publicDocs, "ATM_Vault")
                if (candidate.exists() || candidate.mkdirs()) {
                    writableSdDir = candidate
                }
            } else {
                missingAllFilesPermission = true
            }
        }

        val extDirs = context.getExternalFilesDirs(null)
        for (dir in extDirs) {
            if (dir == null) continue
            val volUuid = safeGetVolumeUuid(dir)
            sb.appendLine("• extDir: ${dir.absolutePath} (uuid=$volUuid)")
        }

        // 2. Check direct adopted volume directory (/storage/<uuid>/0/Documents/ATM_Vault)
        if (writableSdDir == null && !missingAllFilesPermission && adoptedVolume != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val volDir = adoptedVolume.directory
            if (volDir != null) {
                val candidate = File(volDir, "Documents/ATM_Vault")
                if (candidate.exists() || candidate.mkdirs()) {
                    writableSdDir = candidate
                }
            }
        }

        val filesPath = context.filesDir.canonicalPath
        if (mountedExpandUuid != null && adoptedVolume == null) {
            sb.appendLine()
            sb.appendLine("=== OS Mount Check (/proc/mounts) ===")
            sb.appendLine("• Adopted SD mounted at: /mnt/expand/$mountedExpandUuid")
        }

        var needsMoveOrMigrate = false
        sb.appendLine()
        when {
            portableVolume != null && adoptedVolume == null && mountedExpandUuid == null -> {
                sb.appendLine("WARNING: Portable (UNENCRYPTED) SD card detected (${portableVolume.uuid}).")
                sb.appendLine("Format as Internal / Private before backing up.")
            }
            adoptedVolume == null && mountedExpandUuid == null -> {
                sb.appendLine("No adopted (encrypted) SD card mounted.")
            }
            missingAllFilesPermission -> {
                sb.appendLine("PERMISSION NEEDED: Grant All-Files Access so SD data survives uninstall:")
                sb.appendLine("  adb shell appops set ${context.packageName} MANAGE_EXTERNAL_STORAGE allow")
            }
            writableSdDir != null -> {
                val stat = StatFs(writableSdDir.parentFile?.absolutePath ?: context.filesDir.absolutePath)
                val freeGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
                sb.appendLine("READY: App-independent encrypted SD vault (survives uninstall):")
                sb.appendLine("  ${writableSdDir.absolutePath}")
                sb.appendLine("  Free space: ${"%.2f".format(freeGb)} GB")
            }
            else -> {
                needsMoveOrMigrate = true
                sb.appendLine("ACTION NEEDED: Adopted SD is mounted ($targetUuid),")
                sb.appendLine("but Android has not mapped shared storage onto it yet.")
                sb.appendLine("Run on Mac via ADB (keeps app on internal flash):")
                sb.appendLine("  adb shell pm move-primary-storage $targetUuid")
            }
        }

        return StorageReport(
            summaryText = sb.toString().trim(),
            adoptedVolume = adoptedVolume,
            writableSdVaultDir = writableSdDir,
            needsAppMoveOrMigrate = needsMoveOrMigrate
        )
    }

    /**
     * Stages a test file in internal storage, atomically copies it to the encrypted
     * SD card vault with fsync + SHA-256 verification, and removes the staged copy.
     */
    fun stageAndBackupTestFile(fileName: String, content: String): BackupResult {
        val report = inspectStorage()
        val vaultDir = report.writableSdVaultDir
            ?: return BackupResult(
                success = false,
                message = "Cannot back up: no writable encrypted SD vault resolved.\n\n${report.summaryText}"
            )

        val stagingDir = File(context.filesDir, "staging").apply { mkdirs() }
        val stagedFile = File(stagingDir, fileName)
        stagedFile.writeText(content, Charsets.UTF_8)

        if (!vaultDir.exists() && !vaultDir.mkdirs()) {
            return BackupResult(false, "Failed to create SD vault directory: ${vaultDir.absolutePath}")
        }

        cleanupAbandonedTempFiles(vaultDir)

        val tmpFile = File(vaultDir, "$fileName.tmp")
        val finalFile = File(vaultDir, fileName)

        return try {
            val sourceHash = sha256(stagedFile)
            copyWithSync(stagedFile, tmpFile)
            val destHash = sha256(tmpFile)

            if (stagedFile.length() != tmpFile.length() || sourceHash != destHash) {
                tmpFile.delete()
                return BackupResult(
                    success = false,
                    message = "Verification FAILED! Size or SHA-256 mismatch.\nSource kept in staging: ${stagedFile.absolutePath}"
                )
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.delete()
                return BackupResult(false, "Atomic rename failed for ${finalFile.absolutePath}")
            }

            val deletedStaged = stagedFile.delete()
            BackupResult(
                success = true,
                message = buildString {
                    appendLine("BACKUP SUCCESSFUL (Verified)")
                    appendLine("• File: $fileName (${finalFile.length()} bytes)")
                    appendLine("• SHA-256: $destHash")
                    appendLine("• SD Path: ${finalFile.absolutePath}")
                    appendLine("• Staged copy deleted: $deletedStaged")
                }.trim()
            )
        } catch (e: Exception) {
            tmpFile.delete()
            BackupResult(false, "Backup error (possible read-only/EROFS or unmounted SD): ${e.message}")
        }
    }

    /**
     * Reads back the test file from the encrypted SD vault and confirms whether
     * any copy remains in internal staging.
     */
    fun readFromSdVault(fileName: String): String {
        val report = inspectStorage()
        val vaultDir = report.writableSdVaultDir
            ?: return "No writable encrypted SD vault found.\n\n${report.summaryText}"

        val finalFile = File(vaultDir, fileName)
        val stagedFile = File(File(context.filesDir, "staging"), fileName)

        if (!finalFile.exists()) {
            return "File not found on SD card: ${finalFile.absolutePath}\nExists in internal staging: ${stagedFile.exists()}"
        }

        val content = finalFile.readText(Charsets.UTF_8)
        return buildString {
            appendLine("READ FROM ENCRYPTED SD CARD")
            appendLine("• Path: ${finalFile.absolutePath}")
            appendLine("• Exists in internal staging: ${stagedFile.exists()}")
            appendLine("• SHA-256: ${sha256(finalFile)}")
            appendLine("--- Content ---")
            appendLine(content)
        }.trim()
    }

    private fun findMountedExpandUuid(): String? {
        return try {
            File("/proc/mounts").useLines { lines ->
                lines.mapNotNull { line ->
                    val parts = line.split(" ")
                    val mountPoint = parts.getOrNull(1) ?: return@mapNotNull null
                    if (mountPoint.startsWith("/mnt/expand/")) {
                        mountPoint.removePrefix("/mnt/expand/").substringBefore("/")
                    } else null
                }.firstOrNull()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun safeGetVolumeUuid(file: File): String? {
        return try {
            storageManager.getStorageVolume(file)?.uuid
        } catch (_: Exception) {
            null
        }
    }

    private fun cleanupAbandonedTempFiles(vaultDir: File) {
        vaultDir.listFiles { _, name -> name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    private fun copyWithSync(source: File, dest: File) {
        val buffer = ByteArray(64 * 1024)
        FileInputStream(source).use { input ->
            FileOutputStream(dest).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
                output.flush()
                output.fd.sync()
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

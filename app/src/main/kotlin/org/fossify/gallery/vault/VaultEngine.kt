package org.fossify.gallery.vault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.webkit.MimeTypeMap
import org.fossify.commons.extensions.internalStoragePath
import org.fossify.gallery.crypto.FastFileShredder
import org.fossify.gallery.crypto.MyFileEncryptCodec
import org.fossify.gallery.extensions.config
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Arrays
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class VaultMeta(
    val id: String,
    val name: String,
    val createdAt: Long,
    val itemCount: Int = 0,
)

data class VaultItem(
    val id: String,
    val originalPath: String,
    val originalName: String,
    val mimeType: String,
    val isVideo: Boolean,
    val size: Long,
    val width: Int,
    val height: Int,
    val addedAt: Long,
)

data class UnlockedVaultKey(
    val vaultId: String,
    val secretKey: SecretKey,
    val salt: ByteArray,
)

/**
 * Self-contained external-storage encrypted vault engine:
 * - Stored under `<internalStoragePath>/.gallery_vaults/<vaultId>/` with `.nomedia`
 * - Uses PBKDF2-HMAC-SHA256 (100k iters) + AES-256-GCM (reusing MyFileEncryptCodec chunked format for data)
 * - Survives app uninstall / reinstall: re-entering the vault password recovers all items & original paths.
 */
object VaultEngine {

    private val LEGACY_VAULTS_REL_DIRS = listOf(".gallery_vaults", "Documents/.arch_store", ".arch_store")
    private const val DEFAULT_VAULTS_REL_DIR = "DCIM/.arch_store"
    private const val VERIFY_FILE = "verify.vk"
    private const val VAULT_JSON_FILE = "vault.json"
    private const val ITEMS_DIR = "items"
    private const val MAGIC_VERIFY = "VKV1"
    private const val VERIFY_TOKEN = "GALLERY_VAULT_OK_V1"
    private const val GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_NONCE_SIZE = 12
    private const val GCM_TAG_BITS = 128
    private const val SALT_SIZE = 16
    private const val THUMB_MAX_SIDE = 360

    fun defaultVaultsRootDir(context: Context): File =
        File(context.internalStoragePath, DEFAULT_VAULTS_REL_DIR)

    fun vaultsRootDir(context: Context): File {
        val customPath = context.config.vaultStorageDir.trim()
        val root = if (customPath.isNotEmpty()) {
            File(customPath)
        } else {
            defaultVaultsRootDir(context)
        }
        if (!root.exists()) {
            root.mkdirs()
        }
        val noMedia = File(root, ".nomedia")
        if (root.exists() && !noMedia.exists()) {
            runCatching { noMedia.createNewFile() }
        }
        return root
    }

    private fun migrateLegacyVaultsIfNeeded(context: Context) {
        if (context.config.vaultStorageDir.isNotBlank()) return
        val targetRoot = defaultVaultsRootDir(context)
        for (legacyRel in LEGACY_VAULTS_REL_DIRS) {
            val legacyRoot = File(context.internalStoragePath, legacyRel)
            if (!legacyRoot.exists() || !legacyRoot.isDirectory) continue
            val legacyVaults = legacyRoot.listFiles()?.filter { it.isDirectory && File(it, VERIFY_FILE).isFile }.orEmpty()
            if (legacyVaults.isEmpty()) continue

            if (!targetRoot.exists() && !targetRoot.mkdirs()) return
            ensureNoMedia(targetRoot)

            for (src in legacyVaults) {
                val dest = File(targetRoot, src.name)
                if (!dest.exists()) {
                    if (!src.renameTo(dest)) {
                        if (src.copyRecursively(dest, overwrite = false)) {
                            src.deleteRecursively()
                        }
                    }
                }
            }
            val leftovers = legacyRoot.listFiles()?.filter { it.name != ".nomedia" }.orEmpty()
            if (leftovers.isEmpty()) {
                legacyRoot.deleteRecursively()
            }
        }
    }

    fun changeStorageDirAndMigrate(context: Context, newDirPath: String): Int {
        val cleanNew = newDirPath.trim().trimEnd('/')
        val oldRoot = vaultsRootDir(context)
        val newRoot = if (cleanNew.isEmpty()) defaultVaultsRootDir(context) else File(cleanNew)

        val oldCanon = runCatching { oldRoot.canonicalPath }.getOrDefault(oldRoot.absolutePath)
        val newCanon = runCatching { newRoot.canonicalPath }.getOrDefault(newRoot.absolutePath)
        if (oldCanon.equals(newCanon, ignoreCase = true)) {
            return 0
        }
        if (newCanon.startsWith("$oldCanon${File.separator}", ignoreCase = true)) {
            throw IOException("新存储目录不能位于当前保险箱目录内部")
        }
        if (!newRoot.exists() && !newRoot.mkdirs()) {
            throw IOException("无法创建目标目录：${newRoot.absolutePath}（请开启「所有文件访问权限」）")
        }
        ensureNoMedia(newRoot)

        val existingVaults = oldRoot.listFiles()?.filter { it.isDirectory && File(it, VERIFY_FILE).isFile }.orEmpty()
        var movedCount = 0
        for (src in existingVaults) {
            val dest = File(newRoot, src.name)
            if (dest.exists()) continue
            val moved = src.renameTo(dest) || (src.copyRecursively(dest, overwrite = false) && src.deleteRecursively())
            if (!moved) {
                throw IOException("迁移保险箱失败：${src.name}")
            }
            movedCount++
        }
        context.config.vaultStorageDir = if (cleanNew.isEmpty()) "" else newRoot.absolutePath
        VaultSession.lockAll()
        return movedCount
    }

    private fun ensureNoMedia(dir: File) {
        val noMedia = File(dir, ".nomedia")
        if (dir.exists() && !noMedia.exists()) {
            runCatching { noMedia.createNewFile() }
        }
    }

    fun vaultDir(context: Context, vaultId: String): File = File(vaultsRootDir(context), vaultId)

    private fun itemsDir(context: Context, vaultId: String): File =
        File(vaultDir(context, vaultId), ITEMS_DIR).apply { mkdirs() }

    fun listVaults(context: Context): List<VaultMeta> {
        migrateLegacyVaultsIfNeeded(context)
        val root = vaultsRootDir(context)
        val dirs = root.listFiles()?.filter { it.isDirectory && File(it, VERIFY_FILE).isFile }.orEmpty()
        return dirs.map { dir ->
            val id = dir.name
            val jsonFile = File(dir, VAULT_JSON_FILE)
            var name = id
            var createdAt = dir.lastModified()
            if (jsonFile.isFile) {
                runCatching {
                    val obj = JSONObject(jsonFile.readText(StandardCharsets.UTF_8))
                    name = obj.optString("name", id).ifBlank { id }
                    createdAt = obj.optLong("createdAt", createdAt)
                }
            }
            val itemsFolder = File(dir, ITEMS_DIR)
            val count = itemsFolder.listFiles()?.count { it.isFile && it.name.endsWith(".vmeta") } ?: 0
            VaultMeta(id = id, name = name, createdAt = createdAt, itemCount = count)
        }.sortedBy { it.createdAt }
    }

    fun createVault(context: Context, name: String, password: CharArray): Pair<VaultMeta, UnlockedVaultKey> {
        val trimmedName = name.trim()
        require(trimmedName.isNotEmpty()) { "Vault name must not be empty" }
        val id = "v_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val dir = vaultDir(context, id)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("无法创建保险箱目录：${dir.absolutePath}（请开启「所有文件访问权限」）")
        }
        File(dir, ITEMS_DIR).mkdirs()
        val now = System.currentTimeMillis()
        val salt = MyFileEncryptCodec.generateSalt()
        val secretKey = MyFileEncryptCodec.deriveKeyPBKDF2(password, salt)

        writeVerifyFile(File(dir, VERIFY_FILE), salt, secretKey)
        writeVaultJson(File(dir, VAULT_JSON_FILE), id, trimmedName, now)

        val meta = VaultMeta(id = id, name = trimmedName, createdAt = now, itemCount = 0)
        val unlocked = UnlockedVaultKey(vaultId = id, secretKey = secretKey, salt = salt)
        return Pair(meta, unlocked)
    }

    fun unlockVault(context: Context, vaultId: String, password: CharArray): UnlockedVaultKey? {
        val verifyFile = File(vaultDir(context, vaultId), VERIFY_FILE)
        if (!verifyFile.isFile) return null
        return runCatching {
            DataInputStream(FileInputStream(verifyFile)).use { dis ->
                val magic = ByteArray(4)
                dis.readFully(magic)
                if (!Arrays.equals(magic, MAGIC_VERIFY.toByteArray(StandardCharsets.US_ASCII))) {
                    return null
                }
                val salt = ByteArray(SALT_SIZE)
                dis.readFully(salt)
                val nonce = ByteArray(GCM_NONCE_SIZE)
                dis.readFully(nonce)
                val cipherLen = dis.readInt()
                if (cipherLen <= 0 || cipherLen > 1024) return null
                val cipherBytes = ByteArray(cipherLen)
                dis.readFully(cipherBytes)

                val key = MyFileEncryptCodec.deriveKeyPBKDF2(password, salt)
                val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
                val plain = String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
                if (plain == VERIFY_TOKEN) {
                    UnlockedVaultKey(vaultId = vaultId, secretKey = key, salt = salt)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    fun renameVault(context: Context, vaultId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        val dir = vaultDir(context, vaultId)
        val jsonFile = File(dir, VAULT_JSON_FILE)
        var createdAt = dir.lastModified()
        if (jsonFile.isFile) {
            runCatching {
                createdAt = JSONObject(jsonFile.readText(StandardCharsets.UTF_8)).optLong("createdAt", createdAt)
            }
        }
        writeVaultJson(jsonFile, vaultId, trimmed, createdAt)
    }

    fun listItems(context: Context, vaultId: String, key: SecretKey): List<VaultItem> {
        val dir = itemsDir(context, vaultId)
        val metaFiles = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".vmeta") }.orEmpty()
        val items = ArrayList<VaultItem>(metaFiles.size)
        for (mf in metaFiles) {
            runCatching {
                val plain = decryptSmallBlob(mf.readBytes(), key)
                val obj = JSONObject(String(plain, StandardCharsets.UTF_8))
                val id = obj.getString("id")
                val dataFile = File(dir, "$id.vdata")
                if (dataFile.isFile) {
                    items.add(
                        VaultItem(
                            id = id,
                            originalPath = obj.getString("originalPath"),
                            originalName = obj.getString("originalName"),
                            mimeType = obj.optString("mimeType", "image/*"),
                            isVideo = obj.optBoolean("isVideo", false),
                            size = obj.optLong("size", 0L),
                            width = obj.optInt("width", 0),
                            height = obj.optInt("height", 0),
                            addedAt = obj.optLong("addedAt", 0L),
                        )
                    )
                }
            }
        }
        return items.sortedByDescending { it.addedAt }
    }

    fun importFile(
        context: Context,
        vaultId: String,
        unlocked: UnlockedVaultKey,
        sourceFile: File,
        shredOriginal: Boolean = true,
    ): VaultItem {
        if (!sourceFile.exists() || !sourceFile.isFile) {
            throw IOException("源文件不存在：${sourceFile.absolutePath}")
        }
        val dir = itemsDir(context, vaultId)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("无法写入保险箱目录（请开启「所有文件访问权限」）")
        }

        val itemId = UUID.randomUUID().toString().replace("-", "")
        val ext = sourceFile.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: if (ext in VIDEO_EXTS) "video/*" else "image/*"
        val isVideo = mime.startsWith("video/") || ext in VIDEO_EXTS

        val (width, height, thumbBytes) = extractMediaDimensionsAndThumb(sourceFile, isVideo)

        val dataTarget = File(dir, "$itemId.vdata")
        val dataPart = File(dir, "$itemId.vdata.part")
        val thumbTarget = File(dir, "$itemId.vthumb")
        val metaTarget = File(dir, "$itemId.vmeta")

        try {
            FileInputStream(sourceFile).buffered(256 * 1024).use { input ->
                FileOutputStream(dataPart).buffered(256 * 1024).use { output ->
                    MyFileEncryptCodec.encryptStreamChunkedGCM(
                        input = input,
                        output = output,
                        secretKey = unlocked.secretKey,
                        salt = unlocked.salt,
                        secretLevel = true,
                    )
                }
            }
            if (!dataPart.renameTo(dataTarget)) {
                dataPart.copyTo(dataTarget, overwrite = true)
                dataPart.delete()
            }

            if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                thumbTarget.writeBytes(encryptSmallBlob(thumbBytes, unlocked.secretKey))
            }

            val now = System.currentTimeMillis()
            val item = VaultItem(
                id = itemId,
                originalPath = sourceFile.absolutePath,
                originalName = sourceFile.name,
                mimeType = mime,
                isVideo = isVideo,
                size = sourceFile.length(),
                width = width,
                height = height,
                addedAt = now,
            )
            val metaJson = JSONObject().apply {
                put("id", item.id)
                put("originalPath", item.originalPath)
                put("originalName", item.originalName)
                put("mimeType", item.mimeType)
                put("isVideo", item.isVideo)
                put("size", item.size)
                put("width", item.width)
                put("height", item.height)
                put("addedAt", item.addedAt)
            }.toString().toByteArray(StandardCharsets.UTF_8)
            metaTarget.writeBytes(encryptSmallBlob(metaJson, unlocked.secretKey))

            if (shredOriginal) {
                FastFileShredder.shredFile(sourceFile, context.applicationContext)
            } else {
                sourceFile.delete()
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(sourceFile.absolutePath),
                    null,
                    null,
                )
            }
            return item
        } catch (t: Throwable) {
            dataPart.delete()
            dataTarget.delete()
            thumbTarget.delete()
            metaTarget.delete()
            throw t
        }
    }

    fun decryptThumbnailBytes(context: Context, vaultId: String, itemId: String, key: SecretKey): ByteArray? {
        val file = File(itemsDir(context, vaultId), "$itemId.vthumb")
        if (!file.isFile) return null
        return runCatching { decryptSmallBlob(file.readBytes(), key) }.getOrNull()
    }

    fun decryptImageToBitmap(
        context: Context,
        vaultId: String,
        itemId: String,
        key: SecretKey,
        maxSide: Int = 2400,
    ): Bitmap? {
        val dataFile = File(itemsDir(context, vaultId), "$itemId.vdata")
        if (!dataFile.isFile) return null
        val baos = ByteArrayOutputStream()
        FileInputStream(dataFile).use { input ->
            decryptChunkedWithKey(input, baos, key)
        }
        val bytes = baos.toByteArray()
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxDim / sample > maxSide) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } finally {
            bytes.fill(0)
        }
    }

    fun decryptVideoToTempFile(context: Context, vaultId: String, item: VaultItem, key: SecretKey): File {
        val dataFile = File(itemsDir(context, vaultId), "${item.id}.vdata")
        if (!dataFile.isFile) throw IOException("加密视频文件缺失")
        val previewDir = File(context.cacheDir, "vault_preview").apply { mkdirs() }
        val ext = item.originalName.substringAfterLast('.', "mp4")
        val tempFile = File(previewDir, "vp_${System.currentTimeMillis()}_${item.id.take(8)}.$ext")
        try {
            FileInputStream(dataFile).use { input ->
                FileOutputStream(tempFile).buffered(256 * 1024).use { output ->
                    decryptChunkedWithKey(input, output, key)
                }
            }
            return tempFile
        } catch (t: Throwable) {
            FastFileShredder.shredFile(tempFile, null)
            throw t
        }
    }

    fun shredTempPreviewDir(context: Context) {
        val dir = File(context.cacheDir, "vault_preview")
        dir.listFiles()?.forEach { FastFileShredder.shredFile(it, null) }
    }

    fun restoreItemToOriginal(context: Context, vaultId: String, item: VaultItem, key: SecretKey): File {
        val dir = itemsDir(context, vaultId)
        val dataFile = File(dir, "${item.id}.vdata")
        if (!dataFile.isFile) throw IOException("加密文件缺失")

        val origFile = File(item.originalPath)
        val targetDir = origFile.parentFile ?: File(context.internalStoragePath, "DCIM/Restored")
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("无法创建恢复目录：${targetDir.absolutePath}")
        }
        val outFile = uniqueTargetFile(targetDir, item.originalName)
        val tmpFile = File(targetDir, "${outFile.name}.part")
        try {
            FileInputStream(dataFile).use { input ->
                FileOutputStream(tmpFile).buffered(256 * 1024).use { output ->
                    decryptChunkedWithKey(input, output, key)
                }
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }

        deleteItemFiles(dir, item.id)
        MediaScannerConnection.scanFile(
            context.applicationContext,
            arrayOf(outFile.absolutePath),
            null,
            null,
        )
        return outFile
    }

    fun deleteItemPermanently(context: Context, vaultId: String, itemId: String) {
        deleteItemFiles(itemsDir(context, vaultId), itemId)
    }

    /** Removes the vault directory automatically when all items inside have been decrypted/removed. */
    fun cleanupVaultIfEmpty(context: Context, vaultId: String): Boolean {
        val dir = vaultDir(context, vaultId)
        if (!dir.exists()) return true
        val itemsFolder = File(dir, ITEMS_DIR)
        val remaining = itemsFolder.listFiles()?.any {
            it.isFile && (it.name.endsWith(".vmeta") || it.name.endsWith(".vdata"))
        } == true
        if (remaining) return false
        File(dir, ITEMS_DIR).listFiles()?.forEach { FastFileShredder.shredFile(it, null) }
        File(dir, VERIFY_FILE).let { FastFileShredder.shredFile(it, null) }
        File(dir, VAULT_JSON_FILE).delete()
        dir.deleteRecursively()
        VaultSession.lockVault(vaultId)
        return true
    }

    fun deleteVault(context: Context, vaultId: String, restoreFirst: Boolean, key: SecretKey?) {
        if (restoreFirst && key != null) {
            val items = listItems(context, vaultId, key)
            for (item in items) {
                restoreItemToOriginal(context, vaultId, item, key)
            }
        }
        val dir = vaultDir(context, vaultId)
        File(dir, ITEMS_DIR).listFiles()?.forEach { FastFileShredder.shredFile(it, null) }
        File(dir, VERIFY_FILE).let { FastFileShredder.shredFile(it, null) }
        File(dir, VAULT_JSON_FILE).delete()
        dir.deleteRecursively()
        VaultSession.lockVault(vaultId)
    }

    private fun deleteItemFiles(dir: File, itemId: String) {
        FastFileShredder.shredFile(File(dir, "$itemId.vdata"), null)
        FastFileShredder.shredFile(File(dir, "$itemId.vthumb"), null)
        FastFileShredder.shredFile(File(dir, "$itemId.vmeta"), null)
    }

    private fun writeVerifyFile(file: File, salt: ByteArray, key: SecretKey) {
        val nonce = ByteArray(GCM_NONCE_SIZE).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        val cipherBytes = cipher.doFinal(VERIFY_TOKEN.toByteArray(StandardCharsets.UTF_8))

        DataOutputStream(FileOutputStream(file)).use { dos ->
            dos.write(MAGIC_VERIFY.toByteArray(StandardCharsets.US_ASCII))
            dos.write(salt)
            dos.write(nonce)
            dos.writeInt(cipherBytes.size)
            dos.write(cipherBytes)
            dos.flush()
        }
    }

    private fun writeVaultJson(file: File, id: String, name: String, createdAt: Long) {
        val obj = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("createdAt", createdAt)
        }
        file.writeText(obj.toString(), StandardCharsets.UTF_8)
    }

    private fun encryptSmallBlob(plain: ByteArray, key: SecretKey): ByteArray {
        val nonce = ByteArray(GCM_NONCE_SIZE).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        val encrypted = cipher.doFinal(plain)
        return ByteArray(GCM_NONCE_SIZE + encrypted.size).also { out ->
            System.arraycopy(nonce, 0, out, 0, GCM_NONCE_SIZE)
            System.arraycopy(encrypted, 0, out, GCM_NONCE_SIZE, encrypted.size)
        }
    }

    private fun decryptSmallBlob(blob: ByteArray, key: SecretKey): ByteArray {
        if (blob.size <= GCM_NONCE_SIZE + 16) throw IOException("Corrupted encrypted blob")
        val nonce = blob.copyOfRange(0, GCM_NONCE_SIZE)
        val ciphertext = blob.copyOfRange(GCM_NONCE_SIZE, blob.size)
        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        return cipher.doFinal(ciphertext)
    }

    /** Decrypts chunked GCM2/SEC2 stream directly with an already-derived [SecretKey] (zero PBKDF2 overhead). */
    private fun decryptChunkedWithKey(rawInput: FileInputStream, output: OutputStream, secretKey: SecretKey) {
        val dis = DataInputStream(rawInput.buffered(256 * 1024))
        val magic = ByteArray(4)
        dis.readFully(magic)
        val salt = ByteArray(SALT_SIZE)
        val baseNonce = ByteArray(GCM_NONCE_SIZE)
        dis.readFully(salt)
        dis.readFully(baseNonce)

        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        var chunkIndex = 0
        while (true) {
            val plainLen = dis.readInt()
            if (plainLen == 0) break
            if (plainLen < 0 || plainLen > 10 * 1024 * 1024) {
                throw IOException("Corrupted vault chunk length $plainLen")
            }
            val cipherChunk = ByteArray(plainLen + 16)
            dis.readFully(cipherChunk)
            val nonce = Arrays.copyOf(baseNonce, GCM_NONCE_SIZE)
            ByteBuffer.wrap(nonce, 8, 4).putInt(chunkIndex)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
            output.write(cipher.doFinal(cipherChunk))
            chunkIndex++
        }
        output.flush()
    }

    private fun extractMediaDimensionsAndThumb(file: File, isVideo: Boolean): Triple<Int, Int, ByteArray?> {
        return if (isVideo) {
            var width = 0
            var height = 0
            var thumbBytes: ByteArray? = null
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val frame = retriever.getFrameAtTime(0L)
                if (frame != null) {
                    thumbBytes = compressBitmapThumb(frame)
                    frame.recycle()
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }
            Triple(width, height, thumbBytes)
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val w = bounds.outWidth.coerceAtLeast(0)
            val h = bounds.outHeight.coerceAtLeast(0)
            var thumbBytes: ByteArray? = null
            if (w > 0 && h > 0) {
                var sample = 1
                while (maxOf(w, h) / (sample * 2) >= THUMB_MAX_SIDE) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
                if (bmp != null) {
                    thumbBytes = compressBitmapThumb(bmp)
                    bmp.recycle()
                }
            }
            Triple(w, h, thumbBytes)
        }
    }

    private fun compressBitmapThumb(src: Bitmap): ByteArray {
        val maxDim = maxOf(src.width, src.height)
        val scaled = if (maxDim > THUMB_MAX_SIDE) {
            val ratio = THUMB_MAX_SIDE.toFloat() / maxDim.toFloat()
            val tw = maxOf(1, (src.width * ratio).toInt())
            val th = maxOf(1, (src.height * ratio).toInt())
            Bitmap.createScaledBitmap(src, tw, th, true)
        } else {
            src
        }
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 78, baos)
        if (scaled !== src) scaled.recycle()
        return baos.toByteArray()
    }

    private fun uniqueTargetFile(dir: File, desiredName: String): File {
        val candidate = File(dir, desiredName)
        if (!candidate.exists()) return candidate
        val dot = desiredName.lastIndexOf('.')
        val stem = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var i = 1
        while (true) {
            val next = File(dir, "${stem}_$i$ext")
            if (!next.exists()) return next
            i++
        }
    }

    private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "webm", "avi", "3gp", "m4v", "ts", "flv")
}

package com.marks.terminal.service

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

interface SafHost {
    fun isForegroundForSaf(): Boolean
    fun launchSafOpen(multiple: Boolean, mimeTypes: Array<String>, onResult: (List<Uri>) -> Unit)
    fun launchSafTree(onResult: (List<Uri>) -> Unit)
    fun launchSafCreate(suggestedName: String, mimeType: String, onResult: (List<Uri>) -> Unit)
}

interface IncomingShareSink {
    fun copyTextToClipboard(text: String)
    fun showToast(message: String)
    fun sharedFilesDir(): File
    fun openUriInput(uri: Uri): Pair<String, InputStream>?
}

/**
 * Implements `marks-open`, `marks-share`, `marks-media-scan`, `marks-notify`,
 * `marks-file-{pick,copy,info}`, and one-way `ACTION_SEND` clipboard capture.
 */
object BridgeFileHandlers {
    private const val DEFAULT_SAF_PICK_TIMEOUT_MS = 30_000L

    @Volatile
    private var safHostRef: WeakReference<SafHost>? = null
    private val safPickInFlight = AtomicBoolean(false)

    fun registerSafHost(host: SafHost?) {
        safHostRef = host?.let(::WeakReference)
    }

    fun cacheSharedDir(context: Context): File = File(context.cacheDir, "shared").apply { mkdirs() }

    fun sanitizeFilename(raw: String?): String {
        val trimmed = raw?.trim().orEmpty().replace(Regex("[/\\\\:*?\"<>|\\u0000-\\u001F]"), "_")
        if (trimmed.isBlank() || trimmed == "." || trimmed == "..") return "shared-${System.currentTimeMillis()}"
        return if (trimmed.length > 120) trimmed.take(120) else trimmed
    }

    fun inferMimeType(nameOrPath: String): String {
        val ext = nameOrPath.substringAfterLast('.', "").lowercase()
        if (ext.isBlank()) return "application/octet-stream"
        return when (ext) {
            "txt", "log", "md", "sh", "kt", "py", "c", "h", "json", "yaml", "yml" -> "text/plain"
            "html", "htm" -> "text/html"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    fun isUnauthorizedPrivatePath(rawPath: String): Boolean {
        if (rawPath.startsWith("content://")) return false
        val normalized = runCatching { File(rawPath).canonicalPath }.getOrElse { rawPath }
        val forbiddenPrefixes = listOf("/system", "/vendor", "/odm", "/product", "/apex", "/data/data", "/data/user", "/proc", "/dev", "/sys")
        return forbiddenPrefixes.any { normalized == it || normalized.startsWith("$it/") }
    }

    fun atomicCopyStreamToFile(inp: InputStream, targetFile: File): Long {
        targetFile.parentFile?.mkdirs()
        val tmp = File(targetFile.parentFile, ".${targetFile.name}.${Thread.currentThread().id}.tmp")
        var total = 0L
        return try {
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                out.flush()
                out.fd.sync()
            }
            if (targetFile.exists()) targetFile.delete()
            check(tmp.renameTo(targetFile)) { "Atomic rename failed for ${targetFile.name}" }
            total
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun openOrShare(
        context: Context,
        isShare: Boolean,
        args: List<String>,
        binaryPayload: ByteArray,
        meta: Map<String, String>,
    ): String {
        val target = args.firstOrNull { !it.startsWith("-") } ?: error("missing path or URI argument")
        if (target.startsWith("http://") || target.startsWith("https://") || target.startsWith("mailto:") || target.startsWith("tel:")) {
            val intent = if (isShare) {
                Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, target) }, "分享链接")
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(target))
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return target
        }

        val resolvedFile = if (binaryPayload.isNotEmpty()) {
            val name = sanitizeFilename(meta["staged_filename"] ?: File(target).name)
            val cacheDir = cacheSharedDir(context)
            val staged = File(cacheDir, "${System.currentTimeMillis()}-$name")
            staged.inputStreamSafeWrite(binaryPayload)
            BridgeClipboardAndInfo.evictSharedCacheLru(cacheDir)
            staged
        } else {
            val file = resolvePublicFile(target)
            require(file.isFile) { "file not found or unreadable: $target" }
            stageFileForProvider(
                file = file,
                allowedDirs = listOf(BridgeClipboardAndInfo.sharedDir(context), cacheSharedDir(context)),
                stageDir = cacheSharedDir(context),
            )
        }

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", resolvedFile)
        val mime = inferMimeType(resolvedFile.name)
        val intent = if (isShare) {
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                "分享文件",
            )
        } else {
            Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, mime); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
        return resolvedFile.name
    }

    fun scanMedia(context: Context, args: List<String>): String {
        val paths = args.filter { !it.startsWith("-") }.map { resolvePublicFile(it).absolutePath }
        require(paths.isNotEmpty()) { "usage: marks-media-scan <path>..." }
        val latch = CountDownLatch(paths.size)
        val results = ArrayList<String>(paths.size)
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { path, uri ->
            synchronized(results) { results.add("$path -> ${uri ?: "ok"}") }
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
        return results.joinToString("\n").ifBlank { "scanned ${paths.size} path(s)" }
    }

    fun postNotification(context: Context, args: List<String>, meta: Map<String, String>): String {
        var explicitId: Int? = null
        var sessionId: Int? = meta["session_id"]?.toIntOrNull()
        var title = ""
        var content = ""
        val positional = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--id" -> if (i + 1 < args.size) explicitId = args[++i].toIntOrNull()
                "-t", "--title" -> if (i + 1 < args.size) title = args[++i]
                "-c", "--content", "--body" -> if (i + 1 < args.size) content = args[++i]
                "--session-id" -> if (i + 1 < args.size) sessionId = args[++i].toIntOrNull()
                else -> if (!args[i].startsWith("-")) positional.add(args[i])
            }
            i++
        }
        if (title.isBlank() && positional.isNotEmpty()) title = positional[0]
        if (content.isBlank() && positional.size > 1) content = positional.drop(1).joinToString(" ")
        if (content.isBlank()) content = title
        val usedId = TerminalForegroundService.postAlert(context, title.ifBlank { "MarkS" }, content, explicitId, sessionId)
        return "notified id=$usedId"
    }

    fun pickViaSaf(args: List<String>, timeoutMs: Long = DEFAULT_SAF_PICK_TIMEOUT_MS): String {
        val host = safHostRef?.get() ?: error("ERR_UI_UNAVAILABLE: MarkS UI 未在前台打开，无法弹出文件选择器")
        if (!host.isForegroundForSaf()) {
            error("ERR_UI_BACKGROUND: 应用不在前台，无法弹出文件选择器")
        }
        if (!safPickInFlight.compareAndSet(false, true)) {
            error("ERR_BUSY: 已有文件选择请求正在进行")
        }
        return try {
            val mode = when {
                args.contains("--tree") || args.contains("--dir") -> "tree"
                args.contains("--create") -> "create"
                else -> "open"
            }
            val multi = args.contains("--multiple") || args.contains("-m")
            val mimeIdx = args.indexOf("--mime")
            val mime = if (mimeIdx >= 0 && mimeIdx + 1 < args.size) args[mimeIdx + 1] else "*/*"
            val nameIdx = args.indexOf("--name")
            val suggested = if (nameIdx >= 0 && nameIdx + 1 < args.size) sanitizeFilename(args[nameIdx + 1]) else "export.bin"
            val future = CompletableFuture<List<Uri>>()
            when (mode) {
                "tree" -> host.launchSafTree { uris -> future.complete(uris) }
                "create" -> host.launchSafCreate(suggested, mime) { uris -> future.complete(uris) }
                else -> host.launchSafOpen(multi, arrayOf(mime)) { uris -> future.complete(uris) }
            }
            val picked = try {
                future.get(timeoutMs.coerceIn(1_000L, 60_000L), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(false)
                error("ERR_TIMEOUT: 等待文件选择超时")
            }
            if (picked.isEmpty()) "" else picked.joinToString("\n") { it.toString() }
        } finally {
            safPickInFlight.set(false)
        }
    }

    fun copyFileOrUri(context: Context, args: List<String>): String {
        val items = args.filter { !it.startsWith("-") }
        require(items.size >= 2) { "usage: marks-file-copy <src_path_or_uri> <dst_path_or_uri>" }
        val src = items[0]; val dst = items[1]
        require(!isUnauthorizedPrivatePath(src) && !isUnauthorizedPrivatePath(dst)) { "unauthorized Android private path blocked" }

        val cr = context.contentResolver
        val bytes = openAnyInput(context, cr, src)?.use { inp ->
            if (dst.startsWith("content://")) {
                cr.openOutputStream(Uri.parse(dst))?.use { out -> inp.copyTo(out, 65536) }
                    ?: error("failed to open destination content URI")
            } else {
                val outFile = resolveWritableDestFile(context, dst, src)
                atomicCopyStreamToFile(inp, outFile)
            }
        } ?: error("failed to open source: $src")
        return "copied $bytes bytes"
    }

    fun fileInfo(context: Context, args: List<String>): String {
        val target = args.firstOrNull { !it.startsWith("-") } ?: error("usage: marks-file-info <path_or_uri>")
        require(!isUnauthorizedPrivatePath(target)) { "unauthorized Android private path blocked" }
        if (target.startsWith("content://")) {
            val uri = Uri.parse(target)
            val name = queryDisplayName(context.contentResolver, uri) ?: "unknown"
            val mime = context.contentResolver.getType(uri) ?: inferMimeType(name)
            val size = queryUriSize(context.contentResolver, uri)
            return "name=$name\nsize=$size\nmime=$mime\nuri=$uri"
        }
        val file = resolvePublicFile(target)
        require(file.exists()) { "path not found: $target" }
        return "name=${file.name}\nsize=${file.length()}\nmime=${inferMimeType(file.name)}\npath=${file.absolutePath}"
    }

    fun processIncomingShare(
        action: String?,
        extraText: String?,
        streamUri: Uri?,
        sink: IncomingShareSink,
    ): Boolean {
        if (action != Intent.ACTION_SEND) return false
        if (!extraText.isNullOrEmpty() && streamUri == null) {
            sink.copyTextToClipboard(extraText)
            sink.showToast("已复制分享内容到剪贴板")
            return true
        }
        if (streamUri != null) {
            val pair = sink.openUriInput(streamUri) ?: return false
            val safeName = sanitizeFilename(pair.first)
            val dest = File(sink.sharedFilesDir(), "${System.currentTimeMillis()}-$safeName")
            pair.second.use { inp -> atomicCopyStreamToFile(inp, dest) }
            BridgeClipboardAndInfo.evictSharedCacheLru(sink.sharedFilesDir())
            sink.copyTextToClipboard("/tmp/marks-shared/${dest.name}")
            sink.showToast("已接收文件并复制容器路径到剪贴板")
            return true
        }
        return false
    }

    fun handleIncomingShareIntent(context: Context, intent: Intent, showToast: (String) -> Unit): Boolean {
        val streamUri = if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        val extraText = intent.getStringExtra(Intent.EXTRA_TEXT)
        val sink = object : IncomingShareSink {
            override fun copyTextToClipboard(text: String) {
                BridgeClipboardAndInfo.writeClipboard(context, "text/plain", text.toByteArray())
            }
            override fun showToast(message: String) = showToast(message)
            override fun sharedFilesDir(): File = BridgeClipboardAndInfo.sharedDir(context)
            override fun openUriInput(uri: Uri): Pair<String, InputStream>? {
                val name = queryDisplayName(context.contentResolver, uri) ?: "shared-item"
                val inp = context.contentResolver.openInputStream(uri) ?: return null
                return name to inp
            }
        }
        return processIncomingShare(intent.action, extraText, streamUri, sink)
    }

    private fun resolvePublicFile(raw: String): File {
        val sdRoot = Environment.getExternalStorageDirectory().absolutePath
        val mapped = when {
            raw == "/sdcard" -> sdRoot
            raw.startsWith("/sdcard/") -> "$sdRoot/${raw.removePrefix("/sdcard/")}"
            else -> raw
        }
        require(!isUnauthorizedPrivatePath(mapped)) { "unauthorized path: $raw" }
        val allowed = listOf(Environment.getExternalStorageDirectory(), File("/storage/emulated/0"), File("/tmp/marks-shared"))
        return RootSecurityManager.validateReadablePath(mapped, allowed).getOrElse { throw IllegalArgumentException(it.message ?: "unauthorized path") }
    }

    private fun resolveWritableDestFile(context: Context, dst: String, src: String): File {
        if (dst.startsWith("/tmp/marks-shared/")) {
            val rel = sanitizeFilename(dst.removePrefix("/tmp/marks-shared/"))
            return File(BridgeClipboardAndInfo.sharedDir(context), rel)
        }
        val f = resolvePublicFile(dst)
        return if (f.isDirectory) File(f, sanitizeFilename(src.substringAfterLast('/'))) else f
    }

    private fun openAnyInput(context: Context, cr: ContentResolver, src: String): InputStream? {
        if (src.startsWith("content://")) return cr.openInputStream(Uri.parse(src))
        if (src.startsWith("/tmp/marks-shared/")) {
            val f = File(BridgeClipboardAndInfo.sharedDir(context), sanitizeFilename(src.removePrefix("/tmp/marks-shared/")))
            return if (f.isFile) f.inputStream() else null
        }
        val f = resolvePublicFile(src)
        return if (f.isFile) f.inputStream() else null
    }

    private fun queryDisplayName(cr: ContentResolver, uri: Uri): String? = runCatching {
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun queryUriSize(cr: ContentResolver, uri: Uri): Long = runCatching {
        cr.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getLong(0) else -1L
        } ?: -1L
    }.getOrElse { -1L }

    internal fun stageFileForProvider(
        file: File,
        allowedDirs: List<File>,
        stageDir: File,
        maxBytes: Long = BridgeClipboardAndInfo.MAX_CLIP_CACHE_BYTES,
        nowMs: Long = System.currentTimeMillis(),
    ): File {
        val canonFile = file.canonicalFile
        val alreadyStaged = allowedDirs.any { dir ->
            val canonDir = dir.canonicalFile
            canonFile.path.startsWith(canonDir.path.trimEnd('/') + "/")
        }
        if (alreadyStaged) return canonFile
        val len = canonFile.length()
        require(len <= maxBytes) { "file exceeds FileProvider staging limit ($len > $maxBytes)" }
        stageDir.mkdirs()
        val staged = File(stageDir, "$nowMs-${sanitizeFilename(canonFile.name)}")
        canonFile.inputStream().use { inp -> atomicCopyStreamToFile(inp, staged) }
        BridgeClipboardAndInfo.evictSharedCacheLru(stageDir)
        return staged
    }

    private fun File.inputStreamSafeWrite(bytes: ByteArray) = atomicCopyStreamToFile(bytes.inputStream(), this)
}

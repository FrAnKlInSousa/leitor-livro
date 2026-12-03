package br.com.leitor

import android.content.Intent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebResourceError
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.io.ByteArrayInputStream
import java.io.FileOutputStream
import java.io.Closeable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.security.MessageDigest
import kotlin.math.roundToInt
import java.util.UUID
import java.util.zip.ZipFile
import com.github.junrar.Archive

private val Ink = Color(0xFF171713)
private val Paper = Color(0xFFF5F1E8)
private val Yellow = Color(0xFFF2C230)
private val Muted = Color(0xFF827E73)

private data class ReaderDocument(
    val title: String,
    val html: String? = null,
    val baseUrl: String? = null,
    val assetRoot: File? = null,
    val chapters: List<BookChapter> = emptyList(),
    val pageSource: ReaderPageSource? = null,
    val error: String? = null,
)

private data class BookChapter(val title: String, val anchor: String)

private interface ReaderPageSource : Closeable {
    val pageCount: Int
    fun renderPage(index: Int, targetWidthPx: Int): Bitmap
    fun aspectRatio(index: Int): Float? = null
}

private class PdfPageSource(private val tempDirectory: File, pdfFile: File) : ReaderPageSource {
    private val descriptor = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try {
        PdfRenderer(descriptor)
    } catch (error: Throwable) {
        descriptor.close()
        throw error
    }
    override val pageCount: Int = renderer.pageCount
    private val pageAspectRatios = FloatArray(pageCount)

    @Synchronized
    override fun aspectRatio(index: Int): Float {
        if (pageAspectRatios[index] <= 0f) {
            renderer.openPage(index).use { page ->
                pageAspectRatios[index] = page.width.toFloat() / page.height.coerceAtLeast(1)
            }
        }
        return pageAspectRatios[index]
    }

    @Synchronized
    override fun renderPage(index: Int, targetWidthPx: Int): Bitmap {
        renderer.openPage(index).use { page ->
            val scale = minOf(targetWidthPx.coerceAtLeast(480).toFloat() / page.width, 2400f / page.height)
                .coerceAtMost(2f)
            val width = (page.width * scale).roundToInt().coerceAtLeast(1)
            val height = (page.height * scale).roundToInt().coerceAtLeast(1)
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                bitmap.eraseColor(AndroidColor.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    @Synchronized
    override fun close() {
        runCatching { renderer.close() }
        runCatching { descriptor.close() }
        tempDirectory.deleteRecursively()
    }
}

private class ImagePageSource(private val directory: File, private val pages: List<File>) : ReaderPageSource {
    override val pageCount: Int get() = pages.size
    private val pageAspectRatios = FloatArray(pageCount)

    @Synchronized
    override fun aspectRatio(index: Int): Float {
        if (pageAspectRatios[index] <= 0f) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(pages[index].absolutePath, bounds)
            pageAspectRatios[index] = bounds.outWidth.toFloat() / bounds.outHeight.coerceAtLeast(1)
        }
        return pageAspectRatios[index]
    }

    @Synchronized
    override fun renderPage(index: Int, targetWidthPx: Int): Bitmap {
        val file = pages[index]
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > targetWidthPx || bounds.outHeight / sampleSize > 3000) {
            sampleSize *= 2
        }
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: error("Não foi possível decodificar a imagem ${file.name}")
    }

    @Synchronized
    override fun close() {
        directory.deleteRecursively()
    }
}

private val comicImageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

private fun naturalPageKey(path: String): String = Regex("\\d+").replace(path.lowercase(Locale.ROOT)) { match ->
    match.value.padStart(12, '0')
}

internal class ReadingProgressStore(context: Context) {
    private val preferences = context.getSharedPreferences("reading_progress", Context.MODE_PRIVATE)

    fun keyFor(uri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray())
        return "book_${digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }}"
    }

    fun load(key: String): Float = preferences.getFloat(key, 0f).coerceIn(0f, 1f)

    fun save(key: String, progress: Float) {
        preferences.edit().putFloat(key, progress.coerceIn(0f, 1f)).apply()
    }

    fun rememberBook(uri: Uri) {
        preferences.edit().putString("last_opened_book", uri.toString()).apply()
    }

    fun lastBook(): Uri? = preferences.getString("last_opened_book", null)?.let(Uri::parse)

    fun clearLastBook() {
        preferences.edit().remove("last_opened_book").apply()
    }
}

private class ReaderSettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences("reader_settings", Context.MODE_PRIVATE)
    val minSpeed: Float get() = preferences.getFloat("min_speed", 0.1f).coerceIn(0.1f, 7f)
    val maxSpeed: Float get() = preferences.getFloat("max_speed", 2.5f).coerceIn(minSpeed, 7f)

    fun saveRange(min: Float, max: Float) {
        preferences.edit().putFloat("min_speed", min.coerceIn(0.1f, 7f))
            .putFloat("max_speed", max.coerceIn(min, 7f)).apply()
    }

    fun reset() {
        preferences.edit().putFloat("min_speed", 0.1f).putFloat("max_speed", 2.5f).apply()
    }
}

private fun speedSliderSteps(min: Float, max: Float): Int =
    (((max - min) * 10).roundToInt() - 1).coerceAtLeast(0)

private fun speedLabel(value: Float): String = "%.1f".format(Locale.getDefault(), value)

class ReaderDiagnostics internal constructor(
    private val file: File,
    private val progressStore: ReadingProgressStore,
) {
    private val lock = Any()
    private val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var progressKey: String? = null
    @Volatile private var pendingRestore: Float? = null

    fun selectBook(key: String, progress: Float) {
        progressKey = key
        pendingRestore = progress.coerceIn(0f, 1f)
    }

    fun takePendingRestore(): Float? {
        val progress = pendingRestore
        pendingRestore = null
        return progress
    }

    fun begin(bookTitle: String, details: String) {
        synchronized(lock) {
            file.parentFile?.mkdirs()
            file.writeText("Entrelinhas reader diagnostics\nStarted: ${timestamp.format(Date())}\nBook: $bookTitle\n$details\n\n")
        }
    }

    fun log(message: String) {
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                file.appendText("${timestamp.format(Date())} $message\n")
            }
        }
    }

    @JavascriptInterface
    fun fromWebView(message: String) = log("WEBVIEW $message")

    @JavascriptInterface
    fun saveProgress(progress: Double) {
        progressKey?.let { progressStore.save(it, progress.toFloat()) }
    }

    fun writeTo(output: OutputStream) {
        synchronized(lock) { file.inputStream().use { it.copyTo(output) } }
    }

    fun location(): String = file.absolutePath
}

private class ReaderNavigationBridge(private val onInternalLink: (Float) -> Unit) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onInternalLink(scrollY: Double) {
        mainHandler.post { onInternalLink(scrollY.toFloat().coerceAtLeast(0f)) }
    }
}

class MainActivity : ComponentActivity() {
    private val progressStore by lazy { ReadingProgressStore(this) }
    private val settingsStore by lazy { ReaderSettingsStore(this) }
    private val diagnostics by lazy { ReaderDiagnostics(File(filesDir, "reader-diagnostics.txt"), progressStore) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ReaderApp(::loadDocument, diagnostics, progressStore, settingsStore) }
    }

    private fun loadDocument(uri: Uri, onResult: (ReaderDocument) -> Unit) {
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val title = displayName(uri)
        val mime = contentResolver.getType(uri).orEmpty()
        val ext = title.substringAfterLast('.', "").lowercase()
        diagnostics.begin(title, "MIME: $mime\nExtension: $ext\n")
        diagnostics.log("OPEN uriScheme=${uri.scheme} mime=$mime ext=$ext")
        when {
            mime == "application/pdf" || ext == "pdf" -> openPdf(uri, title, onResult)
            ext == "cbr" || mime.contains("comicbook-rar") -> openComicArchive(uri, title, isRar = true, onResult = onResult)
            ext == "cbz" || mime.contains("comicbook+zip") -> openComicArchive(uri, title, isRar = false, onResult = onResult)
            mime == "text/plain" || ext == "txt" -> runCatching {
                contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            }.onSuccess { raw -> onResult(ReaderDocument(title, textHtml(raw), "file:///android_asset/")) }
                .onFailure { onResult(ReaderDocument(title, error = "Não foi possível abrir este arquivo de texto.")) }
            mime == "text/html" || ext in setOf("html", "htm") -> runCatching {
                contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            }.onSuccess { onResult(ReaderDocument(title, Jsoup.parse(it).html(), "file:///android_asset/")) }
                .onFailure { onResult(ReaderDocument(title, error = "Não foi possível abrir este arquivo HTML.")) }
            mime == "application/epub+zip" || ext == "epub" -> openEpub(uri, title, onResult)
            else -> onResult(ReaderDocument(title, error = "Formato não reconhecido. Abra EPUB, PDF, CBR, CBZ, TXT ou HTML."))
        }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.let { return it }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "Livro"
    }

    private fun openPdf(uri: Uri, title: String, onResult: (ReaderDocument) -> Unit) {
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val directory = File(cacheDir, "reader-pages/${UUID.randomUUID()}").apply { mkdirs() }
                    val pdfFile = File(directory, "book.pdf")
                    try {
                        contentResolver.openInputStream(uri)!!.use { input -> pdfFile.outputStream().use(input::copyTo) }
                        PdfPageSource(directory, pdfFile).also { source ->
                            if (source.pageCount <= 0) {
                                source.close()
                                error("PDF sem páginas")
                            }
                        }
                    } catch (error: Throwable) {
                        directory.deleteRecursively()
                        throw error
                    }
                }
            }
            result.onSuccess { source ->
                diagnostics.log("PDF_READY pages=${source.pageCount}")
                onResult(ReaderDocument(title, pageSource = source))
            }.onFailure { error ->
                diagnostics.log("PDF_ERROR ${error.stackTraceToString()}")
                onResult(ReaderDocument(title, error = "Não foi possível abrir este PDF. O arquivo pode estar protegido ou corrompido."))
            }
        }
    }

    private fun openComicArchive(uri: Uri, title: String, isRar: Boolean, onResult: (ReaderDocument) -> Unit) {
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val directory = File(cacheDir, "reader-pages/${UUID.randomUUID()}").apply { mkdirs() }
                    val archiveFile = File(directory, if (isRar) "comic.cbr" else "comic.cbz")
                    try {
                        contentResolver.openInputStream(uri)!!.use { input -> archiveFile.outputStream().use(input::copyTo) }
                        val pages = if (isRar) extractRarPages(archiveFile, directory) else extractZipPages(archiveFile, directory)
                        require(pages.isNotEmpty()) { "O arquivo não contém imagens de páginas reconhecidas" }
                        ImagePageSource(directory, pages)
                    } catch (error: Throwable) {
                        directory.deleteRecursively()
                        throw error
                    }
                }
            }
            result.onSuccess { source ->
                diagnostics.log("COMIC_READY rar=$isRar pages=${source.pageCount}")
                onResult(ReaderDocument(title, pageSource = source))
            }.onFailure { error ->
                diagnostics.log("COMIC_ERROR rar=$isRar ${error.stackTraceToString()}")
                val format = if (isRar) "CBR/RAR" else "CBZ/ZIP"
                onResult(ReaderDocument(title, error = "Não foi possível abrir este arquivo $format. Verifique se está íntegro e não está protegido por senha."))
            }
        }
    }

    private fun archiveOutputFile(root: File, archivePath: String): File {
        val safeRelativePath = archivePath.replace('\\', '/').removePrefix("/")
        val rootPath = root.canonicalPath + File.separator
        val output = File(root, safeRelativePath).canonicalFile
        require(output.path.startsWith(rootPath)) { "Caminho inválido dentro do arquivo" }
        return output
    }

    private fun extractZipPages(archiveFile: File, directory: File): List<File> {
        val pages = mutableListOf<File>()
        ZipFile(archiveFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val extension = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (entry.isDirectory || extension !in comicImageExtensions) continue
                val output = archiveOutputFile(directory, entry.name)
                output.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input -> output.outputStream().use(input::copyTo) }
                pages += output
            }
        }
        return pages.sortedWith(compareBy<File>({ naturalPageKey(it.relativeTo(directory).path) }, { it.path.lowercase(Locale.ROOT) }))
    }

    private fun extractRarPages(archiveFile: File, directory: File): List<File> {
        val pages = mutableListOf<File>()
        Archive(archiveFile).use { archive ->
            var header = archive.nextFileHeader()
            while (header != null) {
                val name = header.fileName
                val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (!header.isDirectory && extension in comicImageExtensions) {
                    val output = archiveOutputFile(directory, name)
                    output.parentFile?.mkdirs()
                    FileOutputStream(output).use { stream -> archive.extractFile(header, stream) }
                    pages += output
                }
                header = archive.nextFileHeader()
            }
        }
        return pages.sortedWith(compareBy<File>({ naturalPageKey(it.relativeTo(directory).path) }, { it.path.lowercase(Locale.ROOT) }))
    }

    private fun openEpub(uri: Uri, title: String, onResult: (ReaderDocument) -> Unit) {
        runCatching {
            val root = File(cacheDir, "books/${UUID.randomUUID()}").apply { mkdirs() }
            val archive = File(root, "book.epub")
            contentResolver.openInputStream(uri)!!.use { input -> archive.outputStream().use { output -> input.copyTo(output) } }
            ZipFile(archive).use { zip ->
                val rootPath = root.canonicalPath + File.separator
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val out = File(root, entry.name).canonicalFile
                    require(out.path.startsWith(rootPath)) { "Invalid EPUB path" }
                    if (entry.isDirectory) out.mkdirs() else {
                        out.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { input -> out.outputStream().use(input::copyTo) }
                    }
                }

                val container = File(root, "META-INF/container.xml")
                val containerDoc = Jsoup.parse(container, "UTF-8", "", Parser.xmlParser())
                val packagePath = containerDoc.getElementsByTag("rootfile").first()?.attr("full-path")
                    ?: error("EPUB sem arquivo de pacote")
                val packageFile = File(root, packagePath)
                val packageDoc = Jsoup.parse(packageFile, "UTF-8", "", Parser.xmlParser())
                val packageDir = packagePath.substringBeforeLast('/', "")
                val manifest = packageDoc.getElementsByTag("item").associate { item ->
                    item.attr("id") to resolvePath(packageDir, item.attr("href"))
                }
                val spinePaths = packageDoc.getElementsByTag("itemref")
                    .mapNotNull { manifest[it.attr("idref")] }
                    .filter { File(root, it).isFile }
                require(spinePaths.isNotEmpty()) { "EPUB sem capítulos no spine" }
                val chapterIdByPath = spinePaths.withIndex().associate { it.value to "chapter-${it.index}" }
                val navPath = packageDoc.getElementsByTag("item").firstOrNull {
                    "nav" in it.attr("properties").split(Regex("\\s+"))
                }?.let { manifest[it.attr("id")] }
                val chapters = navPath?.let { path ->
                    val navDoc = Jsoup.parse(File(root, path), "UTF-8", "", Parser.xmlParser())
                    val toc = navDoc.getElementsByTag("nav").firstOrNull {
                        it.attr("epub:type") == "toc" || it.attr("role") == "doc-toc" || it.id() == "toc"
                    } ?: navDoc.getElementsByTag("nav").firstOrNull()
                    toc?.select("a[href]")?.mapNotNull { link ->
                        val target = runCatching { URI(link.attr("href")) }.getOrNull() ?: return@mapNotNull null
                        val targetPath = resolvePath(path.substringBeforeLast('/', ""), target.path.orEmpty())
                        val chapterId = chapterIdByPath[targetPath] ?: return@mapNotNull null
                        val anchor = target.fragment?.let { "$chapterId--$it" } ?: chapterId
                        link.text().trim().takeIf(String::isNotBlank)?.let { BookChapter(it, anchor) }
                }.orEmpty()
                }.orEmpty().ifEmpty {
                    spinePaths.mapIndexedNotNull { index, path ->
                        val doc = Jsoup.parse(File(root, path), "UTF-8", "", Parser.htmlParser())
                        doc.selectFirst("h1")?.text()?.trim()?.takeIf(String::isNotBlank)
                            ?.let { BookChapter(it, "chapter-$index") }
                    }
                }
                diagnostics.log("EPUB package=$packagePath spineCount=${spinePaths.size} nav=$navPath chapterCount=${chapters.size} archiveBytes=${archive.length()}")
                val sections = StringBuilder()
                val stylesheets = linkedSetOf<String>()
                val inlineStyles = mutableListOf<String>()

                spinePaths.forEachIndexed { index, path ->
                    val chapterFile = File(root, path)
                    val doc = Jsoup.parse(chapterFile, "UTF-8", chapterFile.toURI().toString())
                    doc.select("link[rel~=(?i)stylesheet][href]").forEach { link ->
                        val cssPath = resolvePath(path.substringBeforeLast('/', ""), link.attr("href").substringBefore('#'))
                        val cssFile = File(root, cssPath)
                        if (cssFile.isFile) stylesheets += assetUrl(cssPath)
                    }
                    doc.select("style").forEach { style ->
                        inlineStyles += rebaseCss(style.data(), path, root)
                    }
                    val chapterId = "chapter-$index"
                    val body = doc.body()
                    body.select("[id], [name]").forEach { node ->
                        node.attr("id")?.takeIf(String::isNotBlank)?.let { node.attr("id", "$chapterId--$it") }
                        node.attr("name")?.takeIf(String::isNotBlank)?.let { node.attr("name", "$chapterId--$it") }
                    }
                    body.select("img[src], source[src], audio[src], video[src], video[poster], image, use").forEach { node ->
                        val attr = when {
                            node.hasAttr("src") -> "src"
                            node.hasAttr("poster") -> "poster"
                            node.hasAttr("xlink:href") -> "xlink:href"
                            else -> "href"
                        }
                        val reference = node.attr(attr)
                        val resolvedResource = resolveResource(path, reference, root)
                        node.attr(attr, resolvedResource)
                        if (node.normalName() == "img" && resolvedResource.startsWith("https://epub.local/epub/")) {
                            val localPath = Uri.decode(Uri.parse(resolvedResource).encodedPath.orEmpty().removePrefix("/epub/"))
                            val imageFile = File(root, localPath)
                            diagnostics.log("EPUB_IMAGE chapter=$path ref=$reference resolved=$resolvedResource exists=${imageFile.isFile} bytes=${imageFile.length()}")
                            if ((!node.hasAttr("width") || !node.hasAttr("height")) && imageFile.isFile) {
                                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeFile(imageFile.absolutePath, bounds)
                                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                                    if (!node.hasAttr("width")) node.attr("width", bounds.outWidth.toString())
                                    if (!node.hasAttr("height")) node.attr("height", bounds.outHeight.toString())
                                }
                            }
                            node.attr("src", resolvedResource)
                            node.removeAttr("data-reader-src")
                            node.removeAttr("loading")
                            node.attr("decoding", "async")
                        }
                    }
                    body.select("[style]").forEach { node -> node.attr("style", rebaseCss(node.attr("style"), path, root)) }
                    body.select("a[href]").forEach { link ->
                        val href = link.attr("href")
                        if (href.startsWith('#')) {
                            link.attr("href", "#$chapterId--${href.drop(1)}")
                        } else {
                            runCatching { URI(href) }.getOrNull()?.takeIf { !it.isAbsolute }?.let { target ->
                                val resolved = resolvePath(path.substringBeforeLast('/', ""), target.path.orEmpty())
                                chapterIdByPath[resolved]?.let { targetChapter ->
                                    val anchor = target.fragment?.let { "--$it" }.orEmpty()
                                    link.attr("href", "#$targetChapter$anchor")
                                }
                            }
                        }
                    }
                    sections.append("<section id=\"").append(chapterId).append("\">")
                        .append(body.html()).append("</section>")
                }
                val headLinks = stylesheets.joinToString("") { "<link rel=\"stylesheet\" href=\"$it\">" } +
                    inlineStyles.joinToString("") { "<style>$it</style>" }
                ReaderDocument(
                    title,
                    html = htmlPage(sections.toString(), headLinks),
                    baseUrl = "https://epub.local/epub/",
                    assetRoot = root,
                    chapters = chapters,
                )
            }
        }.onSuccess(onResult).onFailure { error ->
            diagnostics.log("EPUB_OPEN_ERROR ${error.stackTraceToString()}")
            onResult(ReaderDocument(title, error = "Não foi possível ler este EPUB. Verifique se o arquivo não está protegido ou corrompido."))
        }
    }

    private fun resolvePath(baseDirectory: String, reference: String): String {
        val resolved = URI(if (baseDirectory.isBlank()) "" else "$baseDirectory/").resolve(reference).normalize()
        return resolved.path.orEmpty().removePrefix("/")
    }

    private fun resolveResource(chapterPath: String, reference: String, root: File): String {
        if (reference.startsWith("data:") || reference.startsWith("http:") || reference.startsWith("https:") || reference.startsWith("file:")) return reference
        val path = resolvePath(chapterPath.substringBeforeLast('/', ""), reference.substringBefore('#').substringBefore('?'))
        val file = File(root, path)
        return if (file.isFile) assetUrl(path) else reference
    }

    private fun assetUrl(path: String): String = "https://epub.local/epub/${Uri.encode(path, "/") }"

    private fun rebaseCss(css: String, chapterPath: String, root: File): String =
        Regex("""url\((['"]?)(.*?)\1\)""", RegexOption.IGNORE_CASE).replace(css) { match ->
            val reference = match.groupValues[2].trim()
            "url(\"${resolveResource(chapterPath, reference, root)}\")"
        }

    private fun textHtml(text: String): String {
        val paragraphs = text.trim().split(Regex("\\n\\s*\\n"))
            .filter(String::isNotBlank).joinToString("") { "<p>${org.jsoup.nodes.TextNode(it.trim()).outerHtml().replace("\n", "<br>")}</p>" }
        return htmlPage(paragraphs)
    }
}

private fun htmlPage(content: String, headContent: String = ""): String = """
<!doctype html><html><head><meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
$headContent
<style>
html { scroll-behavior: auto; background: #171713 !important; width: 100%; max-width: 100%; overflow-x: hidden !important; }
body { width: 100%; max-width: 100%; margin: 0; overflow-x: hidden !important; background: #171713 !important; color: #f5f1e8 !important; font: 20px/1.72 Georgia, serif; }
body * { color: #f5f1e8 !important; background-color: transparent !important; }
#reader { box-sizing: border-box; width: 100%; max-width: 820px; margin: 0 auto; padding: 30px 26px 70px; overflow-x: clip; overflow-wrap: anywhere; }
p { margin: 0 0 1.15em; text-indent: 1.2em; } h1,h2,h3,h4,h5,h6 { line-height: 1.25; margin: 1.4em 0 .7em; }
img,svg,video { display: block; max-width: 100%; height: auto; margin-left: auto; margin-right: auto; } 
#reader img { height: auto !important; max-height: none !important; }
table { max-width:100%; } a, a * { color: #f2c230 !important; }
blockquote { margin-left: 1em; padding-left: 1em; border-left: 3px solid #d1ad35; }
</style></head><body><main id="reader">$content</main>
<script>
(() => {
  const reportImage = (image, index, event) => {
    const src = image.currentSrc || image.src || '';
    const rect = image.getBoundingClientRect();
    const style = getComputedStyle(image);
    const root = document.documentElement;
    window.ReaderDiagnostics?.fromWebView('IMAGE_' + event + ' index=' + index + ' src=' + src + ' complete=' + image.complete + ' natural=' + image.naturalWidth + 'x' + image.naturalHeight + ' box=' + Math.round(rect.x) + ',' + Math.round(rect.y) + ',' + Math.round(rect.width) + ',' + Math.round(rect.height) + ' css=' + style.display + ',' + style.visibility + ',' + style.opacity + ',' + style.width + 'x' + style.height + ' max=' + style.maxWidth + '/' + style.maxHeight + ' attr=' + image.getAttribute('width') + 'x' + image.getAttribute('height') + ' viewport=' + window.innerWidth + 'x' + window.innerHeight + ' doc=' + root.clientWidth + '/' + root.scrollWidth);
  };
  const images = Array.from(document.images);
  images.forEach((image, index) => {
    image.addEventListener('load', () => reportImage(image, index, 'LOAD'));
    image.addEventListener('error', () => reportImage(image, index, 'ERROR'));
    if (image.complete) reportImage(image, index, image.naturalWidth > 0 ? 'READY' : 'BROKEN');
  });
  window.ReaderDiagnostics?.fromWebView('DOCUMENT_READY imageCount=' + images.length + ' imagesWithSrc=' + images.filter(image => !!image.src).length);

  document.addEventListener('click', event => {
    const rawTarget = event.target;
    const element = rawTarget && (rawTarget.nodeType === 1 ? rawTarget : rawTarget.parentElement);
    const link = element?.closest?.('a[href]');
    if (!link) return;
    let destination;
    try { destination = new URL(link.href, document.baseURI); } catch (_) { return; }
    if (destination.origin === window.location.origin && destination.pathname.startsWith('/epub/')) {
      window.ReaderDiagnostics?.fromWebView('INTERNAL_LINK_CLICK href=' + link.getAttribute('href') + ' y=' + window.scrollY);
      window.ReaderNavigation?.onInternalLink(Number(window.scrollY));
    }
  }, true);

  let positionRestored = false, resumeIsReady = false, progressSaveTimer = 0;
  const currentProgress = () => {
    const max = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
    return Math.max(0, Math.min(1, window.scrollY / max));
  };
  const saveReaderPosition = () => {
    progressSaveTimer = 0;
    if (resumeIsReady) window.ReaderDiagnostics?.saveProgress(currentProgress());
  };
  const scheduleProgressSave = () => {
    if (resumeIsReady && !progressSaveTimer) progressSaveTimer = window.setTimeout(saveReaderPosition, 400);
  };
  window.addEventListener('scroll', scheduleProgressSave, { passive: true });
  window.addEventListener('pagehide', saveReaderPosition);
  window.saveReaderPosition = saveReaderPosition;
  window.restoreReaderPosition = value => {
    const applyRestore = () => {
      if (positionRestored) return;
      positionRestored = true;
      const max = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
      window.scrollTo(0, max * Math.max(0, Math.min(1, Number(value) || 0)));
      window.setTimeout(() => { resumeIsReady = true; saveReaderPosition(); }, 250);
    };
    if (document.fonts && document.fonts.ready) document.fonts.ready.then(applyRestore);
    window.setTimeout(applyRestore, 1000);
  };

  let speed = 0, frame = 0, scrollStartTime = 0, scrollStartY = 0;
  let manualScrollActive = false, manualGestureActive = false, manualScrollTimer = 0;
  const tick = now => {
    if (speed <= 0) { frame = 0; return; }
    const maxScroll = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
    window.scrollTo(0, Math.min(maxScroll, scrollStartY + speed * (now - scrollStartTime) / 1000));
    if (window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 1) {
      speed = 0; frame = 0; return;
    }
    frame = requestAnimationFrame(tick);
  };
  const pauseForManualScroll = () => {
    if (speed <= 0) return;
    manualScrollActive = true;
    cancelAnimationFrame(frame);
    frame = 0;
    window.clearTimeout(manualScrollTimer);
  };
  const scheduleAutoScrollResume = () => {
    if (!manualScrollActive || manualGestureActive || speed <= 0) return;
    window.clearTimeout(manualScrollTimer);
    manualScrollTimer = window.setTimeout(() => {
      manualScrollActive = false;
      scrollStartY = window.scrollY;
      scrollStartTime = performance.now();
      frame = requestAnimationFrame(tick);
    }, 140);
  };
  const beginManualGesture = () => {
    manualGestureActive = true;
    pauseForManualScroll();
  };
  const endManualGesture = () => {
    manualGestureActive = false;
    scheduleAutoScrollResume();
  };
  document.addEventListener('touchstart', beginManualGesture, { passive: true });
  document.addEventListener('touchend', endManualGesture, { passive: true });
  document.addEventListener('touchcancel', endManualGesture, { passive: true });
  document.addEventListener('pointerdown', beginManualGesture, { passive: true });
  document.addEventListener('pointerup', endManualGesture, { passive: true });
  document.addEventListener('pointercancel', endManualGesture, { passive: true });
  document.addEventListener('wheel', event => {
    pauseForManualScroll();
    scheduleAutoScrollResume();
  }, { passive: true });
  window.addEventListener('scroll', scheduleAutoScrollResume, { passive: true });
  window.setReaderSpeed = value => {
    const now = performance.now();
    if (frame) {
      scrollStartY = window.scrollY;
      scrollStartTime = now;
    }
    speed = Math.max(0, Number(value) || 0);
    if (speed === 0) {
      cancelAnimationFrame(frame);
      frame = 0;
      manualScrollActive = false;
      manualGestureActive = false;
      window.clearTimeout(manualScrollTimer);
    }
    else if (!frame) {
      manualScrollActive = false;
      scrollStartY = window.scrollY;
      scrollStartTime = now;
      frame = requestAnimationFrame(tick);
    }
  };
})();
</script></body></html>
"""

private fun missingAsset() = WebResourceResponse(
    "application/octet-stream",
    null,
    ByteArrayInputStream(ByteArray(0)),
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun ReaderApp(
    open: (Uri, (ReaderDocument) -> Unit) -> Unit,
    diagnostics: ReaderDiagnostics,
    progressStore: ReadingProgressStore,
    settingsStore: ReaderSettingsStore,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val pageListState = rememberLazyListState()
    val targetPageWidthPx = with(density) { (configuration.screenWidthDp.dp - 32.dp).toPx().roundToInt().coerceAtLeast(480) }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var title by remember { mutableStateOf("O livro começa aqui") }
    var html by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("file:///android_asset/") }
    var assetRoot by remember { mutableStateOf<File?>(null) }
    var chapters by remember { mutableStateOf<List<BookChapter>>(emptyList()) }
    var pageSource by remember { mutableStateOf<ReaderPageSource?>(null) }
    val pageZooms = remember(pageSource) { mutableStateMapOf<Int, Float>() }
    val pagePanOffsets = remember(pageSource) { mutableStateMapOf<Int, Offset>() }
    val zoomApplied = pageZooms.values.any { it > 1.001f }
    var manualPageScrollActive by remember { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(0f) }
    var minSpeed by remember { mutableFloatStateOf(settingsStore.minSpeed) }
    var maxSpeed by remember { mutableFloatStateOf(settingsStore.maxSpeed) }
    var resumeProgress by remember { mutableFloatStateOf(0f) }
    var running by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var showReturnButton by remember { mutableStateOf(false) }
    var returnScrollY by remember { mutableFloatStateOf(0f) }
    var showAppMenu by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var currentProgressKey by remember { mutableStateOf<String?>(null) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val exportLogPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use(diagnostics::writeTo)
                    ?: error("Não foi possível criar o arquivo de log")
            }.onSuccess {
                scope.launch { snackbarHostState.showSnackbar("Log exportado com sucesso.") }
            }.onFailure { error ->
                diagnostics.log("LOG_EXPORT_ERROR ${error.stackTraceToString()}")
                scope.launch { snackbarHostState.showSnackbar("Não foi possível exportar o log.") }
            }
        }
    }
    fun displayDocument(uri: Uri, document: ReaderDocument) {
        if (document.error == null) progressStore.rememberBook(uri) else progressStore.clearLastBook()
            val key = progressStore.keyFor(uri)
            val savedProgress = progressStore.load(key)
            currentProgressKey = key
            resumeProgress = savedProgress
            diagnostics.selectBook(key, savedProgress)
            title = document.title
            html = document.html.orEmpty()
            baseUrl = document.baseUrl ?: "file:///android_asset/"
            assetRoot = document.assetRoot
            chapters = document.chapters
            pageSource = document.pageSource
            notice = document.error
            running = false
            showReturnButton = false
            returnScrollY = 0f
            speed = 0f
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) open(uri) { document -> displayDocument(uri, document) }
    }
    LaunchedEffect(Unit) {
        progressStore.lastBook()?.let { uri ->
            open(uri) { document -> displayDocument(uri, document) }
        }
    }
    DisposableEffect(pageSource) {
        val oldSource = pageSource
        onDispose {
            oldSource?.let { source -> scope.launch(Dispatchers.IO) { source.close() } }
        }
    }
    LaunchedEffect(running, speed, html, pageSource, webView) {
        if (html.isNotBlank()) {
            val pixelsPerSecond = if (running) 34f * speed else 0f
            webView?.evaluateJavascript("window.setReaderSpeed?.($pixelsPerSecond)", null)
        } else {
          var fractionalPixels = 0f
          var previousFrameNanos = System.nanoTime()
          while (running && speed > 0f && isActive && pageSource != null) {
            delay(16)
            val now = System.nanoTime()
            if (manualPageScrollActive || pageListState.isScrollInProgress) {
                fractionalPixels = 0f
                previousFrameNanos = now
                continue
            }
            fractionalPixels += 34f * speed * ((now - previousFrameNanos) / 1_000_000_000f)
            previousFrameNanos = now
            val wholePixels = fractionalPixels.toInt()
            if (wholePixels > 0 && pageSource != null) {
                var applied = false
                val scrollMutation = launch {
                    runCatching { pageListState.scrollBy(wholePixels.toFloat()) }
                        .onSuccess { applied = true }
                }
                scrollMutation.join()
                if (applied) fractionalPixels -= wholePixels
                else {
                    fractionalPixels = 0f
                    previousFrameNanos = System.nanoTime()
                }
            }
            if (pageSource != null && !pageListState.canScrollForward) running = false
          }
        }
    }
    LaunchedEffect(pageSource) {
        manualPageScrollActive = false
        var gestureId = 0
        pageListState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    gestureId++
                    manualPageScrollActive = true
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    val releasedGesture = gestureId
                    launch {
                        delay(80)
                        while (isActive && pageListState.isScrollInProgress) delay(32)
                        delay(80)
                        if (gestureId == releasedGesture) manualPageScrollActive = false
                    }
                }
            }
        }
    }
    LaunchedEffect(pageSource, currentProgressKey, resumeProgress) {
        val source = pageSource ?: return@LaunchedEffect
        if (source.pageCount > 0) {
            delay(100)
            var layoutWaits = 0
            while (isActive && pageListState.layoutInfo.totalItemsCount != source.pageCount && layoutWaits < 40) {
                delay(100)
                layoutWaits++
            }
            if (pageListState.layoutInfo.totalItemsCount != source.pageCount) return@LaunchedEffect
            pageListState.scrollToItem(0)
            if (resumeProgress > 0f) {
                val pageIndex = (source.pageCount * resumeProgress).toInt().coerceIn(0, source.pageCount - 1)
                pageListState.scrollToItem(pageIndex)
            }
            while (isActive) {
                delay(500)
                val key = currentProgressKey ?: continue
                val index = pageListState.firstVisibleItemIndex
                val visiblePage = pageListState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                val withinPage = if (visiblePage != null && visiblePage.size > 0) {
                    pageListState.firstVisibleItemScrollOffset.toFloat() / visiblePage.size
                } else 0f
                progressStore.save(key, ((index + withinPage) / source.pageCount).coerceIn(0f, 1f))
            }
        }
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Yellow, background = Ink, surface = Ink, onSurface = Paper)) {
      Box(Modifier.fillMaxSize()) {
      ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = false,
        scrimColor = Ink.copy(alpha = 0.72f),
        drawerContent = {
            ModalDrawerSheet(drawerContainerColor = Color(0xFF22221D), modifier = Modifier.width(320.dp)) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 16.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("ENTRELINHAS", color = Yellow, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp, modifier = Modifier.weight(1f))
                        Text("v${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(title, color = Paper, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("CAPÍTULOS", color = Muted, fontSize = 11.sp, letterSpacing = 1.5.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { scope.launch { drawerState.close() } }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("Fechar", color = Yellow)
                        }
                    }
                }
                HorizontalDivider(color = Color(0xFF393831))
                LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                    itemsIndexed(chapters) { _, chapter ->
                        NavigationDrawerItem(
                            label = { Text(chapter.title, color = Paper, fontSize = 14.sp) },
                            selected = false,
                            onClick = {
                                scope.launch {
                                    drawerState.close()
                                    val destination = JSONObject.quote("#${chapter.anchor}")
                                    webView?.evaluateJavascript("window.location.hash=$destination", null)
                                }
                            },
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            colors = NavigationDrawerItemDefaults.colors(unselectedContainerColor = Color.Transparent),
                        )
                    }
                }
            }
        },
      ) {
        Scaffold(containerColor = Ink, snackbarHost = { SnackbarHost(snackbarHostState) }, bottomBar = {
            Column(Modifier.fillMaxWidth().background(Color(0xFF22221D)).padding(horizontal = 22.dp, vertical = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(enabled = !zoomApplied, onClick = {
                        running = !running
                        if (running && speed == 0f) speed = minSpeed
                    }) {
                        Icon(if (running) Icons.Default.Pause else Icons.Default.PlayArrow, null, tint = Yellow)
                    }
                    Text(if (speed == 0f) "Rolagem automática desligada" else "Velocidade", color = Paper, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text(if (speed == 0f) "OFF" else "${speedLabel(speed)}×", color = Yellow, fontWeight = FontWeight.Bold)
                }
                val speedIntervals = ((maxSpeed - minSpeed) * 10).roundToInt().coerceAtLeast(0)
                val speedSliderValue = if (speed <= 0f) 0f else
                    (1 + ((speed.coerceIn(minSpeed, maxSpeed) - minSpeed) * 10).roundToInt()).toFloat()
                Slider(
                    value = speedSliderValue,
                    onValueChange = {
                        speed = if (it <= 0f) 0f else minSpeed + (it.roundToInt() - 1).coerceIn(0, speedIntervals) / 10f
                        running = speed > 0f && !zoomApplied
                    },
                    valueRange = 0f..(speedIntervals + 1).toFloat(),
                    steps = speedIntervals,
                    colors = SliderDefaults.colors(thumbColor = Yellow, activeTrackColor = Yellow, inactiveTrackColor = Color(0xFF48473E)),
                )
            }
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("ENTRELINHAS", color = Yellow, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text(title, color = Paper, fontSize = 13.sp, maxLines = 1)
                    }
                    Box {
                        IconButton(onClick = { showAppMenu = true }) {
                            Icon(Icons.Default.MoreVert, "Mais opções", tint = Paper)
                        }
                        DropdownMenu(expanded = showAppMenu, onDismissRequest = { showAppMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Abrir livro") },
                                leadingIcon = { Icon(Icons.Default.FolderOpen, null) },
                                onClick = {
                                    showAppMenu = false
                                    picker.launch(arrayOf("application/epub+zip", "application/pdf", "text/plain", "text/html", "*/*"))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Exportar log de diagnóstico") },
                                leadingIcon = { Icon(Icons.Default.FileDownload, null) },
                                onClick = {
                                    showAppMenu = false
                                    exportLogPicker.launch("reader-diagnostics.txt")
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Configurações") },
                                leadingIcon = { Icon(Icons.Default.Settings, null) },
                                onClick = {
                                    showAppMenu = false
                                    showSettingsDialog = true
                                },
                            )
                        }
                    }
                    IconButton(enabled = chapters.isNotEmpty(), onClick = { scope.launch { drawerState.open() } }) {
                        Icon(Icons.Default.Menu, "Capítulos", tint = if (chapters.isNotEmpty()) Paper else Muted)
                    }
                }
                if (showReturnButton) {
                    Row(
                        Modifier.fillMaxWidth().background(Color(0xFF22221D)).padding(horizontal = 14.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = {
                            showReturnButton = false
                            webView?.evaluateJavascript("window.scrollTo({top:${returnScrollY.toInt()},behavior:'smooth'})", null)
                        }) {
                            Icon(Icons.Default.ArrowBack, null, tint = Yellow)
                            Spacer(Modifier.width(8.dp))
                            Text("Voltar ao ponto anterior", color = Yellow)
                        }
                    }
                }
                HorizontalDivider(color = Color(0xFF393831))
                if (html.isBlank() && pageSource == null) {
                    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center) {
                        Text("LEITURA SEM PRESSA", color = Yellow, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.8.sp)
                        Spacer(Modifier.height(18.dp))
                        Text("Seu próximo\nlivro, em fluxo.", color = Paper, fontSize = 38.sp, lineHeight = 44.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(14.dp))
                        Text("Importe um EPUB ou PDF para ler em fluxo contínuo. Ajuste a rolagem automática no seu ritmo.", color = Muted, fontSize = 15.sp, lineHeight = 23.sp)
                        Spacer(Modifier.height(28.dp))
                        Button(onClick = { picker.launch(arrayOf("application/epub+zip", "application/pdf", "text/plain", "text/html", "*/*")) }, colors = ButtonDefaults.buttonColors(containerColor = Yellow, contentColor = Ink)) {
                            Icon(Icons.Default.MenuBook, null); Spacer(Modifier.width(8.dp)); Text("Abrir um livro", fontWeight = FontWeight.Bold)
                        }
                        notice?.let { Spacer(Modifier.height(14.dp)); Text(it, color = Yellow, fontSize = 13.sp) }
                        Spacer(Modifier.height(38.dp))
                        Text("EPUB  ·  PDF  ·  CBR  ·  CBZ  ·  TXT  ·  HTML", color = Muted, fontSize = 11.sp, letterSpacing = 1.5.sp)
                    }
                } else if (pageSource != null) {
                    val source = requireNotNull(pageSource)
                    LazyColumn(state = pageListState, contentPadding = PaddingValues(bottom = 12.dp)) {
                        items(count = source.pageCount, key = { it }) { index ->
                            var pageFailed by remember(source, index) { mutableStateOf(false) }
                            val pageAspectRatio = remember(source, index) { source.aspectRatio(index) }
                            val zoomablePage = source is PdfPageSource || source is ImagePageSource
                            val bitmap by produceState<Bitmap?>(null, source, index, targetPageWidthPx) {
                                val result = runCatching {
                                    withContext(Dispatchers.IO) { source.renderPage(index, targetPageWidthPx) }
                                }
                                value = result.getOrNull()
                                pageFailed = result.isFailure
                                result.exceptionOrNull()?.let { diagnostics.log("PAGE_RENDER_ERROR index=$index ${it.message}") }
                            }
                            if (bitmap != null) {
                                if (zoomablePage && pageAspectRatio != null && pageAspectRatio > 0f) {
                                    val ratio = pageAspectRatio
                                    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                                        val pageWidth = maxWidth
                                        val zoom = pageZooms[index] ?: 1f
                                        val pan = pagePanOffsets[index] ?: Offset.Zero
                                        val pageWidthPx = with(density) { pageWidth.toPx() }
                                        val pageHeight = pageWidth / ratio
                                        Box(
                                            Modifier.fillMaxWidth().height(pageHeight * zoom)
                                                .clipToBounds()
                                                .pointerInput(index, pageWidthPx, ratio) {
                                                    awaitEachGesture {
                                                        awaitFirstDown(requireUnconsumed = false)
                                                        do {
                                                            val event = awaitPointerEvent()
                                                            val points = event.changes.filter { it.pressed }
                                                            val currentZoom = pageZooms[index] ?: 1f
                                                            if (points.size >= 2 || (points.size == 1 && currentZoom > 1f)) {
                                                                val currentCentroid = points.fold(Offset.Zero) { total, change -> total + change.position } / points.size.toFloat()
                                                                val previousCentroid = points.fold(Offset.Zero) { total, change -> total + change.previousPosition } / points.size.toFloat()
                                                                val centroidDelta = currentCentroid - previousCentroid
                                                                val currentSpan = points.map { (it.position - currentCentroid).getDistance() }.average().toFloat()
                                                                val previousSpan = points.map { (it.previousPosition - previousCentroid).getDistance() }.average().toFloat()
                                                                val zoomChange = if (points.size >= 2 && previousSpan > 0f) currentSpan / previousSpan else 1f
                                                                val nextZoom = (currentZoom * zoomChange).coerceIn(1f, 5f)
                                                                if (nextZoom <= 1.001f) {
                                                                    pageZooms.remove(index)
                                                                    pagePanOffsets.remove(index)
                                                                } else {
                                                                    val oldPan = pagePanOffsets[index] ?: Offset.Zero
                                                                    // Horizontal content is centered in the viewport; vertical content starts at its top edge.
                                                                    // Using the pinch centroid keeps the exact point under the fingers in place as it scales.
                                                                    val focalPoint = Offset(currentCentroid.x - pageWidthPx / 2f, currentCentroid.y)
                                                                    val scaleChange = nextZoom / currentZoom
                                                                    val newPan = Offset(
                                                                        focalPoint.x * (1f - scaleChange) + oldPan.x * scaleChange + centroidDelta.x * scaleChange,
                                                                        focalPoint.y * (1f - scaleChange) + oldPan.y * scaleChange + centroidDelta.y * scaleChange,
                                                                    )
                                                                    val maxX = pageWidthPx * (nextZoom - 1f) / 2f
                                                                    val maxY = (pageWidthPx / ratio) * (nextZoom - 1f)
                                                                    pageZooms[index] = nextZoom
                                                                    pagePanOffsets[index] = Offset(
                                                                        newPan.x.coerceIn(-maxX, maxX),
                                                                        newPan.y.coerceIn(-maxY, maxY),
                                                                    )
                                                                    running = false
                                                                }
                                                                points.forEach { it.consume() }
                                                            }
                                                        } while (event.changes.any { it.pressed })
                                                    }
                                                },
                                        ) {
                                            Image(
                                                bitmap!!.asImageBitmap(),
                                                "Página ${index + 1}",
                                                Modifier.requiredSize(pageWidth * zoom, pageHeight * zoom)
                                                    .align(Alignment.Center)
                                                    .graphicsLayer { translationX = pan.x; translationY = pan.y },
                                                contentScale = ContentScale.FillBounds,
                                            )
                                        }
                                    }
                                } else {
                                    Image(
                                        bitmap!!.asImageBitmap(),
                                        "Página ${index + 1}",
                                        Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                        contentScale = ContentScale.FillWidth,
                                    )
                                }
                            } else {
                                val placeholder = if (pageAspectRatio != null && pageAspectRatio > 0f) {
                                    Modifier.fillMaxWidth().aspectRatio(pageAspectRatio).padding(vertical = 5.dp)
                                } else Modifier.fillMaxWidth().height(260.dp)
                                Box(placeholder, contentAlignment = Alignment.Center) {
                                    if (pageFailed) Text("Não foi possível carregar a página ${index + 1}.", color = Muted)
                                    else CircularProgressIndicator(color = Yellow)
                                }
                            }
                        }
                    }
                } else {
                    val readerClient = remember(assetRoot) {
                        object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val target = request.url
                                if (target.scheme in setOf("http", "https", "mailto") && target.host != "epub.local") {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, target)) }
                                    return true
                                }
                                return false
                            }

                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                if (request.url.host != "epub.local") {
                                    if (request.url.scheme == "http" || request.url.scheme == "https") {
                                        diagnostics.log("BLOCKED_REMOTE_RESOURCE url=${request.url}")
                                    }
                                    return if (request.url.scheme == "http" || request.url.scheme == "https") missingAsset()
                                    else super.shouldInterceptRequest(view, request)
                                }
                                val root = assetRoot ?: run {
                                    diagnostics.log("ASSET_MISSING_ROOT url=${request.url}")
                                    return missingAsset()
                                }
                                return runCatching {
                                    val relative = Uri.decode(request.url.encodedPath.orEmpty()).removePrefix("/epub/")
                                    val rootPath = root.canonicalPath + File.separator
                                    val file = File(root, relative).canonicalFile
                                    if (!file.path.startsWith(rootPath) || !file.isFile) {
                                        diagnostics.log("ASSET_NOT_FOUND url=${request.url} relative=$relative safe=${file.path.startsWith(rootPath)} exists=${file.isFile}")
                                        return@runCatching missingAsset()
                                    }
                                    val extension = file.extension.lowercase()
                                    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                                        ?: when (extension) {
                                            "xhtml" -> "application/xhtml+xml"
                                            "opf" -> "application/oebps-package+xml"
                                            "ncx" -> "application/x-dtbncx+xml"
                                            else -> "application/octet-stream"
                                        }
                                    val encoding = if (type.startsWith("text/") || type.contains("xml") || type.contains("javascript")) "UTF-8" else null
                                    diagnostics.log("ASSET_OK url=${request.url} type=$type bytes=${file.length()}")
                                    WebResourceResponse(type, encoding, file.inputStream())
                                }.getOrElse { error ->
                                    diagnostics.log("ASSET_ERROR url=${request.url} error=${error.stackTraceToString()}")
                                    missingAsset()
                                }
                            }

                            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                diagnostics.log("WEBVIEW_ERROR mainFrame=${request.isForMainFrame} url=${request.url} code=${error.errorCode} description=${error.description}")
                            }

                            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                diagnostics.log("WEBVIEW_HTTP_ERROR mainFrame=${request.isForMainFrame} url=${request.url} status=${response.statusCode} reason=${response.reasonPhrase}")
                            }

                            override fun onPageFinished(view: WebView, url: String?) {
                                diagnostics.takePendingRestore()?.let { progress ->
                                    view.evaluateJavascript("window.restoreReaderPosition?.(${progress.toDouble()})", null)
                                }
                            }

                        }
                    }
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            WebView(context).apply {
                                setBackgroundColor(AndroidColor.rgb(23, 23, 19))
                                overScrollMode = android.view.View.OVER_SCROLL_NEVER
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.javaScriptEnabled = true
                                settings.loadsImagesAutomatically = true
                                webViewClient = readerClient
                                addJavascriptInterface(diagnostics, "ReaderDiagnostics")
                                addJavascriptInterface(ReaderNavigationBridge { position ->
                                    returnScrollY = position
                                    showReturnButton = true
                                }, "ReaderNavigation")
                                webView = this
                            }
                        },
                        update = { view ->
                            view.webViewClient = readerClient
                            val marker = "${html.hashCode()}|$baseUrl|${assetRoot?.absolutePath}"
                            if (view.tag != marker) {
                                view.tag = marker
                                view.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
                            }
                        },
                    )
                }
            }
        }
      }
        if (drawerState.isOpen) {
            Box(
                Modifier.fillMaxSize().padding(start = 320.dp).clickable {
                    scope.launch { drawerState.close() }
                },
            )
        }
      }
      if (showSettingsDialog) {
          AlertDialog(
              onDismissRequest = { showSettingsDialog = false },
              title = { Text("Configurações") },
              text = {
                  Column {
                      Text("Velocidade mínima: ${speedLabel(minSpeed)}×", color = Paper)
                      Slider(
                          value = minSpeed,
                          enabled = maxSpeed > 0.1f,
                          onValueChange = { value ->
                              minSpeed = value.coerceIn(0.1f, maxSpeed)
                              settingsStore.saveRange(minSpeed, maxSpeed)
                              if (speed > 0f && speed < minSpeed) speed = minSpeed
                          },
                          valueRange = 0.1f..maxSpeed,
                          steps = speedSliderSteps(0.1f, maxSpeed),
                      )
                      Spacer(Modifier.height(8.dp))
                      Text("Velocidade máxima: ${speedLabel(maxSpeed)}×", color = Paper)
                      Slider(
                          value = maxSpeed,
                          enabled = minSpeed < 7f,
                          onValueChange = { value ->
                              maxSpeed = value.coerceIn(minSpeed, 7f)
                              settingsStore.saveRange(minSpeed, maxSpeed)
                              if (speed > maxSpeed) speed = maxSpeed
                          },
                          valueRange = minSpeed..7f,
                          steps = speedSliderSteps(minSpeed, 7f),
                      )
                      Text("Ajuste em incrementos de 0,1×.", color = Muted, fontSize = 12.sp)
                  }
              },
              confirmButton = {
                  TextButton(onClick = { showSettingsDialog = false }) { Text("Fechar", color = Yellow) }
              },
              dismissButton = {
                  TextButton(onClick = {
                      settingsStore.reset()
                      minSpeed = 0.1f
                      maxSpeed = 2.5f
                      if (speed > maxSpeed) speed = maxSpeed
                  }) { Text("Restaurar padrões", color = Yellow) }
              },
              containerColor = Color(0xFF22221D),
              titleContentColor = Paper,
              textContentColor = Paper,
          )
      }
    }
}

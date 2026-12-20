package app.commandcenter.docs

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import app.commandcenter.core.Db
import app.commandcenter.core.Net
import app.commandcenter.core.Prefs
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.zip.ZipInputStream

data class Hit(val title: String, val url: String, val snippet: String)
data class ScanResult(val seen: Int, val indexed: Int, val byCategory: Map<String, Int>)

object Docs {
    private val TEXT_EXT = setOf("txt", "md", "csv", "json", "log", "xml", "html", "htm", "kt", "java", "py", "js", "c", "cpp", "php", "css", "sql")
    private var pdfInit = false

    fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun category(name: String): String = when (ext(name)) {
        "pdf", "doc", "docx", "txt", "md", "rtf", "odt", "epub", "ppt", "pptx", "xls", "xlsx", "csv" -> "Documents"
        "jpg", "jpeg", "png", "webp", "heic", "gif", "bmp" -> "Images"
        "mp3", "m4a", "wav", "ogg", "aac", "flac" -> "Audio"
        "mp4", "mkv", "3gp", "webm", "avi", "mov" -> "Video"
        "zip", "rar", "7z", "tar", "gz" -> "Archives"
        "apk" -> "Apps"
        "kt", "java", "py", "js", "c", "cpp", "php", "css", "sql", "html", "json", "xml" -> "Code"
        else -> "Other"
    }
    fun canExtract(name: String) = ext(name) in TEXT_EXT || ext(name) == "pdf" || ext(name) == "docx"

    /** Best-effort plain-text extraction. Large PDFs are capped at 150 pages to protect RAM on a 4 GB phone. */
    suspend fun extractText(ctx: Context, uri: Uri, name: String): String = withContext(Dispatchers.IO) {
        val e = ext(name)
        ctx.contentResolver.openInputStream(uri)!!.use { ins ->
            when {
                e == "pdf" -> {
                    if (!pdfInit) { PDFBoxResourceLoader.init(ctx.applicationContext); pdfInit = true }
                    PDDocument.load(ins).use { d -> PDFTextStripper().apply { endPage = minOf(150, d.numberOfPages) }.getText(d) }
                }
                e == "docx" -> {
                    var xml = ""
                    ZipInputStream(ins).use { z ->
                        var entry = z.nextEntry
                        while (entry != null) { if (entry.name == "word/document.xml") { xml = z.readBytes().toString(Charsets.UTF_8); break }; entry = z.nextEntry }
                    }
                    unescape(xml.replace("</w:p>", "\n").replace(Regex("<[^>]+>"), ""))
                }
                e == "html" || e == "htm" -> htmlToText(ins.readBytes().toString(Charsets.UTF_8))
                else -> ins.readBytes().take(2_000_000).toByteArray().toString(Charsets.UTF_8)
            }
        }
    }

    fun unescape(s: String) = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&nbsp;", " ")
    fun htmlToText(html: String): String = unescape(html.replace(Regex("(?is)<(script|style|noscript|svg|nav|footer|header)[^>]*>.*?</\\1>"), " ")
        .replace(Regex("(?i)</(p|div|li|h[1-6]|br|tr)>"), "\n").replace(Regex("<[^>]+>"), " ")).replace(Regex("[ \\t]+"), " ").replace(Regex("\\n\\s*\\n+"), "\n").trim()

    fun chunk(text: String, size: Int = 800): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder()
        for (para in text.split(Regex("\\n+"))) {
            var p = para.trim(); if (p.isEmpty()) continue
            while (p.length > size) { if (sb.isNotEmpty()) { out.add(sb.toString()); sb.clear() }; out.add(p.take(size)); p = p.drop(size) }
            if (sb.length + p.length > size) { out.add(sb.toString()); sb.clear() }
            sb.append(p).append('\n')
        }
        if (sb.isNotBlank()) out.add(sb.toString())
        return out
    }

    suspend fun ingest(ctx: Context, uri: Uri, name: String): Long {
        val text = if (canExtract(name)) try { extractText(ctx, uri, name) } catch (e: Throwable) { "" } else ""
        return withContext(Dispatchers.IO) { Db.addDoc(name, uri.toString(), category(name), chunk(text)) }
    }

    fun addFolder(uri: Uri) { val cur = Prefs.folders.lines().filter { it.isNotBlank() }; if (uri.toString() !in cur) Prefs.folders = (cur + uri.toString()).joinToString("\n") }
    fun folders(): List<Uri> = Prefs.folders.lines().filter { it.isNotBlank() }.map { Uri.parse(it) }
    fun removeFolder(uri: Uri) { Prefs.folders = folders().filter { it != uri }.joinToString("\n") }

    /** Walks a user-selected folder (Storage Access Framework — no broad storage permission needed) and indexes it. */
    suspend fun scan(ctx: Context, tree: Uri, onProgress: (String) -> Unit = {}): ScanResult = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(ctx, tree) ?: return@withContext ScanResult(0, 0, emptyMap())
        var seen = 0; var indexed = 0; val cats = HashMap<String, Int>()
        suspend fun walk(d: DocumentFile, depth: Int) {
            if (depth > 4 || seen >= 600) return
            for (f in d.listFiles()) {
                if (seen >= 600) return
                if (f.isDirectory) { walk(f, depth + 1); continue }
                val name = f.name ?: continue
                seen++; cats[category(name)] = (cats[category(name)] ?: 0) + 1
                if (!Db.hasDoc(f.uri.toString())) {
                    if (f.length() < 25_000_000 || !canExtract(name)) { onProgress(name); ingest(ctx, f.uri, name); indexed++ }
                }
            }
        }
        walk(root, 0)
        ScanResult(seen, indexed, cats)
    }

    /** Moves loose files in the top level of a chosen folder into Documents/Images/… sub-folders. Returns (moved, failed). */
    suspend fun organize(ctx: Context, tree: Uri): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(ctx, tree) ?: return@withContext 0 to 0
        var moved = 0; var failed = 0
        for (f in root.listFiles()) {
            if (f.isDirectory) continue
            val cat = category(f.name ?: continue)
            val dest = root.findFile(cat)?.takeIf { it.isDirectory } ?: root.createDirectory(cat)
            if (dest == null) { failed++; continue }
            try {
                val r = DocumentsContract.moveDocument(ctx.contentResolver, f.uri, root.uri, dest.uri)
                if (r != null) moved++ else failed++
            } catch (e: Exception) { failed++ }
        }
        moved to failed
    }

    fun previewOrganize(ctx: Context, tree: Uri): Map<String, Int> {
        val root = DocumentFile.fromTreeUri(ctx, tree) ?: return emptyMap()
        return root.listFiles().filter { it.isFile }.groupingBy { category(it.name ?: "") }.eachCount()
    }
}

object Research {
    private fun get(url: String, post: String? = null): Pair<String, Map<String, List<String>>> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 12000; c.readTimeout = 15000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 8.0) AICommandCenter/1.0")
            if (post != null) { c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded"); c.outputStream.use { it.write(post.toByteArray()) } }
            if (c.responseCode >= 400) throw java.io.IOException("HTTP ${c.responseCode}")
            val body = c.inputStream.readNBytesCompat(1_500_000).toString(Charsets.UTF_8)
            return body to c.headerFields.filterKeys { it != null }
        } finally { c.disconnect() }
    }
    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(16 * 1024); var total = 0
        while (total < max) { val n = read(buf); if (n < 0) break; out.write(buf, 0, n); total += n }
        return out.toByteArray()
    }

    /** DuckDuckGo HTML results (no API key). Falls back to Wikipedia if the markup changes or the request is blocked. */
    fun search(q: String): List<Hit> {
        val hits = ArrayList<Hit>()
        try {
            val (html, _) = get("https://html.duckduckgo.com/html/", "q=" + java.net.URLEncoder.encode(q, "UTF-8"))
            val links = Regex("class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).toList()
            val snippets = Regex("class=\"result__snippet\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).toList()
            links.forEachIndexed { i, m ->
                var url = Docs.unescape(m.groupValues[1])
                if (url.contains("uddg=")) url = URLDecoder.decode(url.substringAfter("uddg=").substringBefore("&"), "UTF-8")
                if (url.startsWith("//")) url = "https:$url"
                if (url.startsWith("http")) hits.add(Hit(Docs.htmlToText(m.groupValues[2]), url, Docs.htmlToText(snippets.getOrNull(i)?.groupValues?.get(1) ?: "")))
            }
        } catch (e: Exception) { /* fall through */ }
        if (hits.isEmpty()) try {
            val (json, _) = get("https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=5&srsearch=" + java.net.URLEncoder.encode(q, "UTF-8"))
            val arr = org.json.JSONObject(json).getJSONObject("query").getJSONArray("search")
            for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); val t = o.getString("title")
                hits.add(Hit(t, "https://en.wikipedia.org/wiki/" + t.replace(' ', '_'), Docs.htmlToText(o.optString("snippet")))) }
        } catch (e: Exception) { }
        return hits.take(6)
    }

    data class Page(val text: String, val lastModified: String)
    fun fetch(url: String): Page {
        val (body, headers) = get(url)
        val lm = headers.entries.firstOrNull { it.key.equals("Last-Modified", true) }?.value?.firstOrNull() ?: ""
        return Page(Docs.htmlToText(body), lm)
    }
}

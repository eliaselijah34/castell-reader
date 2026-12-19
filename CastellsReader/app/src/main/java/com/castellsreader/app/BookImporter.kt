package com.castellsreader.app

import android.text.Html
import android.util.Xml
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream
import org.xmlpull.v1.XmlPullParser

data class ParsedChapter(val title: String, val text: String)
data class ParsedBook(val title: String, val chapters: List<ParsedChapter>)

/** Utilidades de texto compartidas por el importador y el traductor. */
object TextProcessing {
    /** Tamaño máximo de un capítulo guardado (en caracteres). Los más largos se parten en partes. */
    const val MAX_PART = 30_000

    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            if (b0 == 0xFE && b1 == 0xFF) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        var start = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) start = 3
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
        } catch (e: CharacterCodingException) {
            String(bytes, Charset.forName("windows-1252"))
        }
    }

    private val BLANK_LINE = Regex("\n[ \t]*\n+")
    private val INNER_NL = Regex("[ \t]*\n[ \t]*")
    private val MULTI_SPACE = Regex("[ \t]{2,}")

    private fun collapse(s: String) = s.replace(INNER_NL, " ").replace(MULTI_SPACE, " ").trim()

    /**
     * Devuelve los párrafos del texto. Si el TXT está "duro-envuelto" (líneas cortas con párrafos
     * separados por líneas en blanco, típico de Project Gutenberg) se reúnen las líneas de cada párrafo.
     * Si no, cada línea no vacía es un párrafo.
     */
    fun paragraphs(raw: String, autoUnwrap: Boolean = true): List<String> {
        val t = raw.replace("\r\n", "\n").replace('\r', '\n').replace('\u00A0', ' ')
        val blocks = t.split(BLANK_LINE).map { it.trim('\n', ' ', '\t') }.filter { it.isNotBlank() }
        val multi = blocks.count { it.contains('\n') }
        val unwrap = autoUnwrap && blocks.size >= 5 && multi * 3 >= blocks.size
        return if (unwrap) {
            blocks.map { collapse(it) }.filter { it.isNotBlank() }
        } else {
            blocks.flatMap { it.split('\n') }.map { collapse(it) }.filter { it.isNotBlank() }
        }
    }

    private const val NUM_WORDS =
        "one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|" +
            "first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|primero|primera|segundo|segunda|tercero|tercera|cuarto|cuarta|quinto|quinta|" +
            "uno|dos|tres|cuatro|cinco|seis|siete|ocho|nueve|diez|once|doce|trece|catorce|quince|veinte"

    private val HEADING = Regex(
        "^(?:" +
            "(?:chapter|cap[ií]tulo|cap\\.|part|parte|book|libro)\\s+(?:\\d+|(?-i:[IVXLCDM]+)|$NUM_WORDS)\\b" +
            "(?:\\s*$|\\s*[.:\\-–—]\\s*.*|\\s+(?-i:[A-ZÁÉÍÓÚÑ\"“'¿¡]).*)" +
            "|(?:prologue|pr[oó]logo|epilogue|ep[ií]logo|preface|prefacio|introduction|introducci[oó]n)\\s*[.:]?" +
            ")$",
        RegexOption.IGNORE_CASE
    )

    fun isHeading(p: String) = p.length <= 80 && HEADING.matches(p)

    private val SENTENCE_END = Regex("""[.!?…]+["”’')\]]*(\s+)""")

    /** Parte un texto largo en trozos de como máximo [max] caracteres, cortando en frases (o en espacios). */
    fun packSentences(text: String, max: Int): List<String> {
        if (text.length <= max) return listOf(text)
        val sentences = ArrayList<String>()
        var last = 0
        for (m in SENTENCE_END.findAll(text)) {
            val ws = m.groups[1] ?: continue
            sentences.add(text.substring(last, ws.range.first))
            last = ws.range.last + 1
        }
        if (last < text.length) sentences.add(text.substring(last))

        val out = ArrayList<String>()
        val cur = StringBuilder()
        fun flush() {
            if (cur.isNotEmpty()) {
                out.add(cur.toString())
                cur.setLength(0)
            }
        }
        for (s in sentences) {
            if (s.length > max) {
                flush()
                var rest = s
                while (rest.length > max) {
                    val cut = rest.lastIndexOf(' ', max).let { if (it > max / 2) it else max }
                    out.add(rest.substring(0, cut).trim())
                    rest = rest.substring(cut).trimStart()
                }
                if (rest.isNotEmpty()) cur.append(rest)
            } else {
                if (cur.isNotEmpty() && cur.length + 1 + s.length > max) flush()
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(s)
            }
        }
        flush()
        return out.filter { it.isNotBlank() }
    }

    /** Agrupa párrafos en partes de como máximo [MAX_PART] caracteres. */
    private fun groupParagraphs(paragraphs: List<String>): List<String> {
        val expanded = paragraphs.flatMap { packSentences(it, MAX_PART) }
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        for (p in expanded) {
            if (cur.isNotEmpty() && cur.length + 2 + p.length > MAX_PART) {
                parts.add(cur.toString())
                cur.setLength(0)
            }
            if (cur.isNotEmpty()) cur.append("\n\n")
            cur.append(p)
        }
        if (cur.isNotEmpty()) parts.add(cur.toString())
        return parts
    }

    /** Convierte un capítulo en una o varias partes para no superar [MAX_PART]. */
    fun chapterParts(title: String, paragraphs: List<String>): List<ParsedChapter> {
        val parts = groupParagraphs(paragraphs)
        return when {
            parts.isEmpty() -> emptyList()
            parts.size == 1 -> listOf(ParsedChapter(title, parts[0]))
            else -> parts.mapIndexed { i, t -> ParsedChapter("$title (${i + 1}/${parts.size})", t) }
        }
    }

    fun buildChapters(paragraphs: List<String>): List<ParsedChapter> {
        val heads = paragraphs.indices.filter { isHeading(paragraphs[it]) }
        val result = ArrayList<ParsedChapter>()
        if (heads.size >= 2) {
            val preface = paragraphs.subList(0, heads[0])
            if (preface.sumOf { it.length } >= 300) result += chapterParts("Inicio", preface)
            for ((k, h) in heads.withIndex()) {
                val end = if (k + 1 < heads.size) heads[k + 1] else paragraphs.size
                val body = paragraphs.subList(h + 1, end)
                if (body.isEmpty()) continue
                result += chapterParts(paragraphs[h].take(90), body)
            }
        }
        if (result.isEmpty()) {
            // Sin encabezados fiables: partes de tamaño fijo.
            val parts = groupParagraphs(paragraphs)
            parts.forEachIndexed { i, t ->
                result += ParsedChapter(if (parts.size == 1) "Texto completo" else "Parte ${i + 1}", t)
            }
        }
        return result
    }
}

object BookImporter {
    fun isZip(bytes: ByteArray) = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()

    fun parse(bytes: ByteArray, displayName: String): ParsedBook {
        val base = displayName.substringBeforeLast('.', displayName).ifBlank { "Libro sin título" }
        return if (isZip(bytes)) EpubReader.read(bytes, base) else parseText(bytes, base)
    }

    private val GUT_START = Regex("\\*\\*\\*\\s*START OF (?:THE|THIS) PROJECT GUTENBERG[^\\n]*\\n", RegexOption.IGNORE_CASE)
    private val GUT_END = Regex("\\*\\*\\*\\s*END OF (?:THE|THIS) PROJECT GUTENBERG", RegexOption.IGNORE_CASE)

    /** Quita la cabecera y la licencia de Project Gutenberg, que no forman parte del libro. */
    private fun stripGutenberg(text: String): String {
        var t = text
        GUT_START.find(t)?.let { t = t.substring(it.range.last + 1) }
        GUT_END.find(t)?.let { t = t.substring(0, it.range.first) }
        return t
    }

    private fun parseText(bytes: ByteArray, title: String): ParsedBook {
        val paragraphs = TextProcessing.paragraphs(stripGutenberg(TextProcessing.decode(bytes)))
        if (paragraphs.isEmpty()) throw IllegalArgumentException("El archivo no contiene texto.")
        return ParsedBook(title, TextProcessing.buildChapters(paragraphs))
    }
}

object EpubReader {
    private const val MAX_TOTAL = 150L * 1024 * 1024

    private fun parser(data: ByteArray): XmlPullParser =
        Xml.newPullParser().apply { setInput(ByteArrayInputStream(data), null) }

    private fun normalizePath(path: String): String {
        val stack = ArrayList<String>()
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                else -> stack.add(seg)
            }
        }
        return stack.joinToString("/")
    }

    fun read(bytes: ByteArray, fallbackTitle: String): ParsedBook {
        val files = HashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    val lower = e.name.lowercase()
                    if (lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm") ||
                        lower.endsWith(".opf") || lower.endsWith(".xml")
                    ) {
                        val data = zis.readBytes()
                        total += data.size
                        if (total > MAX_TOTAL) throw IllegalArgumentException("EPUB demasiado grande.")
                        files[normalizePath(e.name)] = data
                    }
                }
                e = zis.nextEntry
            }
        }

        val container = files["META-INF/container.xml"]
            ?: throw IllegalArgumentException("EPUB no válido (falta container.xml).")
        var opfPath: String? = null
        parser(container).let { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name.substringAfter(':') == "rootfile") {
                    opfPath = p.getAttributeValue(null, "full-path")
                    break
                }
            }
        }
        val opf = opfPath?.let { files[normalizePath(it)] }
            ?: throw IllegalArgumentException("EPUB no válido (falta el archivo OPF).")
        val opfDir = normalizePath(opfPath!!).substringBeforeLast('/', "")

        var title: String? = null
        class Item(val href: String, val props: String)
        val manifest = HashMap<String, Item>()
        val spine = ArrayList<String>()
        parser(opf).let { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType != XmlPullParser.START_TAG) continue
                when (p.name.substringAfter(':')) {
                    "title" -> if (title == null) title = p.nextText().trim().ifBlank { null }
                    "item" -> {
                        val id = p.getAttributeValue(null, "id")
                        val href = p.getAttributeValue(null, "href")
                        if (id != null && href != null) manifest[id] = Item(href, p.getAttributeValue(null, "properties") ?: "")
                    }
                    "itemref" -> p.getAttributeValue(null, "idref")?.let { spine.add(it) }
                }
            }
        }

        val chapters = ArrayList<ParsedChapter>()
        var section = 0
        for (idref in spine) {
            val item = manifest[idref] ?: continue
            if (item.props.contains("nav")) continue
            val decoded = android.net.Uri.decode(item.href.substringBefore('#'))
            val full = normalizePath(if (opfDir.isEmpty()) decoded else "$opfDir/$decoded")
            val data = files[full] ?: files.entries.firstOrNull { it.key.equals(full, ignoreCase = true) }?.value ?: continue
            val html = String(data, Charsets.UTF_8)
            val (heading, text) = htmlToText(html)
            val paragraphs = TextProcessing.paragraphs(text, autoUnwrap = false).toMutableList()
            if (paragraphs.sumOf { it.length } < 40) continue
            section++
            val chTitle = (heading ?: paragraphs.firstOrNull()?.takeIf { it.length <= 60 } ?: "Sección $section").take(90)
            if (heading != null) {
                // El <h1> puede traer saltos (<br>): se quitan del cuerpo las líneas que forman el encabezado.
                val target = heading.filter { !it.isWhitespace() }
                var acc = ""
                var removed = 0
                while (paragraphs.isNotEmpty() && removed < 3) {
                    val next = acc + paragraphs[0].filter { !it.isWhitespace() }
                    if (next.isNotEmpty() && target.startsWith(next)) {
                        acc = next
                        paragraphs.removeAt(0)
                        removed++
                        if (acc.length == target.length) break
                    } else break
                }
            } else if (paragraphs.isNotEmpty() && paragraphs[0] == chTitle) paragraphs.removeAt(0)
            if (paragraphs.isEmpty()) continue
            chapters += TextProcessing.chapterParts(chTitle, paragraphs)
        }
        if (chapters.isEmpty()) throw IllegalArgumentException("No se pudo extraer texto del EPUB (¿tiene DRM?).")
        return ParsedBook(title ?: fallbackTitle, chapters)
    }

    private val HEAD = Regex("(?is)<head.*?</head>")
    private val SCRIPT_STYLE = Regex("(?is)<(script|style)[^>]*>.*?</\\1>")
    private val H123 = Regex("(?is)<h[1-3][^>]*>(.*?)</h[1-3]>")
    private val TAGS = Regex("(?s)<[^>]+>")

    /** Devuelve (encabezado, texto plano con párrafos separados por líneas en blanco). */
    private fun htmlToText(html: String): Pair<String?, String> {
        val cleaned = html.replace(HEAD, "").replace(SCRIPT_STYLE, "")
        val heading = H123.find(cleaned)?.groupValues?.get(1)?.let { plain(it) }?.takeIf { it.isNotBlank() }
        val text = try {
            Html.fromHtml(cleaned, Html.FROM_HTML_MODE_LEGACY).toString()
        } catch (e: Exception) {
            cleaned.replace(Regex("(?i)</(p|div|h\\d|li)>|<br\\s*/?>"), "\n\n").replace(TAGS, "")
        }
        return heading to text.replace('\uFFFC', ' ')
    }

    private fun plain(fragment: String): String = try {
        Html.fromHtml(fragment, Html.FROM_HTML_MODE_LEGACY).toString().replace('\uFFFC', ' ').replace(Regex("\\s+"), " ").trim()
    } catch (e: Exception) {
        fragment.replace(TAGS, "").trim()
    }
}

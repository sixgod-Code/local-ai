package com.sixgod.localai.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

data class ExtractedAttachment(
    val displayName: String,
    val extractedText: String? = null,
    val renderedBitmap: Bitmap? = null,
    val renderedJpegBytes: ByteArray? = null,
    val error: String? = null
)

/**
 * Zero-dependency document extractor for TXT / Logs / Code / Markdown / JSON / YAML / PDF.
 * For text PDFs, extracts FlateDecode & plain text streams cleanly; for scanned image-only PDFs,
 * renders Page 1 via Android PdfRenderer so Vision models can read it directly!
 */
object AttachmentExtractor {

    private const val MAX_TEXT_CHARS = 36_000
    private const val MAX_FILE_BYTES = 12 * 1024 * 1024

    fun resolveDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "document.txt" } ?: "document.txt"
    }

    fun extract(context: Context, uri: Uri): ExtractedAttachment {
        val name = resolveDisplayName(context, uri)
        val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
        val isPdf = mime.contains("pdf") || name.lowercase().endsWith(".pdf")

        return try {
            val rawBytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0
                while (true) {
                    val r = stream.read(buf)
                    if (r <= 0) break
                    total += r
                    if (total > MAX_FILE_BYTES) {
                        return ExtractedAttachment(name, error = "文件超过 12 MB 上限")
                    }
                    out.write(buf, 0, r)
                }
                out.toByteArray()
            } ?: return ExtractedAttachment(name, error = "无法读取文件内容")

            if (isPdf) {
                val pdfText = extractPdfText(rawBytes)
                if (pdfText.length >= 24) {
                    ExtractedAttachment(name, extractedText = trimText(pdfText))
                } else {
                    // Fallback: render page 1 to JPEG for scanned / image-based PDFs
                    val rendered = renderPdfFirstPage(context, uri)
                    if (rendered != null) {
                        ExtractedAttachment(
                            displayName = name,
                            renderedBitmap = rendered.first,
                            renderedJpegBytes = rendered.second
                        )
                    } else {
                        ExtractedAttachment(
                            name,
                            extractedText = pdfText.ifBlank { "[PDF 未检测到可提取文本层，建议使用视觉模型拍照识图]" }
                        )
                    }
                }
            } else {
                val text = rawBytes.toString(Charsets.UTF_8).replace("\r\n", "\n").trim()
                if (text.isEmpty()) {
                    ExtractedAttachment(name, error = "文件内容为空")
                } else {
                    ExtractedAttachment(name, extractedText = trimText(text))
                }
            }
        } catch (e: Exception) {
            ExtractedAttachment(name, error = "解析失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun trimText(raw: String): String {
        return if (raw.length <= MAX_TEXT_CHARS) raw
        else raw.substring(0, MAX_TEXT_CHARS) + "\n\n...[已截断，原文档共 ${raw.length} 字符]"
    }

    private fun renderPdfFirstPage(context: Context, uri: Uri): Pair<Bitmap, ByteArray>? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) return null
                renderer.openPage(0).use { page ->
                    val maxDim = 1024f
                    val scale = (maxDim / maxOf(page.width, page.height)).coerceAtMost(2f)
                    val w = (page.width * scale).toInt().coerceAtLeast(1)
                    val h = (page.height * scale).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    bmp to baos.toByteArray()
                }
            }
        }
    }.getOrNull()

    /**
     * Pure-JVM lightweight PDF text extractor (handles both plain and FlateDecode content streams).
     */
    internal fun extractPdfText(pdfBytes: ByteArray): String {
        val raw = String(pdfBytes, Charsets.ISO_8859_1)
        val out = StringBuilder()

        fun harvestFromStream(content: String) {
            var i = 0
            val len = content.length
            while (i < len && out.length < MAX_TEXT_CHARS) {
                val c = content[i]
                if (c == '(') {
                    val lit = StringBuilder()
                    i++
                    var depth = 1
                    while (i < len && depth > 0) {
                        val ch = content[i]
                        if (ch == '\\' && i + 1 < len) {
                            val next = content[i + 1]
                            when (next) {
                                'n' -> lit.append('\n')
                                'r' -> lit.append('\r')
                                't' -> lit.append('\t')
                                '(', ')', '\\' -> lit.append(next)
                                else -> lit.append(next)
                            }
                            i += 2
                        } else if (ch == '(') {
                            depth++
                            lit.append(ch)
                            i++
                        } else if (ch == ')') {
                            depth--
                            if (depth > 0) lit.append(ch)
                            i++
                        } else {
                            lit.append(ch)
                            i++
                        }
                    }
                    val s = lit.toString()
                    if (s.any { it.code in 32..126 || it.code > 127 }) {
                        out.append(s)
                    }
                } else if (c == 'T' && i + 1 < len && (content[i + 1] == 'd' || content[i + 1] == 'D' || content[i + 1] == '*')) {
                    if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
                    i += 2
                } else {
                    i++
                }
            }
        }

        var cursor = 0
        while (cursor < raw.length && out.length < MAX_TEXT_CHARS) {
            val sIdx = raw.indexOf("stream", cursor)
            if (sIdx < 0) break
            var dataStart = sIdx + 6
            if (dataStart < raw.length && raw[dataStart] == '\r') dataStart++
            if (dataStart < raw.length && raw[dataStart] == '\n') dataStart++
            val eIdx = raw.indexOf("endstream", dataStart)
            if (eIdx < 0) break

            val headerWindow = raw.substring((sIdx - 220).coerceAtLeast(0), sIdx)
            val streamBytes = pdfBytes.copyOfRange(dataStart, eIdx)
            val decoded: String? = if (headerWindow.contains("FlateDecode")) {
                inflateBytes(streamBytes)?.let { String(it, Charsets.ISO_8859_1) }
            } else {
                String(streamBytes, Charsets.ISO_8859_1)
            }
            if (decoded != null && (decoded.contains("Tj") || decoded.contains("TJ"))) {
                harvestFromStream(decoded)
                if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
            }
            cursor = eIdx + 9
        }
        return out.toString()
            .replace(Regex("[ \\t]{2,}"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private fun inflateBytes(input: ByteArray): ByteArray? = runCatching {
        val inflater = Inflater()
        inflater.setInput(input)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var guard = 0
        while (!inflater.finished() && guard < 2000) {
            val count = inflater.inflate(buf)
            if (count == 0) {
                if (inflater.needsInput() || inflater.needsDictionary()) break
            }
            out.write(buf, 0, count)
            guard++
        }
        inflater.end()
        out.toByteArray()
    }.getOrNull()
}

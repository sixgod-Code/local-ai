package com.sixgod.localai.ui

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import com.sixgod.localai.core.RustCore

object MarkdownFormatter {

    private val CODE_BG = Color.parseColor("#0A0F1A")
    private val INLINE_CODE_BG = Color.parseColor("#1E293B")
    private val CODE_FG = Color.parseColor("#E2E8F0")
    private val INLINE_CODE_FG = Color.parseColor("#38BDF8")
    private val HEADING_FG = Color.parseColor("#7DD3FC")
    private val QUOTE_FG = Color.parseColor("#94A3B8")
    private val TABLE_BG = Color.parseColor("#111827")

    private val boldRegex = Regex("""\*\*(.+?)\*\*""")
    private val italicRegex = Regex("""(?<!\*)\*(?!\*)([^*]+?)(?<!\*)\*(?!\*)""")
    private val inlineCodeRegex = Regex("""`([^`]+)`""")
    private val tableSepRegex = Regex("""^\|?[\s:\-|]+\|?$""")

    fun extractCodeBlocks(raw: String): String = RustCore.extractCodeBlocks(raw)

    fun hasCodeBlock(raw: String): Boolean = RustCore.hasCodeBlock(raw)

    fun format(raw: String): CharSequence {
        if (raw.isEmpty()) return ""
        val sb = SpannableStringBuilder()
        val lines = raw.split('\n')
        var inCodeBlock = false
        val codeAccum = StringBuilder()

        fun flushCodeBlock() {
            if (codeAccum.isEmpty()) return
            val start = sb.length
            val text = codeAccum.toString().trimEnd('\n')
            sb.append(text)
            val end = sb.length
            sb.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(BackgroundColorSpan(CODE_BG), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(CODE_FG), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.88f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(LeadingMarginSpan.Standard(18, 18), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            codeAccum.clear()
        }

        for (i in lines.indices) {
            val line = lines[i]
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```")) {
                if (inCodeBlock) {
                    flushCodeBlock()
                    inCodeBlock = false
                    if (i < lines.lastIndex) sb.append('\n')
                } else {
                    inCodeBlock = true
                    val lang = trimmed.removePrefix("```").trim()
                    if (lang.isNotEmpty()) {
                        val lStart = sb.length
                        sb.append("[$lang]\n")
                        sb.setSpan(ForegroundColorSpan(QUOTE_FG), lStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(RelativeSizeSpan(0.78f), lStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                continue
            }

            if (inCodeBlock) {
                codeAccum.append(line).append('\n')
                continue
            }

            val lineStart = sb.length
            when {
                trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.count { it == '|' } >= 2 -> {
                    if (tableSepRegex.matches(trimmed) && trimmed.contains("-")) {
                        sb.append("────────────────────────")
                        sb.setSpan(ForegroundColorSpan(QUOTE_FG), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(RelativeSizeSpan(0.75f), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else {
                        val cells = trimmed.trim('|').split('|').map { it.trim() }
                        sb.append(" ").append(cells.joinToString("  │  ")).append(" ")
                        sb.setSpan(TypefaceSpan("monospace"), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(BackgroundColorSpan(TABLE_BG), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(RelativeSizeSpan(0.86f), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                trimmed.startsWith("### ") -> {
                    appendInline(sb, trimmed.removePrefix("### "))
                    sb.setSpan(StyleSpan(Typeface.BOLD), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(1.08f), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(HEADING_FG), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("## ") -> {
                    appendInline(sb, trimmed.removePrefix("## "))
                    sb.setSpan(StyleSpan(Typeface.BOLD), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(1.14f), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(HEADING_FG), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("# ") -> {
                    appendInline(sb, trimmed.removePrefix("# "))
                    sb.setSpan(StyleSpan(Typeface.BOLD), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(1.22f), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(HEADING_FG), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("> ") -> {
                    sb.append("│ ")
                    appendInline(sb, trimmed.removePrefix("> "))
                    sb.setSpan(ForegroundColorSpan(QUOTE_FG), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(LeadingMarginSpan.Standard(14, 14), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    val indent = line.length - trimmed.length
                    repeat(indent / 2) { sb.append("  ") }
                    sb.append("• ")
                    appendInline(sb, trimmed.substring(2))
                }
                else -> appendInline(sb, line)
            }

            if (i < lines.lastIndex) sb.append('\n')
        }

        if (inCodeBlock) flushCodeBlock()
        return sb
    }

    private fun appendInline(sb: SpannableStringBuilder, text: String) {
        var cursor = 0
        val tokens = mutableListOf<Triple<Int, Int, String>>()

        fun overlaps(start: Int, end: Int): Boolean =
            tokens.any { !(end <= it.first || start >= it.second) }

        inlineCodeRegex.findAll(text).forEach { m ->
            tokens.add(Triple(m.range.first, m.range.last + 1, "code"))
        }
        boldRegex.findAll(text).forEach { m ->
            if (!overlaps(m.range.first, m.range.last + 1)) {
                tokens.add(Triple(m.range.first, m.range.last + 1, "bold"))
            }
        }
        italicRegex.findAll(text).forEach { m ->
            if (!overlaps(m.range.first, m.range.last + 1)) {
                tokens.add(Triple(m.range.first, m.range.last + 1, "italic"))
            }
        }
        tokens.sortBy { it.first }

        for ((start, end, type) in tokens) {
            if (start < cursor) continue
            if (start > cursor) sb.append(text.substring(cursor, start))
            val spanStart = sb.length
            when (type) {
                "code" -> {
                    val inner = text.substring(start + 1, end - 1)
                    sb.append(" ").append(inner).append(" ")
                    val spanEnd = sb.length
                    sb.setSpan(TypefaceSpan("monospace"), spanStart, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(BackgroundColorSpan(INLINE_CODE_BG), spanStart, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(INLINE_CODE_FG), spanStart, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(0.90f), spanStart, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                "bold" -> {
                    sb.append(text.substring(start + 2, end - 2))
                    sb.setSpan(StyleSpan(Typeface.BOLD), spanStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                "italic" -> {
                    sb.append(text.substring(start + 1, end - 1))
                    sb.setSpan(StyleSpan(Typeface.ITALIC), spanStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            cursor = end
        }
        if (cursor < text.length) sb.append(text.substring(cursor))
    }
}

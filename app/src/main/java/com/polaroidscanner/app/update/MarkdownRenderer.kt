package com.polaroidscanner.app.update

import android.content.Context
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
import android.text.style.UnderlineSpan
import androidx.core.content.ContextCompat
import com.polaroidscanner.app.R

object MarkdownRenderer {

    internal enum class SpanKind {
        BOLD, ITALIC, CODE, LINK
    }

    internal data class StyledSegment(
        val text: String,
        val kind: SpanKind?
    )

    internal data class MdLine(
        val headingLevel: Int,
        val isBullet: Boolean,
        val segments: List<StyledSegment>
    )

    private val HEADING_REGEX = Regex("^(#{1,3})\\s+(.+)$")
    private val BULLET_REGEX = Regex("^[-*+]\\s+(.+)$")

    internal fun parse(markdown: String): List<MdLine> {
        val rawLines = markdown.replace("\r\n", "\n").split('\n')
        val result = ArrayList<MdLine>(rawLines.size)
        var prevBlank = false

        for (raw in rawLines) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                if (result.isNotEmpty() && !prevBlank) {
                    result.add(MdLine(0, false, emptyList()))
                    prevBlank = true
                }
                continue
            }
            prevBlank = false

            val headingMatch = HEADING_REGEX.matchEntire(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length
                val content = headingMatch.groupValues[2].trim()
                result.add(MdLine(level, false, parseInline(content)))
                continue
            }

            val bulletMatch = BULLET_REGEX.matchEntire(trimmed)
            if (bulletMatch != null) {
                val content = bulletMatch.groupValues[1].trim()
                result.add(MdLine(0, true, parseInline(content)))
                continue
            }

            result.add(MdLine(0, false, parseInline(trimmed)))
        }

        while (result.isNotEmpty() && result.last().segments.isEmpty()) {
            result.removeAt(result.lastIndex)
        }
        return result
    }

    internal fun parseInline(text: String): List<StyledSegment> {
        val segments = ArrayList<StyledSegment>()
        val plainBuf = StringBuilder()
        var i = 0

        fun flushPlain() {
            if (plainBuf.isNotEmpty()) {
                segments.add(StyledSegment(plainBuf.toString(), null))
                plainBuf.setLength(0)
            }
        }

        while (i < text.length) {
            if (text.startsWith("**", i) || text.startsWith("__", i)) {
                val marker = text.substring(i, i + 2)
                val end = text.indexOf(marker, i + 2)
                if (end > i + 2) {
                    flushPlain()
                    segments.add(StyledSegment(text.substring(i + 2, end), SpanKind.BOLD))
                    i = end + 2
                    continue
                }
            }

            if (text[i] == '`') {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    flushPlain()
                    segments.add(StyledSegment(text.substring(i + 1, end), SpanKind.CODE))
                    i = end + 1
                    continue
                }
            }

            if (text[i] == '[') {
                val closeBracket = text.indexOf(']', i + 1)
                if (closeBracket > i + 1 &&
                    closeBracket + 1 < text.length &&
                    text[closeBracket + 1] == '('
                ) {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 2) {
                        flushPlain()
                        segments.add(
                            StyledSegment(
                                text.substring(i + 1, closeBracket),
                                SpanKind.LINK
                            )
                        )
                        i = closeParen + 1
                        continue
                    }
                }
            }

            if (text[i] == '*' && !text.startsWith("**", i)) {
                val end = text.indexOf('*', i + 1)
                if (end > i + 1) {
                    flushPlain()
                    segments.add(StyledSegment(text.substring(i + 1, end), SpanKind.ITALIC))
                    i = end + 1
                    continue
                }
            }

            plainBuf.append(text[i])
            i++
        }

        flushPlain()
        return segments
    }

    fun render(context: Context, markdown: String): CharSequence {
        val lines = parse(markdown)
        val out = SpannableStringBuilder()
        val accentGold = ContextCompat.getColor(context, R.color.accent_gold)
        val codeBg = Color.parseColor("#35312D")
        val bulletIndentPx = (14f * context.resources.displayMetrics.density).toInt()

        lines.forEachIndexed { index, line ->
            if (index > 0) out.append('\n')
            if (line.segments.isEmpty()) return@forEachIndexed

            val lineStart = out.length
            if (line.isBullet) {
                out.append("• ")
            }

            for (seg in line.segments) {
                val start = out.length
                out.append(seg.text)
                val end = out.length
                when (seg.kind) {
                    SpanKind.BOLD -> out.setSpan(
                        StyleSpan(Typeface.BOLD),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    SpanKind.ITALIC -> out.setSpan(
                        StyleSpan(Typeface.ITALIC),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    SpanKind.CODE -> {
                        out.setSpan(
                            TypefaceSpan("monospace"),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        out.setSpan(
                            BackgroundColorSpan(codeBg),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        out.setSpan(
                            RelativeSizeSpan(0.92f),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    SpanKind.LINK -> {
                        out.setSpan(
                            ForegroundColorSpan(accentGold),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        out.setSpan(
                            UnderlineSpan(),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    null -> Unit
                }
            }

            val lineEnd = out.length
            if (line.headingLevel > 0) {
                val scale = when (line.headingLevel) {
                    1 -> 1.22f
                    2 -> 1.14f
                    else -> 1.07f
                }
                out.setSpan(
                    StyleSpan(Typeface.BOLD),
                    lineStart,
                    lineEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                out.setSpan(
                    RelativeSizeSpan(scale),
                    lineStart,
                    lineEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                out.setSpan(
                    ForegroundColorSpan(accentGold),
                    lineStart,
                    lineEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            } else if (line.isBullet) {
                out.setSpan(
                    LeadingMarginSpan.Standard(0, bulletIndentPx),
                    lineStart,
                    lineEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return out
    }
}

package com.polaroidscanner.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownRendererTest {

    @Test
    fun parse_handlesHeadingsBulletsAndCollapsesBlankLines() {
        val md = """
            ## Neu in v1.4


            - **Feature**: Beschreibung mit `code` und *kursiv*
            * Zweiter Punkt mit [Link](https://example.com)

        """.trimIndent()

        val lines = MarkdownRenderer.parse(md)
        assertEquals(4, lines.size)

        assertEquals(2, lines[0].headingLevel)
        assertEquals("Neu in v1.4", lines[0].segments.joinToString("") { it.text })

        assertTrue(lines[1].segments.isEmpty())

        assertTrue(lines[2].isBullet)
        assertEquals(
            listOf(
                MarkdownRenderer.StyledSegment("Feature", MarkdownRenderer.SpanKind.BOLD),
                MarkdownRenderer.StyledSegment(": Beschreibung mit ", null),
                MarkdownRenderer.StyledSegment("code", MarkdownRenderer.SpanKind.CODE),
                MarkdownRenderer.StyledSegment(" und ", null),
                MarkdownRenderer.StyledSegment("kursiv", MarkdownRenderer.SpanKind.ITALIC)
            ),
            lines[2].segments
        )

        assertTrue(lines[3].isBullet)
        assertEquals(
            listOf(
                MarkdownRenderer.StyledSegment("Zweiter Punkt mit ", null),
                MarkdownRenderer.StyledSegment("Link", MarkdownRenderer.SpanKind.LINK)
            ),
            lines[3].segments
        )
    }
}

// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds the Word (.docx) transcript, the Android counterpart of DocWriter in
 * the desktop app.
 *
 * A .docx file is a zip archive of a few XML files. There's no python-docx on
 * Android, and the usual Java library (Apache POI) is very large, so this
 * class writes the handful of files Word needs itself:
 *
 *   [Content_Types].xml           what each file in the zip is
 *   _rels/.rels                   points to the main document
 *   word/document.xml             the text
 *   word/styles.xml               fonts and the heading style
 *   word/_rels/document.xml.rels  links the document to its styles
 *
 * The whole file is rewritten after every addition (see [save]), so the
 * document on disk is always complete, even if the app stops suddenly.
 *
 * @param title heading at the top of the document
 * @param subtitle italic line under it ("Transcribed December 23, 2026 at 12:45 PM")
 * @param timestamps if true, each paragraph starts with a bold [mm:ss] time
 */
class DocxWriter(
    private val title: String,
    private val subtitle: String,
    private val timestamps: Boolean,
) {
    /** One paragraph: an optional timestamp and its sentences. */
    private class Paragraph(val stamp: String?, val text: StringBuilder)

    private val paragraphs = ArrayList<Paragraph>()

    /** All body text so far, paragraphs separated by blank lines (for the screen). */
    val plainText: String
        get() = paragraphs.joinToString("\n\n") { it.text.toString() }

    /**
     * Add transcribed text.
     * @param newParagraph start a new paragraph, or continue the last one
     * @param stamp "mm:ss" label, used when timestamps are on
     */
    fun add(text: String, newParagraph: Boolean, stamp: String? = null) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (paragraphs.isEmpty() || newParagraph) {
            paragraphs.add(Paragraph(if (timestamps) stamp else null, StringBuilder(t)))
        } else {
            paragraphs.last().text.append(' ').append(t)
        }
    }

    /** Write the complete .docx to [out] (which is closed afterwards). */
    fun save(out: OutputStream) {
        ZipOutputStream(out.buffered()).use { zip ->
            fun put(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("[Content_Types].xml", CONTENT_TYPES)
            put("_rels/.rels", ROOT_RELS)
            put("word/_rels/document.xml.rels", DOCUMENT_RELS)
            put("word/styles.xml", STYLES)
            put("word/document.xml", documentXml())
        }
    }

    /** The main document: heading, italic subtitle, then the paragraphs. */
    private fun documentXml(): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<w:document xmlns:w="$W"><w:body>""")
        append("""<w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr>${run(title)}</w:p>""")
        append("""<w:p>${run(subtitle, italic = true)}</w:p>""")
        for (p in paragraphs) {
            append("<w:p>")
            if (p.stamp != null) append(run("[${p.stamp}] ", bold = true))
            append(run(p.text.toString()))
            append("</w:p>")
        }
        // Page size and margins: US Letter with 1-inch margins (in twentieths of a point).
        append("""<w:sectPr><w:pgSz w:w="12240" w:h="15840"/>""")
        append("""<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr>""")
        append("</w:body></w:document>")
    }

    /** One run of text with optional bold / italic. */
    private fun run(text: String, bold: Boolean = false, italic: Boolean = false): String {
        val props = buildString {
            if (bold) append("<w:b/>")
            if (italic) append("<w:i/>")
        }
        val rPr = if (props.isEmpty()) "" else "<w:rPr>$props</w:rPr>"
        // xml:space="preserve" keeps leading/trailing spaces.
        return """<w:r>$rPr<w:t xml:space="preserve">${escapeXml(text)}</w:t></w:r>"""
    }

    companion object {
        private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

        /** Make text safe inside XML, and drop characters XML can't hold. */
        fun escapeXml(s: String): String = buildString(s.length) {
            for (c in s) when {
                c == '&' -> append("&amp;")
                c == '<' -> append("&lt;")
                c == '>' -> append("&gt;")
                c == '"' -> append("&quot;")
                c == '\t' || c == '\n' || c == '\r' -> append(' ')
                c < ' ' -> {}   // control characters are not allowed in XML
                else -> append(c)
            }
        }

        private const val CONTENT_TYPES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
</Types>"""

        private const val ROOT_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        private const val DOCUMENT_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

        // Calibri 11 pt body text (like the desktop app) and a "Heading 1" style.
        private const val STYLES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
<w:docDefaults>
<w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="Calibri" w:cs="Calibri"/><w:sz w:val="22"/><w:szCs w:val="22"/><w:lang w:val="en-US"/></w:rPr></w:rPrDefault>
<w:pPrDefault><w:pPr><w:spacing w:after="160" w:line="259" w:lineRule="auto"/></w:pPr></w:pPrDefault>
</w:docDefaults>
<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:qFormat/></w:style>
<w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
<w:pPr><w:keepNext/><w:spacing w:before="240" w:after="80"/><w:outlineLvl w:val="0"/></w:pPr>
<w:rPr><w:color w:val="2F5496"/><w:sz w:val="32"/><w:szCs w:val="32"/></w:rPr></w:style>
</w:styles>"""
    }
}

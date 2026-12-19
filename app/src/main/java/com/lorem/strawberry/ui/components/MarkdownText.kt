package com.lorem.strawberry.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class BulletItem(val marker: String, val text: String) : MarkdownBlock
    data class BlockQuote(val text: String) : MarkdownBlock
    data object Divider : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
}

/**
 * Clean, zero-dependency Markdown renderer styled after Claude / ChatGPT / Gemini mobile prose.
 * Supports headings (1-6), bold, italic, bold-italic, strikethrough, clickable links,
 * inline code pills, blockquotes, dividers, bullet/numbered lists, and copyable code blocks.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    textColor: Color = MaterialTheme.colorScheme.onBackground
) {
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val inlineCodeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val accentColor = MaterialTheme.colorScheme.primary
    val dividerColor = MaterialTheme.colorScheme.outlineVariant

    SelectionContainer(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is MarkdownBlock.Heading -> {
                        val size = when (block.level) {
                            1 -> 20.sp
                            2 -> 18.sp
                            else -> 16.sp
                        }
                        MarkdownInlineText(
                            annotated = parseInlineMarkdown(block.text, inlineCodeBg, accentColor),
                            style = TextStyle(
                                color = textColor,
                                fontSize = size,
                                lineHeight = (size.value + 7).sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }

                    is MarkdownBlock.Paragraph -> {
                        MarkdownInlineText(
                            annotated = parseInlineMarkdown(block.text, inlineCodeBg, accentColor),
                            style = TextStyle(
                                color = textColor,
                                fontSize = 16.sp,
                                lineHeight = 24.sp
                            )
                        )
                    }

                    is MarkdownBlock.BulletItem -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = block.marker,
                                color = textColor.copy(alpha = 0.85f),
                                fontSize = 16.sp,
                                lineHeight = 24.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(start = 4.dp)
                            )
                            MarkdownInlineText(
                                annotated = parseInlineMarkdown(block.text, inlineCodeBg, accentColor),
                                style = TextStyle(
                                    color = textColor,
                                    fontSize = 16.sp,
                                    lineHeight = 24.sp
                                ),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    is MarkdownBlock.BlockQuote -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min)
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(3.dp)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(accentColor.copy(alpha = 0.7f))
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            MarkdownInlineText(
                                annotated = parseInlineMarkdown(block.text, inlineCodeBg, accentColor),
                                style = TextStyle(
                                    color = textColor.copy(alpha = 0.85f),
                                    fontSize = 15.sp,
                                    lineHeight = 23.sp,
                                    fontStyle = FontStyle.Italic
                                ),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    is MarkdownBlock.Divider -> {
                        HorizontalDivider(
                            color = dividerColor,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }

                    is MarkdownBlock.CodeBlock -> {
                        CodeBlockCard(language = block.language, code = block.code)
                    }
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun MarkdownInlineText(
    annotated: AnnotatedString,
    style: TextStyle,
    modifier: Modifier = Modifier
) {
    val uriHandler = LocalUriHandler.current
    val hasLinks = remember(annotated) {
        annotated.getStringAnnotations(tag = "URL", start = 0, end = annotated.length).isNotEmpty()
    }
    if (hasLinks) {
        ClickableText(
            text = annotated,
            style = style,
            modifier = modifier,
            onClick = { offset ->
                annotated.getStringAnnotations(tag = "URL", start = offset, end = offset)
                    .firstOrNull()?.item?.let { url ->
                        if (url.startsWith("https://") || url.startsWith("http://")) {
                            runCatching { uriHandler.openUri(url) }
                        }
                    }
            }
        )
    } else {
        Text(
            text = annotated,
            style = style,
            modifier = modifier
        )
    }
}

@Composable
private fun CodeBlockCard(language: String, code: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1600)
            copied = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = language.ifBlank { "code" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            IconButton(
                onClick = {
                    clipboard.setText(AnnotatedString(code))
                    copied = true
                },
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                    contentDescription = "Copy code",
                    tint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
        Text(
            text = code,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(14.dp)
        )
    }
}

private val NUMBERED_LIST = Regex("^(\\d+\\.)\\s+(.*)$")
private val BULLET_LIST = Regex("^[-*•]\\s+(.*)$")
private val HEADING_REGEX = Regex("^(#{1,6})\\s+(.*)$")
private val DIVIDER_REGEX = Regex("^([-*_])\\1{2,}$")
private val BLOCKQUOTE_REGEX = Regex("^>\\s?(.*)$")

private fun parseMarkdownBlocks(input: String): List<MarkdownBlock> {
    val blocks = mutableListOf<MarkdownBlock>()
    val lines = input.lines()
    var i = 0
    val paragraphLines = mutableListOf<String>()

    fun flushParagraph() {
        if (paragraphLines.isNotEmpty()) {
            blocks += MarkdownBlock.Paragraph(paragraphLines.joinToString("\n").trim())
            paragraphLines.clear()
        }
    }

    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()

        if (trimmed.startsWith("```")) {
            flushParagraph()
            val lang = trimmed.removePrefix("```").trim()
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                codeLines += lines[i]
                i++
            }
            blocks += MarkdownBlock.CodeBlock(lang, codeLines.joinToString("\n").trimEnd())
            i++
            continue
        }

        if (trimmed.isEmpty()) {
            flushParagraph()
            i++
            continue
        }

        if (DIVIDER_REGEX.matches(trimmed)) {
            flushParagraph()
            blocks += MarkdownBlock.Divider
            i++
            continue
        }

        val quoteMatch = BLOCKQUOTE_REGEX.matchEntire(trimmed)
        if (quoteMatch != null) {
            flushParagraph()
            val quoteLines = mutableListOf(quoteMatch.groupValues[1])
            i++
            while (i < lines.size) {
                val nextMatch = BLOCKQUOTE_REGEX.matchEntire(lines[i].trim()) ?: break
                quoteLines += nextMatch.groupValues[1]
                i++
            }
            blocks += MarkdownBlock.BlockQuote(quoteLines.joinToString("\n").trim())
            continue
        }

        val headingMatch = HEADING_REGEX.matchEntire(trimmed)
        if (headingMatch != null) {
            flushParagraph()
            blocks += MarkdownBlock.Heading(headingMatch.groupValues[1].length, headingMatch.groupValues[2].trim())
            i++
            continue
        }

        val bulletMatch = BULLET_LIST.matchEntire(trimmed)
        if (bulletMatch != null) {
            flushParagraph()
            blocks += MarkdownBlock.BulletItem("•", bulletMatch.groupValues[1].trim())
            i++
            continue
        }

        val numberedMatch = NUMBERED_LIST.matchEntire(trimmed)
        if (numberedMatch != null) {
            flushParagraph()
            blocks += MarkdownBlock.BulletItem(numberedMatch.groupValues[1], numberedMatch.groupValues[2].trim())
            i++
            continue
        }

        paragraphLines += raw
        i++
    }
    flushParagraph()
    return blocks
}

private val INLINE_TOKEN = Regex(
    "(\\*\\*\\*[^*]+\\*\\*\\*|\\*\\*[^*]+\\*\\*|~~[^~]+~~|`[^`]+`|\\[[^\\]]+]\\([^)]+\\)|\\*[^*\\s][^*]*\\*|_[^_\\s][^_]*_)"
)

private fun parseInlineMarkdown(
    text: String,
    codeBg: Color,
    linkColor: Color
): AnnotatedString = buildAnnotatedString {
    var cursor = 0
    for (match in INLINE_TOKEN.findAll(text)) {
        if (match.range.first > cursor) {
            append(text.substring(cursor, match.range.first))
        }
        val token = match.value
        when {
            token.startsWith("***") && token.endsWith("***") && token.length > 6 -> {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontStyle = FontStyle.Italic)) {
                    append(token.substring(3, token.length - 3))
                }
            }
            token.startsWith("**") && token.endsWith("**") -> {
                val inner = token.substring(2, token.length - 2)
                if (inner.startsWith("`") && inner.endsWith("`") && inner.length >= 2) {
                    withStyle(
                        SpanStyle(
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            background = codeBg,
                            fontSize = 14.sp
                        )
                    ) {
                        append(" ${inner.substring(1, inner.length - 1)} ")
                    }
                } else {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        append(inner)
                    }
                }
            }
            token.startsWith("~~") && token.endsWith("~~") && token.length > 4 -> {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    append(token.substring(2, token.length - 2))
                }
            }
            token.startsWith("`") && token.endsWith("`") -> {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBg,
                        fontSize = 14.sp
                    )
                ) {
                    append(" ${token.substring(1, token.length - 1)} ")
                }
            }
            token.startsWith("[") -> {
                val closeBracket = token.indexOf(']')
                val openParen = token.indexOf('(', closeBracket)
                val closeParen = token.lastIndexOf(')')
                val label = if (closeBracket > 1) token.substring(1, closeBracket) else token
                val url = if (openParen > closeBracket && closeParen > openParen) {
                    token.substring(openParen + 1, closeParen).trim()
                } else ""
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    pushStringAnnotation(tag = "URL", annotation = url)
                    withStyle(
                        SpanStyle(
                            color = linkColor,
                            fontWeight = FontWeight.Medium,
                            textDecoration = TextDecoration.Underline
                        )
                    ) {
                        append(label)
                    }
                    pop()
                } else {
                    withStyle(SpanStyle(color = linkColor, fontWeight = FontWeight.Medium)) {
                        append(label)
                    }
                }
            }
            (token.startsWith("*") && token.endsWith("*")) || (token.startsWith("_") && token.endsWith("_")) -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(token.substring(1, token.length - 1))
                }
            }
            else -> append(token)
        }
        cursor = match.range.last + 1
    }
    if (cursor < text.length) {
        append(text.substring(cursor))
    }
}

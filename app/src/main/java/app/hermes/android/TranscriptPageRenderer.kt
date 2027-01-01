package app.hermes.android

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.text.TextUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import app.hermes.android.TranscriptInk.accent
import app.hermes.android.TranscriptInk.border
import app.hermes.android.TranscriptInk.faint
import app.hermes.android.TranscriptInk.font
import app.hermes.android.TranscriptInk.pen
import app.hermes.android.TranscriptInk.secondary
import app.hermes.android.TranscriptInk.text
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

private const val SHEET_WIDTH = 1080
private const val MARGIN = 64
private const val INNER = SHEET_WIDTH - 2 * MARGIN
private const val CONTENT_HEIGHT = 4096
private const val LINE_GAP = 32

private class PrintedMessage(
    val entry: ExcerptMessage?,
    val pieces: List<TranscriptPiece>,
    private val resources: Resources,
) {
    val measurement =
        TranscriptMeasure(
            when {
                entry == null -> 0
                entry.mine -> 100
                else -> 72
            },
            pieces.map { it.height },
        )

    fun draw(
        canvas: Canvas,
        slice: TranscriptSlice,
    ) = with(canvas) {
        var y = slice.top + MARGIN
        val mine = entry?.mine == true
        val x = if (mine) MARGIN + 136 else MARGIN
        if (entry != null) {
            val label = font(34, if (mine) secondary else accent, true)
            val speaker =
                if (slice.parts.first == 0) {
                    entry.speaker
                } else {
                    resources.getString(R.string.parity_share_continued, entry.speaker)
                }
            val name = TextUtils.ellipsize(speaker, label, INNER - 96f, TextUtils.TruncateAt.END).toString()
            val xName = if (mine) SHEET_WIDTH - MARGIN - label.measureText(name) else x + 28f
            if (!mine) drawRoundRect(x.toFloat(), y + 9f, x + 9f, y + 47f, 5f, 5f, pen(accent))
            drawText(name, xName, y + 40f, label)
            if (mine) {
                drawRoundRect(
                    x - 38f,
                    y + 66f,
                    SHEET_WIDTH - MARGIN.toFloat(),
                    y + slice.height.toFloat(),
                    37f,
                    37f,
                    pen(faint),
                )
            }
            y += measurement.header
        }
        for (index in slice.parts) {
            val piece = pieces[index]
            withTranslation(x.toFloat(), y.toFloat(), piece.paint)
            y += piece.height
        }
    }
}

private fun photoPiece(
    context: Context,
    image: File,
    width: Int,
): TranscriptPiece {
    // Raw bytes live in the private preview folder only. Reuse the same orientation
    // handling as the gallery. Decode one bounded bitmap at a time.
    fun decode(): Bitmap =
        loadComposerPreview(context, Uri.fromFile(image), 1720)
            ?: throw IOException("所选图片无法读取")
    val probe = decode()
    val height =
        try {
            (probe.height.toFloat() * width / probe.width).roundToInt().coerceIn(1, 1720)
        } finally {
            probe.recycle()
        }
    return TranscriptPiece(height + 26) {
        val picture = decode()
        try {
            val w = minOf(width.toFloat(), height.toFloat() * picture.width / picture.height)
            val left = (width - w) / 2f
            drawBitmap(picture, null, RectF(left, 0f, left + w, height.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        } finally {
            picture.recycle()
        }
    }
}

private fun documentPhotoPiece(
    context: Context,
    image: File,
    width: Int,
): TranscriptPiece {
    val pad = 12
    val innerW = (width - pad * 2).coerceAtLeast(1)

    fun decode(): Bitmap =
        loadComposerPreview(context, Uri.fromFile(image), 3200)
            ?: throw IOException("所选预览图片无法读取")
    val probe = decode()
    val height =
        try {
            (probe.height.toFloat() * innerW / probe.width).roundToInt().coerceIn(1, 3200)
        } finally {
            probe.recycle()
        }
    val cardH = height + pad * 2
    val cardBg = pen(Color.WHITE)
    val cardBorder =
        pen(border).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
    return TranscriptPiece(cardH + 24) {
        val rect = RectF(0f, 0f, width.toFloat(), cardH.toFloat())
        drawRoundRect(rect, 22f, 22f, cardBg)
        drawRoundRect(rect, 22f, 22f, cardBorder)
        val picture = decode()
        try {
            val w = minOf(innerW.toFloat(), height.toFloat() * picture.width / picture.height)
            val left = pad + (innerW - w) / 2f
            drawBitmap(picture, null, RectF(left, pad.toFloat(), left + w, (pad + height).toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        } finally {
            picture.recycle()
        }
    }
}

private suspend fun ExcerptMessage.toPrint(
    context: Context,
    resources: Resources,
    selected: Map<TranscriptSlot, File>,
    locale: HermesLocale,
    reserve: () -> File,
    rasterizeDocument: TranscriptDocumentRasterizer,
): PrintedMessage {
    val width = if (mine) INNER - 174 else INNER
    val parts =
        buildList {
            if (body.isNotBlank()) {
                if (mine) {
                    addAll(text(body, width, font(42), gap = 32))
                } else {
                    val blocks = excerptBlocks(body)
                    if (blocks.isEmpty()) {
                        addAll(text(body, width, font(42)))
                    } else {
                        for (part in blocks) {
                            coroutineContext.ensureActive()
                            when (part) {
                                is ExcerptBlock.Prose -> addAll(TranscriptInk.paragraph(part.block, width))
                                is ExcerptBlock.Code ->
                                    addAll(
                                        text(
                                            part.text.trimEnd('\n', '\r').ifEmpty { " " },
                                            width,
                                            font(36, TranscriptInk.primary, fixed = true),
                                            code = part.language,
                                        ),
                                    )
                                is ExcerptBlock.Document -> {
                                    val svg =
                                        if (part.format == WebFormat.SVG) {
                                            parseAssistantSvg(part.source, darkInk = null)
                                        } else {
                                            null
                                        }
                                    if (svg != null) {
                                        add(TranscriptInk.svgPiece(svg, width, resources, locale))
                                    } else if (part.format == WebFormat.SVG && part.source.length > SVG_MAX_CHARS) {
                                        add(TranscriptInk.documentFallbackPiece(resources, WebFormat.SVG, width, locale))
                                    } else {
                                        val bitmaps = rasterizeDocument(part.format, part.source, (width - 24).coerceAtLeast(1))
                                        if (bitmaps.isNotEmpty()) {
                                            try {
                                                for (bmp in bitmaps) {
                                                    val tempFile = reserve()
                                                    tempFile.outputStream().buffered().use { output ->
                                                        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                                                            throw IOException("文档预览保存失败")
                                                        }
                                                    }
                                                    add(documentPhotoPiece(context, tempFile, width))
                                                }
                                            } finally {
                                                bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                                            }
                                        } else {
                                            add(TranscriptInk.documentFallbackPiece(resources, part.format, width, locale))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            for ((index, file) in files.withIndex()) {
                val image = selected[TranscriptSlot(key, index)]
                if (image != null) {
                    add(photoPiece(context, image, width))
                } else {
                    val label =
                        if (index in anonymousFileIndices) {
                            resources.getString(R.string.transcript_untitled_attachment, index + 1)
                        } else {
                            resources.getString(R.string.parity_share_attachment, file)
                        }
                    addAll(text(label, width, font(36, secondary)))
                }
            }
        }
    return PrintedMessage(this, parts, resources)
}

internal suspend fun renderTranscript(
    context: Context,
    excerpt: TranscriptExcerpt,
    selected: Map<TranscriptSlot, File>,
    reserve: () -> File,
    rasterizeDocument: TranscriptDocumentRasterizer = { fmt, src, w -> renderOfflineDocumentBitmaps(context, fmt, src, w) },
): List<TranscriptPage> {
    val resources = context.forHermesLocale(excerpt.locale).resources
    val messages =
        buildList {
            excerpt.title?.let { add(PrintedMessage(null, text(it, INNER, font(57, weight = true), gap = 12), resources)) }
            for (message in excerpt.messages) {
                coroutineContext.ensureActive()
                add(message.toPrint(context, resources, selected, excerpt.locale, reserve, rasterizeDocument))
            }
        }
    val pages = transcriptPages(messages.map { it.measurement }, CONTENT_HEIGHT, LINE_GAP)
    return pages.mapIndexed { i, slices ->
        coroutineContext.ensureActive()
        val footer = pages.size > 1
        val height = 2 * MARGIN + slices.last().let { it.top + it.height } + if (footer) 96 else 0
        val sheet = createBitmap(SHEET_WIDTH, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(sheet)
            canvas.drawColor(Color.WHITE)
            for (slice in slices) {
                coroutineContext.ensureActive()
                messages[slice.message].draw(canvas, slice)
            }
            if (footer) {
                val label = font(32, secondary)
                val page = "${i + 1} / ${pages.size}"
                val x = SHEET_WIDTH - MARGIN - label.measureText(page)
                canvas.drawRect(MARGIN.toFloat(), height - 78f, x - 36f, height - 76f, pen(border))
                canvas.drawText(page, x, height - 66f, label)
            }
            val file = reserve()
            file.outputStream().buffered().use { output ->
                if (!sheet.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("长图保存失败")
            }
            TranscriptPage(file, SHEET_WIDTH, height)
        } finally {
            sheet.recycle()
        }
    }
}

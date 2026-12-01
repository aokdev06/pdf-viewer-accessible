package com.margelo.nitro.accessiblepdf

import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxConfig
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureElement
import com.tom_roush.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureNode
import com.tom_roush.pdfbox.pdmodel.documentinterchange.markedcontent.PDMarkedContent
import com.tom_roush.pdfbox.pdmodel.font.FontMappers
import com.tom_roush.pdfbox.pdmodel.graphics.PDXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFMarkedContentExtractor
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.StringWriter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * A screen-reader focus target: paragraph or tagged image (with alt text),
 * with bounds in the rendered page bitmap coordinate space (origin top-left).
 */
internal data class PdfTextBlock(
  val pageIndex: Int,
  val text: String,
  /** Bounds relative to the rendered page bitmap (0,0 = top-left of that page). */
  val boundsInPage: RectF,
  val isImage: Boolean = false,
)

internal object PdfTextBlocks {
  private const val TAG = "AccessiblePdfText"
  private const val LINE_Y_TOLERANCE_PT = 2.5f
  private const val PARAGRAPH_GAP_PT = 8f
  /** Horizontal gap (pt) that separates table columns on the same baseline. */
  private const val COLUMN_GAP_PT = 22f

  @Volatile private var pdfBoxReady = false

  fun ensureInitialized(context: android.content.Context) {
    if (pdfBoxReady) return
    synchronized(this) {
      if (pdfBoxReady) return
      // Scan /system/fonts so non-embedded Times/Arial (common in UYAP PDFs)
      // can substitute to Noto/Roboto which include Turkish glyphs. PdfRenderer's
      // Pdfium fallback often draws blank boxes for İ/Ğ/Ş/ı/…
      PDFBoxConfig.setFontLoadLevel(PDFBoxConfig.FontLoadLevel.FULL)
      PDFBoxResourceLoader.init(context.applicationContext)
      installTurkishCapableFontSubstitutes()
      pdfBoxReady = true
    }
  }

  /**
   * Map common desktop font names to system fonts that cover Latin-Extended-A
   * (Turkish). FontMapperImpl.addSubstitute is package-private; call via reflection.
   */
  private fun installTurkishCapableFontSubstitutes() {
    val mapper = FontMappers.instance()
    val add =
      runCatching {
        mapper.javaClass.getMethod("addSubstitute", String::class.java, String::class.java)
      }.getOrNull() ?: return

    val substitutes =
      listOf(
        "NotoSerif",
        "NotoSerif-Regular",
        "Noto Serif",
        "Roboto",
        "Roboto-Regular",
        "SourceSansPro-Regular",
        "DroidSans",
      )
    val sources =
      listOf(
        "TimesNewRomanPSMT",
        "TimesNewRomanPS-BoldMT",
        "TimesNewRomanPS-ItalicMT",
        "TimesNewRomanPS-BoldItalicMT",
        "TimesNewRoman",
        "TimesNewRoman,Bold",
        "TimesNewRoman,Italic",
        "TimesNewRoman,BoldItalic",
        "Times-Roman",
        "Times-Bold",
        "Times-Italic",
        "Times-BoldItalic",
        "ArialMT",
        "Arial",
        "Arial,Bold",
        "Helvetica",
        "Consolas",
        "CourierNewPSMT",
      )
    for (source in sources) {
      for (replacement in substitutes) {
        runCatching { add.invoke(mapper, source, replacement) }
      }
    }
  }

  /**
   * Extract reading-order text + tagged image alt blocks.
   * [pageBitmapHeights] / [pageBitmapWidth] map PDF page space onto bitmaps.
   */
  fun extract(
    file: File,
    pageBitmapWidth: Int,
    pageBitmapHeights: IntArray,
  ): List<PdfTextBlock> {
    if (pageBitmapHeights.isEmpty() || pageBitmapWidth <= 0) {
      return emptyList()
    }
    if (!file.exists()) {
      Log.w(TAG, "PDF file missing for text extraction: ${file.absolutePath}")
      return emptyList()
    }

    return runCatching {
      PDDocument.load(file).use { document ->
        val pageCount = min(document.numberOfPages, pageBitmapHeights.size)
        val structureFigures = collectStructureFigures(document, pageCount)
        val out = ArrayList<PdfTextBlock>()

        for (pageIndex in 0 until pageCount) {
          val page = document.getPage(pageIndex)
          val media = page.mediaBox
          val pdfW = media.width
          val pdfH = media.height
          if (pdfW <= 0f || pdfH <= 0f) continue

          val bitmapH = pageBitmapHeights[pageIndex].toFloat()
          val scaleX = pageBitmapWidth / pdfW
          val scaleY = bitmapH / pdfH

          val pageBlocks = ArrayList<PdfTextBlock>()
          val stripper = CollectingStripper()
          stripper.startPage = pageIndex + 1
          stripper.endPage = pageIndex + 1
          stripper.sortByPosition = true
          stripper.writeText(document, StringWriter())

          val glyphParagraphs = groupIntoParagraphs(stripper.glyphs)
          if (glyphParagraphs.isNotEmpty()) {
            // Glyph geometry keeps TalkBack focus rings on real text (not white gaps).
            for (para in glyphParagraphs) {
              val text = para.text.trim()
              if (text.isEmpty()) continue
              pageBlocks.add(
                PdfTextBlock(
                  pageIndex = pageIndex,
                  text = text,
                  boundsInPage =
                    toBitmapBounds(
                      left = para.left,
                      right = para.right,
                      // Text stripper yDirAdj is top-down on Android.
                      topYDown = min(para.top, para.bottom),
                      bottomYDown = max(para.top, para.bottom),
                      pdfH = pdfH,
                      scaleX = scaleX,
                      scaleY = scaleY,
                      pageBitmapWidth = pageBitmapWidth,
                      bitmapH = bitmapH,
                      yUp = false,
                    ),
                  isImage = false,
                )
              )
            }
          } else {
            // Incomplete ToUnicode maps: per-glyph unicode empty, getText still works.
            val plain =
              PDFTextStripper()
                .apply {
                  startPage = pageIndex + 1
                  endPage = pageIndex + 1
                  sortByPosition = true
                }
                .getText(document)
                .orEmpty()
            pageBlocks.addAll(
              blocksFromPlainText(
                plain = plain,
                pageIndex = pageIndex,
                pageBitmapWidth = pageBitmapWidth,
                bitmapH = bitmapH,
              )
            )
            if (pageBlocks.isEmpty() && plain.isNotBlank()) {
              Log.w(TAG, "Page ${pageIndex + 1}: getText non-empty but no blocks built")
            } else if (plain.isBlank()) {
              Log.d(TAG, "Page ${pageIndex + 1}: no extractable text via glyphs or getText()")
            }
          }

          val placements = collectImagePlacements(page)
          val markedAlts = collectMarkedContentImageAlts(page)
          val structAlts = structureFigures.filter { it.pageIndex == pageIndex }.map { it.alt }

          val imageLabels = LinkedHashSet<String>()
          structAlts.forEach { imageLabels.add(it) }
          markedAlts.forEach { imageLabels.add(it) }

          val labels = imageLabels.toList()
          for (i in labels.indices) {
            val alt = labels[i]
            val placement = placements.getOrNull(i)
            val bounds =
              if (placement != null) {
                toBitmapBounds(
                  left = placement.left,
                  right = placement.right,
                  topYDown = placement.bottom,
                  bottomYDown = placement.top,
                  pdfH = pdfH,
                  scaleX = scaleX,
                  scaleY = scaleY,
                  pageBitmapWidth = pageBitmapWidth,
                  bitmapH = bitmapH,
                  yUp = true,
                )
              } else {
                // Fallback: full-width strip estimated below existing text.
                val y =
                  pageBlocks.maxOfOrNull { it.boundsInPage.bottom }?.plus(12f)
                    ?: (bitmapH * 0.2f)
                RectF(
                  pageBitmapWidth * 0.08f,
                  y.coerceIn(0f, bitmapH - 24f),
                  pageBitmapWidth * 0.92f,
                  (y + 72f).coerceAtMost(bitmapH),
                )
              }
            pageBlocks.add(
              PdfTextBlock(
                pageIndex = pageIndex,
                text = alt,
                boundsInPage = bounds,
                isImage = true,
              )
            )
          }

          pageBlocks.sortWith(compareBy({ it.boundsInPage.top }, { it.boundsInPage.left }))
          out.addAll(pageBlocks)
        }

        Log.d(
          TAG,
          "Extracted ${out.size} block(s) (${out.count { it.isImage }} image alt(s))",
        )
        out
      }
    }.getOrElse { error ->
      Log.w(TAG, "Failed to extract PDF text blocks", error)
      emptyList()
    }
  }

  private data class StructureFigure(val pageIndex: Int, val alt: String)

  private data class ImagePlacement(
    val left: Float,
    val right: Float,
    /** PDF y-up coordinates. */
    val bottom: Float,
    val top: Float,
  )

  private fun collectStructureFigures(document: PDDocument, pageCount: Int): List<StructureFigure> {
    val root = document.documentCatalog.structureTreeRoot ?: return emptyList()
    val out = ArrayList<StructureFigure>()
    val kids = root.kids ?: return emptyList()
    for (kid in kids) {
      walkStructure(kid, document, pageCount, out)
    }
    return out
  }

  private fun walkStructure(
    node: Any?,
    document: PDDocument,
    pageCount: Int,
    out: MutableList<StructureFigure>,
  ) {
    when (node) {
      is PDStructureElement -> {
        val type = node.structureType.orEmpty()
        val isFigure =
          type.equals("Figure", ignoreCase = true) ||
            type.equals("Formula", ignoreCase = true) ||
            type.equals("Image", ignoreCase = true)
        if (isFigure) {
          val alt =
            sequenceOf(node.alternateDescription, node.actualText, node.title)
              .mapNotNull { it?.trim() }
              .firstOrNull { it.isNotEmpty() }
              .orEmpty()
              .ifEmpty { "Image" }
          val pageIndex = pageIndexOf(document, node.page).takeIf { it in 0 until pageCount } ?: 0
          out.add(StructureFigure(pageIndex, alt))
        }
        for (kid in node.kids.orEmpty()) {
          walkStructure(kid, document, pageCount, out)
        }
      }
      is PDStructureNode -> {
        for (kid in node.kids.orEmpty()) {
          walkStructure(kid, document, pageCount, out)
        }
      }
    }
  }

  private fun pageIndexOf(document: PDDocument, page: PDPage?): Int {
    if (page == null) return -1
    val target = page.cosObject
    for (i in 0 until document.numberOfPages) {
      if (document.getPage(i).cosObject === target || document.getPage(i).cosObject == target) {
        return i
      }
    }
    return -1
  }

  private fun collectImagePlacements(page: PDPage): List<ImagePlacement> {
    return runCatching {
      val collector = ImagePlacementCollector(page)
      collector.processPage(page)
      collector.placements
    }.getOrElse {
      Log.w(TAG, "Image placement scan failed", it)
      emptyList()
    }
  }

  private fun collectMarkedContentImageAlts(page: PDPage): List<String> {
    return runCatching {
      val extractor = PDFMarkedContentExtractor()
      extractor.processPage(page)
      val out = ArrayList<String>()
      for (mc in extractor.markedContents) {
        collectMarkedAlts(mc, out)
      }
      out
    }.getOrElse {
      Log.w(TAG, "Marked-content alt scan failed", it)
      emptyList()
    }
  }

  private fun collectMarkedAlts(mc: PDMarkedContent, out: MutableList<String>) {
    val tag = mc.tag.orEmpty()
    val alt =
      sequenceOf(mc.alternateDescription, mc.actualText)
        .mapNotNull { it?.trim() }
        .firstOrNull { it.isNotEmpty() }
        .orEmpty()
    val hasImage =
      mc.contents.any { child ->
        child is PDImageXObject || child is PDImage || (child is PDXObject && child is PDImageXObject)
      } ||
        tag.equals("Figure", ignoreCase = true) ||
        tag.equals("Image", ignoreCase = true)

    if (alt.isNotEmpty() && (hasImage || tag.equals("Figure", ignoreCase = true))) {
      out.add(alt)
    } else if (hasImage && alt.isEmpty() && tag.equals("Figure", ignoreCase = true)) {
      out.add("Image")
    }

    for (child in mc.contents) {
      if (child is PDMarkedContent) {
        collectMarkedAlts(child, out)
      }
    }
  }

  private fun toBitmapBounds(
    left: Float,
    right: Float,
    topYDown: Float,
    bottomYDown: Float,
    pdfH: Float,
    scaleX: Float,
    scaleY: Float,
    pageBitmapWidth: Int,
    bitmapH: Float,
    yUp: Boolean,
  ): RectF {
    val l = min(left, right) * scaleX
    val r = max(left, right) * scaleX
    val top: Float
    val bottom: Float
    if (yUp) {
      // PDF y-up → bitmap y-down
      val pdfBottom = min(topYDown, bottomYDown)
      val pdfTop = max(topYDown, bottomYDown)
      top = (pdfH - pdfTop) * scaleY
      bottom = (pdfH - pdfBottom) * scaleY
    } else {
      top = min(topYDown, bottomYDown) * scaleY
      bottom = max(topYDown, bottomYDown) * scaleY
    }
    val bounds =
      RectF(
        l.coerceIn(0f, pageBitmapWidth.toFloat()),
        min(top, bottom).coerceIn(0f, bitmapH),
        r.coerceIn(0f, pageBitmapWidth.toFloat()),
        max(top, bottom).coerceIn(0f, bitmapH),
      )
    if (bounds.height() < 1f) {
      bounds.bottom = (bounds.top + 1f).coerceAtMost(bitmapH)
    }
    if (bounds.width() < 1f) {
      bounds.right =
        (bounds.left + pageBitmapWidth * 0.9f).coerceAtMost(pageBitmapWidth.toFloat())
    }
    return bounds
  }

  private class ImagePlacementCollector(page: PDPage) : PDFGraphicsStreamEngine(page) {
    val placements = ArrayList<ImagePlacement>()

    override fun drawImage(pdImage: PDImage) {
      val ctm = graphicsState.currentTransformationMatrix
      val p0 = ctm.transformPoint(0f, 0f)
      val p1 = ctm.transformPoint(1f, 0f)
      val p2 = ctm.transformPoint(0f, 1f)
      val p3 = ctm.transformPoint(1f, 1f)
      val left = min(min(p0.x, p1.x), min(p2.x, p3.x))
      val right = max(max(p0.x, p1.x), max(p2.x, p3.x))
      val bottom = min(min(p0.y, p1.y), min(p2.y, p3.y))
      val top = max(max(p0.y, p1.y), max(p2.y, p3.y))
      if (right - left < 1f || top - bottom < 1f) return
      placements.add(ImagePlacement(left, right, bottom, top))
    }

    override fun appendRectangle(p0: PointF, p1: PointF, p2: PointF, p3: PointF) = Unit

    override fun clip(windingRule: Path.FillType) = Unit

    override fun moveTo(x: Float, y: Float) = Unit

    override fun lineTo(x: Float, y: Float) = Unit

    override fun curveTo(
      x1: Float,
      y1: Float,
      x2: Float,
      y2: Float,
      x3: Float,
      y3: Float,
    ) = Unit

    override fun getCurrentPoint(): PointF = PointF(0f, 0f)

    override fun closePath() = Unit

    override fun endPath() = Unit

    override fun strokePath() = Unit

    override fun fillPath(windingRule: Path.FillType) = Unit

    override fun fillAndStrokePath(windingRule: Path.FillType) = Unit

    override fun shadingFill(shadingName: COSName) = Unit
  }

  private val numberedHeading =
    Regex("""^\d+(\.\d+)*\.\s+\S+""")
  private val bulletLine =
    Regex("""^([-*•●▪‣]|[a-zçğıöşü]\))\s+\S+""", RegexOption.IGNORE_CASE)
  private val sentenceEnd = Regex("""[.!?…]["”']?\s*$""")

  /**
   * Build paragraph blocks when glyph positions are unavailable.
   *
   * PDF extractors insert soft wraps as single newlines; blank lines are unreliable
   * (PDFBox often omits them). Merge soft-wrapped lines, and split on blank lines,
   * list markers, sentence boundaries after a short line, or heading clusters.
   */
  private fun blocksFromPlainText(
    plain: String,
    pageIndex: Int,
    pageBitmapWidth: Int,
    bitmapH: Float,
  ): List<PdfTextBlock> {
    data class Para(val text: String, val lineCount: Int)

    val lines =
      plain
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .split('\n')
        .map { it.trim() }

    if (lines.all { it.isEmpty() }) return emptyList()

    val medianLen =
      medianFloat(
        lines.mapNotNull { line -> line.length.toFloat().takeIf { line.isNotEmpty() } },
        40f,
      )

    val groups = ArrayList<ArrayList<String>>()
    var current = ArrayList<String>()

    fun flushGroup() {
      if (current.isNotEmpty()) {
        groups.add(current)
        current = ArrayList()
      }
    }

    for (line in lines) {
      if (line.isEmpty()) {
        flushGroup()
        continue
      }
      if (current.isNotEmpty() && !shouldSoftWrap(current.last(), line, medianLen, largeGap = false)) {
        flushGroup()
      }
      current.add(line)
    }
    flushGroup()

    val paragraphs =
      groups.mapNotNull { group ->
        val text = group.joinToString(" ") { it.trim() }.replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) null else Para(text, group.size.coerceAtLeast(1))
      }
    if (paragraphs.isEmpty()) return emptyList()

    val marginX = pageBitmapWidth * 0.06f
    val topMargin = bitmapH * 0.035f
    val bottomMargin = bitmapH * 0.03f
    val usable = (bitmapH - topMargin - bottomMargin).coerceAtLeast(48f)
    val totalLines = paragraphs.sumOf { it.lineCount }.coerceAtLeast(1)
    val unit = usable / totalLines

    var cursor = topMargin
    return paragraphs.map { para ->
      val height = (para.lineCount * unit).coerceIn(28f, usable)
      val top = cursor
      val bottom = (top + height).coerceAtMost(bitmapH)
      cursor = bottom + unit * 0.15f
      PdfTextBlock(
        pageIndex = pageIndex,
        text = para.text,
        boundsInPage =
          RectF(
            marginX,
            top.coerceIn(0f, bitmapH - 1f),
            pageBitmapWidth - marginX,
            bottom.coerceIn(1f, bitmapH),
          ),
        isImage = false,
      )
    }
  }

  private data class Glyph(
    val text: String,
    val left: Float,
    val right: Float,
    val bottom: Float,
    val top: Float,
  )

  private data class Paragraph(
    val text: String,
    val left: Float,
    val right: Float,
    val bottom: Float,
    val top: Float,
  )

  private class CollectingStripper : PDFTextStripper() {
    val glyphs = ArrayList<Glyph>()

    override fun writeString(text: String, textPositions: List<TextPosition>) {
      if (text.isBlank() || textPositions.isEmpty()) return
      for (pos in textPositions) {
        val t = pos.unicode ?: continue
        if (t.isBlank()) continue
        val x = pos.xDirAdj
        val w = pos.widthDirAdj
        val y = pos.yDirAdj
        val h = abs(pos.heightDir).coerceAtLeast(1f)
        val minY = y - h
        val maxY = y
        glyphs.add(
          Glyph(
            text = t,
            left = x,
            right = x + w,
            bottom = minY,
            top = maxY,
          )
        )
      }
    }
  }

  private data class GlyphLine(
    val text: String,
    val left: Float,
    val right: Float,
    val bottom: Float,
    val top: Float,
    val baseline: Float,
  )

  private fun glyphsToLines(glyphs: List<Glyph>): List<GlyphLine> {
    if (glyphs.isEmpty()) return emptyList()

    data class Acc(
      val text: StringBuilder = StringBuilder(),
      var left: Float = Float.POSITIVE_INFINITY,
      var right: Float = Float.NEGATIVE_INFINITY,
      var bottom: Float = Float.POSITIVE_INFINITY,
      var top: Float = Float.NEGATIVE_INFINITY,
      var baseline: Float = 0f,
    )

    fun Acc.toLineOrNull(): GlyphLine? {
      val text = text.toString().replace(Regex("\\s+"), " ").trim()
      if (text.isEmpty()) return null
      return GlyphLine(text, left, right, bottom, top, baseline)
    }

    val lines = ArrayList<GlyphLine>()
    var current: Acc? = null
    var lastRight = Float.NEGATIVE_INFINITY

    fun flush() {
      current?.toLineOrNull()?.let { lines.add(it) }
      current = null
      lastRight = Float.NEGATIVE_INFINITY
    }

    for (g in glyphs) {
      val baseline = g.bottom
      val active = current
      val newBaseline =
        active == null || abs(active.baseline - baseline) > LINE_Y_TOLERANCE_PT
      // Large X jump on the same baseline → new table cell / column.
      val newColumn =
        active != null &&
          !newBaseline &&
          active.text.isNotEmpty() &&
          g.left - lastRight > COLUMN_GAP_PT
      if (newBaseline || newColumn) {
        flush()
        current = Acc(baseline = baseline)
      }
      val cell = current!!
      if (cell.text.isNotEmpty() && g.left - lastRight > 1.5f) {
        cell.text.append(' ')
      }
      cell.text.append(g.text)
      cell.left = min(cell.left, g.left)
      cell.right = max(cell.right, g.right)
      cell.bottom = min(cell.bottom, g.bottom)
      cell.top = max(cell.top, g.top)
      lastRight = g.right
    }
    flush()

    return lines.sortedWith(compareBy({ it.baseline }, { it.left }))
  }

  private fun endsSentence(line: String): Boolean = sentenceEnd.containsMatchIn(line.trimEnd())

  private fun startsLowercase(line: String): Boolean {
    for (ch in line) {
      if (ch.isLetter()) return ch.isLowerCase()
      if (ch.isDigit()) return false
    }
    return false
  }

  private fun isListOrHeading(line: String): Boolean {
    val t = line.trimStart()
    return numberedHeading.containsMatchIn(t) ||
      bulletLine.containsMatchIn(t) ||
      t.startsWith("-") ||
      t.startsWith("–") ||
      t.startsWith("—") ||
      t.startsWith("•") ||
      t.startsWith("●") ||
      t.startsWith("▪")
  }

  private fun mostlyUppercase(line: String): Boolean {
    val letters = line.filter { it.isLetter() }
    if (letters.isEmpty()) return false
    return letters.count { it.isUpperCase() } >= letters.length * 0.7f
  }

  private fun medianFloat(values: List<Float>, fallback: Float): Float {
    if (values.isEmpty()) return fallback
    val sorted = values.sorted()
    val mid = sorted.size / 2
    return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2f else sorted[mid]
  }

  /**
   * Soft-wrap detection shared by glyph and plain-text paths.
   * [largeGap] is true when vertical spacing looks like a blank line.
   */
  private fun shouldSoftWrap(
    prev: String,
    next: String,
    medianLen: Float,
    largeGap: Boolean,
  ): Boolean {
    if (isListOrHeading(next)) return false

    val midSentence = !endsSentence(prev) && startsLowercase(next)
    // Only keep close title stacks together — not across blank-line gaps
    // (e.g. signature vs "İŞLENEN VERİ KATEGORİLERİ").
    val titleCluster =
      !largeGap &&
        !endsSentence(prev) &&
        !prev.endsWith(',') &&
        !isListOrHeading(prev) &&
        prev.length < medianLen * 0.75f &&
        next.length < medianLen * 0.75f &&
        (mostlyUppercase(prev) || mostlyUppercase(next) || prev.length < medianLen * 0.55f)

    if (largeGap && !midSentence) return false

    // New all-caps section after a salutation / finished line (not a title stack).
    if (
      !titleCluster &&
        mostlyUppercase(next) &&
        next.length >= 12 &&
        (prev.endsWith(',') || endsSentence(prev) || mostlyUppercase(prev) && largeGap)
    ) {
      return false
    }

    if (midSentence) return true
    // Trailing comma on a short line is often a salutation ("SAYGILARIMIZLA,"),
    // not a soft-wrapped paragraph.
    if (
      (prev.endsWith(',') || prev.endsWith(';')) &&
        prev.length >= medianLen * 0.75f
    ) {
      return true
    }
    if (prev.endsWith('-') || prev.endsWith('–')) return true

    // Short heading / title line → longer capitalised body (even when the page
    // median length is skewed by table cells).
    if (
      !endsSentence(prev) &&
        !startsLowercase(next) &&
        prev.length <= 48 &&
        next.length > prev.length
    ) {
      return false
    }

    val nextIsLongBody = next.length >= medianLen * 0.75f && !startsLowercase(next)
    if (
      nextIsLongBody &&
        (mostlyUppercase(prev) || prev.length < medianLen * 0.7f) &&
        !endsSentence(prev)
    ) {
      return false
    }

    if (!endsSentence(prev) && prev.length >= medianLen * 0.75f) return true
    if (titleCluster) return true
    return false
  }

  /**
   * Column anchors from multi-cell rows. Supports 2+ columns; nearby lefts that
   * belong to the same column (label width variance) are merged first.
   */
  private fun detectColumnLefts(lines: List<GlyphLine>): List<Float> {
    if (lines.size < 4) return emptyList()
    val multiColLefts =
      lines
        .groupBy { (it.baseline / LINE_Y_TOLERANCE_PT).toInt() }
        .filter { (_, group) -> group.size >= 2 }
        .flatMap { (_, group) -> group.map { it.left } }
        .sorted()
    if (multiColLefts.size < 2) return emptyList()

    val clusters = ArrayList<Float>()
    val clusterTol = max(COLUMN_GAP_PT * 1.75f, 36f)
    for (left in multiColLefts) {
      val anchor = clusters.lastOrNull()
      if (anchor == null || left - anchor > clusterTol) {
        clusters.add(left)
      }
    }
    if (clusters.size < 2) return emptyList()

    // Keep only anchors separated by a real column gap.
    val columns = ArrayList<Float>()
    columns.add(clusters[0])
    for (i in 1 until clusters.size) {
      if (clusters[i] - columns.last() >= COLUMN_GAP_PT) {
        columns.add(clusters[i])
      }
    }
    return if (columns.size >= 2) columns else emptyList()
  }

  private fun columnIndex(left: Float, columnLefts: List<Float>): Int {
    if (columnLefts.isEmpty()) return 0
    if (columnLefts.size == 1) return 0
    for (i in 0 until columnLefts.size - 1) {
      val mid = (columnLefts[i] + columnLefts[i + 1]) / 2f
      if (left < mid) return i
    }
    return columnLefts.lastIndex
  }

  /** True when the rightmost column looks like TOC page numbers, not table values. */
  private fun looksLikeTocPageNumbers(lines: List<GlyphLine>, columnLefts: List<Float>): Boolean {
    if (columnLefts.size < 2) return false
    val right = columnLefts.lastIndex
    val rightCells = lines.filter { columnIndex(it.left, columnLefts) == right }
    if (rightCells.size < 3) return false
    val pageNum = Regex("""^\d{1,4}$""")
    val hits = rightCells.count { pageNum.matches(it.text.trim()) }
    return hits >= rightCells.size * 0.5f
  }

  /**
   * Build one reading node per table row: "Category: value…", absorbing wrapped value lines.
   */
  private fun groupTableRows(
    lines: List<GlyphLine>,
    columnLefts: List<Float>,
    paragraphBreakGap: Float,
  ): List<Paragraph> {
    data class Row(
      val cells: ArrayList<String> = ArrayList(),
      var left: Float = Float.POSITIVE_INFINITY,
      var right: Float = Float.NEGATIVE_INFINITY,
      var bottom: Float = Float.POSITIVE_INFINITY,
      var top: Float = Float.NEGATIVE_INFINITY,
      var baseline: Float = 0f,
    )

    val out = ArrayList<Paragraph>()
    var current: Row? = null

    fun flushRow() {
      val row = current ?: return
      val cells = row.cells.map { it.trim() }.filter { it.isNotEmpty() }
      // 2-col → "Label: value"; 3+ col → comma-separated cells.
      val sep = if (cells.size > 2) ", " else ": "
      val text = cells.joinToString(sep).replace(Regex("\\s+"), " ").trim()
      if (text.isNotEmpty()) {
        out.add(Paragraph(text, row.left, row.right, row.bottom, row.top))
      }
      current = null
    }

    fun startRow(line: GlyphLine) {
      current =
        Row(baseline = line.baseline).also {
          it.cells.add(line.text)
          it.left = line.left
          it.right = line.right
          it.bottom = line.bottom
          it.top = line.top
        }
    }

    for (line in lines) {
      val col = columnIndex(line.left, columnLefts)
      val row = current
      if (row == null) {
        startRow(line)
        continue
      }

      val sameRow = abs(line.baseline - row.baseline) <= LINE_Y_TOLERANCE_PT
      val spacing = abs(line.baseline - row.baseline)
      val lastCell = row.cells.lastOrNull().orEmpty()
      val clearlyRight = col > 0
      // Wrapped value text sits under the right column — never absorb a left label.
      val continuation =
        !sameRow &&
          clearlyRight &&
          spacing <= paragraphBreakGap * 1.1f &&
          (!endsSentence(lastCell) || lastCell.endsWith(','))

      when {
        sameRow -> {
          if (col >= row.cells.size) {
            while (row.cells.size < col) row.cells.add("")
            row.cells.add(line.text)
          } else if (col == row.cells.size - 1) {
            row.cells[col] = (row.cells[col] + " " + line.text).trim()
          } else if (col > 0) {
            row.cells.add(line.text)
          } else {
            // New left-cell on nearly the same baseline → next row.
            flushRow()
            startRow(line)
            continue
          }
          row.left = min(row.left, line.left)
          row.right = max(row.right, line.right)
          row.bottom = min(row.bottom, line.bottom)
          row.top = max(row.top, line.top)
        }
        continuation -> {
          val idx = row.cells.lastIndex.coerceAtLeast(0)
          row.cells[idx] = (row.cells[idx] + " " + line.text).trim()
          row.left = min(row.left, line.left)
          row.right = max(row.right, line.right)
          row.bottom = min(row.bottom, line.bottom)
          row.top = max(row.top, line.top)
        }
        else -> {
          flushRow()
          startRow(line)
        }
      }
    }
    flushRow()
    return out
  }

  private fun groupIntoParagraphs(glyphs: List<Glyph>): List<Paragraph> {
    val lines = glyphsToLines(glyphs)
    if (lines.isEmpty()) return emptyList()

    val medianLen = medianFloat(lines.map { it.text.length.toFloat() }, 40f)
    val spacings =
      lines.zipWithNext().map { (a, b) -> abs(b.baseline - a.baseline) }.filter { it > 0.5f }
    val medianSpacing = medianFloat(spacings, PARAGRAPH_GAP_PT + 12f)
    val paragraphBreakGap = max(PARAGRAPH_GAP_PT, medianSpacing * 1.55f)
    val columnLefts = detectColumnLefts(lines)

    // True tables: several rows that span from the leftmost to rightmost column.
    // Avoids false positives from body text sharing a baseline with text inside a
    // side figure / screenshot.
    val rowsByBaseline =
      lines.groupBy { (it.baseline / LINE_Y_TOLERANCE_PT).toInt() }
    val fullTableRows =
      rowsByBaseline.count { (_, group) ->
        if (group.size < 2) return@count false
        val cols = group.map { columnIndex(it.left, columnLefts) }.toSet()
        cols.contains(0) && cols.contains(columnLefts.lastIndex)
      }
    if (
      columnLefts.size in 2..4 &&
        fullTableRows >= 2 &&
        !looksLikeTocPageNumbers(lines, columnLefts)
    ) {
      // First non-left cell that shares a baseline with a left-column cell
      // (skips centered all-caps titles like "İŞLENEN VERİ KATEGORİLERİ").
      val firstRightIdx =
        lines
          .indexOfFirst { line ->
            columnIndex(line.left, columnLefts) > 0 &&
              lines.any {
                abs(it.baseline - line.baseline) <= LINE_Y_TOLERANCE_PT &&
                  columnIndex(it.left, columnLefts) == 0
              }
          }
          .takeIf { it >= 0 }
          ?: lines.size
      var tableStart = firstRightIdx
      if (firstRightIdx > 0) {
        val prev = lines[firstRightIdx - 1]
        val firstRight = lines[firstRightIdx]
        if (abs(prev.baseline - firstRight.baseline) <= LINE_Y_TOLERANCE_PT) {
          tableStart = firstRightIdx - 1
        }
      }

      val proseLines = lines.subList(0, tableStart)
      val tableLines = lines.subList(tableStart, lines.size)
      val out = ArrayList<Paragraph>()
      if (proseLines.isNotEmpty()) {
        out.addAll(groupProseLines(proseLines, medianLen, paragraphBreakGap))
      }
      out.addAll(groupTableRows(tableLines, columnLefts, paragraphBreakGap))
      return out
    }

    return groupProseLines(lines, medianLen, paragraphBreakGap)
  }

  private fun groupProseLines(
    lines: List<GlyphLine>,
    medianLen: Float,
    paragraphBreakGap: Float,
  ): List<Paragraph> {
    if (lines.isEmpty()) return emptyList()

    val paragraphs = ArrayList<Paragraph>()
    var buf = StringBuilder(lines[0].text)
    var left = lines[0].left
    var right = lines[0].right
    var bottom = lines[0].bottom
    var top = lines[0].top

    fun flush() {
      val t = buf.toString().replace(Regex("\\s+"), " ").trim()
      if (t.isNotEmpty()) {
        paragraphs.add(Paragraph(t, left, right, bottom, top))
      }
    }

    for (i in 1 until lines.size) {
      val prev = lines[i - 1]
      val next = lines[i]
      val spacing = abs(next.baseline - prev.baseline)
      val largeGap = spacing > paragraphBreakGap
      if (!shouldSoftWrap(prev.text, next.text, medianLen, largeGap)) {
        flush()
        buf = StringBuilder(next.text)
        left = next.left
        right = next.right
        bottom = next.bottom
        top = next.top
      } else {
        buf.append(' ').append(next.text)
        left = min(left, next.left)
        right = max(right, next.right)
        bottom = min(bottom, next.bottom)
        top = max(top, next.top)
      }
    }
    flush()
    return paragraphs
  }
}

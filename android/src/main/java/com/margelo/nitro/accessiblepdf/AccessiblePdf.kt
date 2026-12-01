package com.margelo.nitro.accessiblepdf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Log
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.OverScroller
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeProviderCompat
import com.facebook.proguard.annotations.DoNotStrip
import com.facebook.react.uimanager.ThemedReactContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.cert.CertPathValidatorException
import java.util.concurrent.Executors
import javax.net.ssl.SSLHandshakeException
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Draws PDF page bitmaps in a plain View (not a ViewGroup).
 * React Native Fabric can clear ViewGroup children; drawing here avoids that.
 *
 * Accessible PDFs start in a gateway mode ("double tap to read"), then expose
 * per-paragraph virtual accessibility nodes so TalkBack can move through the text.
 */
private class PdfPagesView(context: android.content.Context) : View(context) {
  private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
  private val scroller = OverScroller(context)
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private var velocityTracker: VelocityTracker? = null
  private var lastY = 0f
  private var dragging = false
  private var scrollOffset = 0
  private var contentHeight = 0
  private var pages: List<Bitmap> = emptyList()
  private var pageHeights: IntArray = IntArray(0)
  private var textBlocks: List<PdfTextBlock> = emptyList()
  private var documentTitle: String = defaultEnMessages().fallbackTitle
  private var documentAccessible: Boolean = false
  private var readingMode: Boolean = false
  /** Virtual node currently holding TalkBack accessibility focus, or HOST_VIEW_ID. */
  private var a11yFocusedVirtualId: Int = AccessibilityNodeProviderCompat.HOST_VIEW_ID
  private var lastEmittedPage: Int = -1
  private var readingDelegate: ReadingModeDelegate? = null
  var messages: AccessiblePdfMessages = defaultEnMessages()
  var onVisiblePageChanged: ((page: Int, numberOfPages: Int) -> Unit)? = null

  fun setPages(
    bitmaps: List<Bitmap>,
    heights: IntArray,
    blocks: List<PdfTextBlock> = emptyList(),
  ) {
    pages.forEach { if (!it.isRecycled) it.recycle() }
    pages = bitmaps
    pageHeights = heights
    textBlocks = blocks
    contentHeight = heights.sum()
    scrollOffset = 0
    scroller.forceFinished(true)
    readingMode = false
    a11yFocusedVirtualId = AccessibilityNodeProviderCompat.HOST_VIEW_ID
    lastEmittedPage = -1
    requestLayout()
    invalidate()
    emitVisiblePage()
    refreshAccessibility(notifyTreeChanged = true)
  }

  fun clearPages() {
    setPages(emptyList(), IntArray(0), emptyList())
  }

  fun configureAccessibility(isAccessible: Boolean, title: String) {
    documentAccessible = isAccessible
    documentTitle = title.ifBlank { messages.fallbackTitle }
    readingMode = false
    a11yFocusedVirtualId = AccessibilityNodeProviderCompat.HOST_VIEW_ID
    refreshAccessibility(notifyTreeChanged = true)
  }

  fun applyMessages(next: AccessiblePdfMessages) {
    messages = next
    if (documentTitle == defaultEnMessages().fallbackTitle || documentTitle.isBlank()) {
      documentTitle = next.fallbackTitle
    }
    refreshAccessibility(notifyTreeChanged = true)
  }

  private fun refreshAccessibility(notifyTreeChanged: Boolean) {
    ViewCompat.setImportantForAccessibility(this, ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_YES)
    readingDelegate = null
    if (!documentAccessible || pages.isEmpty()) {
      isClickable = false
      setOnClickListener(null)
      contentDescription =
        if (pages.isEmpty()) {
          documentTitle
        } else {
          formatTemplate(messages.notAccessibleLabel, mapOf("title" to documentTitle))
        }
      ViewCompat.setAccessibilityDelegate(this, null)
      if (notifyTreeChanged) {
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
      }
      return
    }

    if (!readingMode) {
      isClickable = true
      contentDescription =
        formatTemplate(messages.accessibleLabel, mapOf("title" to documentTitle))
      setOnClickListener {
        enterReadingMode()
      }
      ViewCompat.setAccessibilityDelegate(
        this,
        object : AccessibilityDelegateCompat() {
          override fun performAccessibilityAction(
            host: View,
            action: Int,
            args: Bundle?,
          ): Boolean {
            if (action == AccessibilityNodeInfoCompat.ACTION_CLICK) {
              enterReadingMode()
              return true
            }
            return super.performAccessibilityAction(host, action, args)
          }

          override fun onInitializeAccessibilityNodeInfo(
            host: View,
            info: AccessibilityNodeInfoCompat,
          ) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.isClickable = true
            info.isFocusable = true
            info.className = "android.widget.Button"
            info.contentDescription =
              formatTemplate(messages.accessibleLabel, mapOf("title" to documentTitle))
            info.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
          }
        },
      )
      if (notifyTreeChanged) {
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
      }
    } else {
      isClickable = false
      setOnClickListener(null)
      // Host stays non-focusable; virtual text nodes own TalkBack focus/speech.
      contentDescription = null
      importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
      val delegate = ReadingModeDelegate()
      readingDelegate = delegate
      ViewCompat.setAccessibilityDelegate(this, delegate)
      // Do NOT broadcast WINDOW_CONTENT_CHANGED here — TalkBack would jump to Back.
    }
  }

  private fun readingNodeCount(): Int =
    if (textBlocks.isNotEmpty()) textBlocks.size else pageHeights.size

  private fun enterReadingMode() {
    if (readingMode || pages.isEmpty()) return
    // Bring page 1 on-screen before the provider swap so virtual bounds are valid.
    scrollToPage(0)
    readingMode = true
    // Keep TalkBack on this view: swap to virtual nodes without a window-level reset.
    refreshAccessibility(notifyTreeChanged = false)
    // Focus first paragraph/page after the provider is attached. Delayed retries let
    // TalkBack finish the host click before we claim virtual focus.
    val claimFocus = Runnable { focusVirtualNode(0) }
    post(claimFocus)
    postDelayed(claimFocus, 80L)
    postDelayed(claimFocus, 250L)
  }

  private fun focusVirtualNode(index: Int): Boolean {
    if (index !in 0 until readingNodeCount()) return false
    return readingDelegate?.provider?.performAction(
      index,
      AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS,
      null,
    ) == true
  }

  private fun densityPx(dp: Float): Int =
    (dp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

  /** Hit-test reading nodes under a point in view coordinates. */
  private fun virtualViewAt(x: Int, y: Int): Int {
    val count = readingNodeCount()
    var best = -1
    var bestArea = Int.MAX_VALUE
    for (i in 0 until count) {
      val bounds = readingNodeBoundsInParent(i, forHitTest = true)
      if (!bounds.contains(x, y)) continue
      // Prefer the smallest containing node (paragraph over page fallback).
      val area = bounds.width().coerceAtLeast(1) * bounds.height().coerceAtLeast(1)
      if (area < bestArea) {
        bestArea = area
        best = i
      }
    }
    return best
  }

  private fun isTouchExplorationEnabled(): Boolean {
    val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
    return am.isEnabled && am.isTouchExplorationEnabled
  }

  private fun sendVirtualEvent(virtualViewId: Int, eventType: Int, description: CharSequence?) {
    if (parent == null) return
    val event = AccessibilityEvent.obtain(eventType)
    event.packageName = context.packageName
    event.className = javaClass.name
    event.isEnabled = true
    if (!description.isNullOrBlank()) {
      event.contentDescription = description
      event.text.add(description)
    }
    event.setSource(this, virtualViewId)
    parent.requestSendAccessibilityEvent(this, event)
  }

  private fun scrollToPage(index: Int) {
    if (index !in pageHeights.indices) return
    var offset = 0
    for (i in 0 until index) {
      offset += pageHeights[i]
    }
    scrollOffset = clampScroll(offset)
    invalidate()
    emitVisiblePage()
  }

  private fun pageOffsetY(pageIndex: Int): Int {
    var y = 0
    for (i in 0 until pageIndex) {
      y += pageHeights[i]
    }
    return y
  }

  private fun scrollToReadingNode(index: Int) {
    if (textBlocks.isNotEmpty()) {
      if (index !in textBlocks.indices) return
      val block = textBlocks[index]
      val absoluteTop = pageOffsetY(block.pageIndex) + block.boundsInPage.top.toInt()
      val absoluteBottom = pageOffsetY(block.pageIndex) + block.boundsInPage.bottom.toInt()
      // Only scroll when the block is outside the visible viewport.
      val viewTop = scrollOffset
      val viewBottom = scrollOffset + height
      if (absoluteTop >= viewTop && absoluteBottom <= viewBottom) {
        invalidate()
        return
      }
      scrollOffset = clampScroll(absoluteTop - height / 5)
      invalidate()
      emitVisiblePage()
      return
    }
    scrollToPage(index)
  }

  private fun readingNodeDescription(index: Int): String {
    val pageCount = pageHeights.size.toString()
    if (textBlocks.isNotEmpty()) {
      val block = textBlocks[index]
      val body =
        if (block.isImage) {
          val alt = block.text.trim()
          when {
            alt.isEmpty() ||
              alt.equals("Image", ignoreCase = true) ||
              alt.equals(messages.imageFallback, ignoreCase = true) ->
              messages.imageFallback
            alt.startsWith("Image", ignoreCase = true) ||
              alt.startsWith(messages.imageFallback, ignoreCase = true) ->
              alt
            else -> formatTemplate(messages.imageWithAlt, mapOf("alt" to alt))
          }
        } else {
          block.text
        }
      val prefix =
        if (index == 0) {
          formatTemplate(messages.readingModePrefix, mapOf("pageCount" to pageCount)) + " "
        } else {
          ""
        }
      return "$prefix$body"
    }
    return if (index == 0) {
      formatTemplate(messages.readingModePrefix, mapOf("pageCount" to pageCount)) +
        " " +
        formatTemplate(
          messages.pageOf,
          mapOf("page" to "1", "pageCount" to pageCount),
        )
    } else {
      formatTemplate(
        messages.pageOf,
        mapOf("page" to (index + 1).toString(), "pageCount" to pageCount),
      )
    }
  }

  /**
   * Bounds for a reading node in view coordinates.
   * Padded + minimum height so TalkBack's focus ring frames the text instead of
   * painting over a one-line-tall glyph box.
   */
  private fun readingNodeBoundsInParent(index: Int, forHitTest: Boolean = false): Rect {
    val viewW = width.coerceAtLeast(1)
    val viewH = height.coerceAtLeast(1)
    // Horizontal pad for touch targets; keep vertical pad small so dense table
    // rows don't visually merge under TalkBack's focus ring.
    val padX = densityPx(8f)
    val padY = densityPx(3f)
    val minHeight = densityPx(22f)

    var rawTop: Int
    var rawBottom: Int
    var rawLeft: Int
    var rawRight: Int

    if (textBlocks.isNotEmpty()) {
      val block = textBlocks[index]
      val pageTop = pageOffsetY(block.pageIndex) - scrollOffset
      rawTop = pageTop + block.boundsInPage.top.toInt()
      rawBottom = pageTop + block.boundsInPage.bottom.toInt()
      rawLeft = block.boundsInPage.left.toInt()
      rawRight = block.boundsInPage.right.toInt()
    } else {
      val y = pageOffsetY(index) - scrollOffset
      rawTop = y
      rawBottom = y + pageHeights[index]
      rawLeft = 0
      rawRight = viewW
    }

    // Expand so the focus stroke sits around the glyphs, not on top of them.
    rawLeft -= padX
    rawRight += padX
    rawTop -= padY
    rawBottom += padY
    if (rawBottom - rawTop < minHeight) {
      val mid = (rawTop + rawBottom) / 2
      rawTop = mid - minHeight / 2
      rawBottom = rawTop + minHeight
    }

    val top: Int
    val bottom: Int
    if (rawBottom <= 0) {
      // Off-screen above: keep a thin strip for linear nav, skip for hit-testing.
      if (forHitTest) return Rect(0, 0, 0, 0)
      top = 0
      bottom = 1
    } else if (rawTop >= viewH) {
      if (forHitTest) return Rect(0, 0, 0, 0)
      top = viewH - 1
      bottom = viewH
    } else {
      top = rawTop.coerceAtLeast(0)
      bottom = rawBottom.coerceAtMost(viewH).coerceAtLeast(top + 1)
    }
    val left = rawLeft.coerceIn(0, viewW - 1)
    val right = rawRight.coerceIn(left + 1, viewW)
    return Rect(left, top, right, bottom)
  }

  private inner class ReadingModeDelegate : AccessibilityDelegateCompat() {
    val provider =
      object : AccessibilityNodeProviderCompat() {
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfoCompat? {
          val nodeCount = readingNodeCount()
          if (virtualViewId == AccessibilityNodeProviderCompat.HOST_VIEW_ID) {
            val info = AccessibilityNodeInfoCompat.obtain()
            info.setSource(this@PdfPagesView)
            info.className = "android.view.View"
            info.isEnabled = true
            info.isClickable = false
            info.isFocusable = false
            info.isVisibleToUser = true
            info.contentDescription = null
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            info.setBoundsInParent(Rect(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1)))
            info.setBoundsInScreen(
              Rect(loc[0], loc[1], loc[0] + width.coerceAtLeast(1), loc[1] + height.coerceAtLeast(1))
            )
            for (i in 0 until nodeCount) {
              info.addChild(this@PdfPagesView, i)
            }
            return info
          }

          if (virtualViewId !in 0 until nodeCount) return null
          val description = readingNodeDescription(virtualViewId)
          val isImage =
            textBlocks.isNotEmpty() &&
              virtualViewId in textBlocks.indices &&
              textBlocks[virtualViewId].isImage
          val boundsInParent = readingNodeBoundsInParent(virtualViewId)
          val loc = IntArray(2)
          getLocationOnScreen(loc)
          val boundsInScreen =
            Rect(boundsInParent).apply { offset(loc[0], loc[1]) }
          return AccessibilityNodeInfoCompat.obtain().apply {
            setSource(this@PdfPagesView, virtualViewId)
            setParent(this@PdfPagesView)
            // TextView / ImageView: TalkBack reads without "double tap to activate".
            className =
              if (isImage) "android.widget.ImageView" else "android.widget.TextView"
            contentDescription = description
            text = description
            isEnabled = true
            isFocusable = true
            isScreenReaderFocusable = true
            isVisibleToUser = true
            isClickable = false
            isAccessibilityFocused = a11yFocusedVirtualId == virtualViewId
            setBoundsInParent(boundsInParent)
            setBoundsInScreen(boundsInScreen)
            addAction(AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS)
            addAction(AccessibilityNodeInfoCompat.ACTION_CLEAR_ACCESSIBILITY_FOCUS)
            if (virtualViewId > 0) {
              addAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD)
              addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_PREVIOUS_HTML_ELEMENT)
            }
            if (virtualViewId < nodeCount - 1) {
              addAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD)
              addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_NEXT_HTML_ELEMENT)
            }
          }
        }

        override fun performAction(
          virtualViewId: Int,
          action: Int,
          arguments: Bundle?,
        ): Boolean {
          val nodeCount = readingNodeCount()
          when (action) {
            AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS -> {
              if (virtualViewId !in 0 until nodeCount) return false
              if (
                a11yFocusedVirtualId != AccessibilityNodeProviderCompat.HOST_VIEW_ID &&
                  a11yFocusedVirtualId != virtualViewId
              ) {
                sendVirtualEvent(
                  a11yFocusedVirtualId,
                  AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED,
                  null,
                )
              }
              a11yFocusedVirtualId = virtualViewId
              scrollToReadingNode(virtualViewId)
              invalidate()
              sendVirtualEvent(
                virtualViewId,
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED,
                readingNodeDescription(virtualViewId),
              )
              return true
            }
            AccessibilityNodeInfoCompat.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
              if (a11yFocusedVirtualId != virtualViewId) return false
              sendVirtualEvent(
                virtualViewId,
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED,
                null,
              )
              a11yFocusedVirtualId = AccessibilityNodeProviderCompat.HOST_VIEW_ID
              return true
            }
            AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD,
            AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_NEXT_HTML_ELEMENT.id,
            -> {
              val next = virtualViewId + 1
              if (next !in 0 until nodeCount) return false
              return performAction(
                next,
                AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS,
                null,
              )
            }
            AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD,
            AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_PREVIOUS_HTML_ELEMENT.id,
            -> {
              val prev = virtualViewId - 1
              if (prev !in 0 until nodeCount) return false
              return performAction(
                prev,
                AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS,
                null,
              )
            }
          }
          return false
        }
      }

    override fun getAccessibilityNodeProvider(host: View): AccessibilityNodeProviderCompat = provider
  }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    val width = MeasureSpec.getSize(widthMeasureSpec)
    val height = MeasureSpec.getSize(heightMeasureSpec)
    setMeasuredDimension(width, height)
  }

  override fun onDraw(canvas: Canvas) {
    canvas.drawColor(Color.WHITE)
    if (pages.isEmpty()) return

    var y = -scrollOffset
    for (bitmap in pages) {
      if (y + bitmap.height >= 0 && y <= height) {
        canvas.drawBitmap(bitmap, 0f, y.toFloat(), paint)
      }
      y += bitmap.height
      if (y > height) break
    }
  }

  override fun computeScroll() {
    if (scroller.computeScrollOffset()) {
      scrollOffset = scroller.currY
      invalidate()
      emitVisiblePage()
    }
  }

  override fun dispatchHoverEvent(event: MotionEvent): Boolean {
    // TalkBack explore-by-touch arrives as hover events; move a11y focus under the finger.
    if (readingMode && isTouchExplorationEnabled()) {
      when (event.actionMasked) {
        MotionEvent.ACTION_HOVER_ENTER,
        MotionEvent.ACTION_HOVER_MOVE,
        -> {
          val id = virtualViewAt(event.x.toInt(), event.y.toInt())
          if (id >= 0 && id != a11yFocusedVirtualId) {
            focusVirtualNode(id)
          }
          return true
        }
        MotionEvent.ACTION_HOVER_EXIT -> return true
      }
    }
    return super.dispatchHoverEvent(event)
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (pages.isEmpty()) return false
    if (velocityTracker == null) {
      velocityTracker = VelocityTracker.obtain()
    }
    velocityTracker?.addMovement(event)

    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        if (!scroller.isFinished) scroller.abortAnimation()
        lastY = event.y
        dragging = false
        return true
      }
      MotionEvent.ACTION_MOVE -> {
        val dy = lastY - event.y
        if (!dragging && kotlin.math.abs(dy) > touchSlop) {
          dragging = true
          parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (dragging) {
          scrollOffset = clampScroll(scrollOffset + dy.toInt())
          lastY = event.y
          invalidate()
          emitVisiblePage()
        }
        return true
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        val wasDragging = dragging
        if (wasDragging) {
          velocityTracker?.computeCurrentVelocity(1000)
          val velocityY = -(velocityTracker?.yVelocity ?: 0f).toInt()
          scroller.fling(
            0,
            scrollOffset,
            0,
            velocityY,
            0,
            0,
            0,
            maxScroll()
          )
          invalidate()
        }
        velocityTracker?.recycle()
        velocityTracker = null
        dragging = false
        parent?.requestDisallowInterceptTouchEvent(false)
        if (event.actionMasked == MotionEvent.ACTION_UP && !wasDragging) {
          when {
            // Gateway tap → reading mode.
            documentAccessible && !readingMode -> performClick()
            // Reading mode: tap a paragraph to move TalkBack / a11y focus there.
            readingMode -> {
              val id = virtualViewAt(event.x.toInt(), event.y.toInt())
              if (id >= 0) {
                focusVirtualNode(id)
              }
            }
          }
        }
        return true
      }
    }
    return super.onTouchEvent(event)
  }

  private fun maxScroll(): Int = max(0, contentHeight - height)

  private fun clampScroll(value: Int): Int = value.coerceIn(0, maxScroll())

  private fun emitVisiblePage() {
    if (pageHeights.isEmpty()) return
    val anchor = scrollOffset + height / 3
    var offset = 0
    var page = 1
    for (i in pageHeights.indices) {
      val next = offset + pageHeights[i]
      if (anchor < next || i == pageHeights.lastIndex) {
        page = i + 1
        break
      }
      offset = next
    }
    if (page == lastEmittedPage) return
    lastEmittedPage = page
    onVisiblePageChanged?.invoke(page, pageHeights.size)
  }
}

@DoNotStrip
class HybridAccessiblePdf(val context: ThemedReactContext) : HybridAccessiblePdfSpec() {

  private val pdfView = PdfPagesView(context)
  private val executor = Executors.newSingleThreadExecutor()
  private var loadGeneration = 0
  private var pageCount = 0
  private var renderer: PdfRenderer? = null
  private var fileDescriptor: ParcelFileDescriptor? = null
  private var tempFile: File? = null
  /** Readable PDF path used for paragraph text extraction (may equal tempFile). */
  private var pdfFile: File? = null
  private var pendingRerender = false
  private var lastAccessible: Boolean = false
  private var lastTitle: String = defaultEnMessages().fallbackTitle

  override val view: View = pdfView

  private var _source: PdfSource = PdfSource(uri = null, base64 = null)
  override var source: PdfSource
    get() = _source
    set(value) {
      _source = value
      scheduleLoad()
    }

  private var _messages: AccessiblePdfMessages = defaultEnMessages()
  override var messages: AccessiblePdfMessages
    get() = _messages
    set(value) {
      _messages = value
      pdfView.applyMessages(value)
    }

  override var onPageChanged: ((page: Double, numberOfPages: Double) -> Unit)? = null
  override var onError: ((error: PdfError) -> Unit)? = null
  override var onAccessibilityChanged: ((isAccessible: Boolean) -> Unit)? = null

  init {
    PdfTextBlocks.ensureInitialized(context)
    pdfView.setBackgroundColor(Color.WHITE)
    pdfView.messages = _messages
    pdfView.onVisiblePageChanged = { page, numberOfPages ->
      onPageChanged?.invoke(page.toDouble(), numberOfPages.toDouble())
    }
    pdfView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
      val widthChanged = (right - left) != (oldRight - oldLeft)
      if (widthChanged && renderer != null && pendingRerender) {
        pendingRerender = false
        runCatching { renderer?.let { renderAllPages(it) } }
          .onFailure { error ->
            Log.e(TAG, "Failed to render PDF pages", error)
            onError?.invoke(
              PdfError(
                message = error.message ?: messages.errorRenderFailed,
                code = "RENDER_FAILED",
              )
            )
          }
      }
    }
    applyScreenReaderPolicy(false, messages.fallbackTitle)
  }

  private fun scheduleLoad() {
    loadGeneration += 1
    val generation = loadGeneration

    executor.execute {
      val result = runCatching { resolveAndOpen() }
      pdfView.post {
        if (generation != loadGeneration) {
          result.getOrNull()?.closeQuietly()
          return@post
        }

        result.fold(
          onSuccess = { opened ->
            closeRenderer()
            renderer = opened.renderer
            fileDescriptor = opened.descriptor
            tempFile = opened.tempFile
            pdfFile = opened.file
            lastTitle = opened.title
            lastAccessible = opened.isAccessible
            if (pdfView.width <= 0) {
              pendingRerender = true
              Log.d(TAG, "PDF opened (${opened.renderer.pageCount} pages); waiting for layout")
            } else {
              runCatching { renderAllPages(opened.renderer) }
                .onFailure { error ->
                  Log.e(TAG, "Failed to render PDF pages", error)
                  onError?.invoke(
                    PdfError(
                      message = error.message ?: messages.errorRenderFailed,
                      code = "RENDER_FAILED",
                    )
                  )
                }
            }
          },
          onFailure = { error ->
            closeRenderer()
            pdfView.clearPages()
            pageCount = 0
            applyScreenReaderPolicy(false, messages.fallbackTitle)
            val mapped = mapOpenError(error)
            Log.e(TAG, "Failed to open PDF: ${mapped.message}", error)
            onError?.invoke(mapped)
          }
        )
      }
    }
  }

  private data class OpenedDocument(
    val renderer: PdfRenderer,
    val descriptor: ParcelFileDescriptor,
    val file: File,
    val tempFile: File?,
    val title: String,
    val isAccessible: Boolean
  ) {
    fun closeQuietly() {
      runCatching { renderer.close() }
      runCatching { descriptor.close() }
      tempFile?.let { runCatching { it.delete() } }
    }
  }

  private data class MaterializedPdf(val file: File, val isTemp: Boolean)

  private fun resolveAndOpen(): OpenedDocument {
    // Do not touch instance tempFile here — main-thread closeRenderer() would
    // delete the freshly downloaded file before text extraction runs.
    val materialized = materializeFile()
    val file = materialized.file
    val bytes = file.readBytes()
    val isAccessible = hasStructTreeRoot(bytes)
    val title = extractTitle(bytes) ?: file.name.ifBlank { messages.fallbackTitle }

    val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    val renderer = PdfRenderer(descriptor)
    return OpenedDocument(
      renderer = renderer,
      descriptor = descriptor,
      file = file,
      tempFile = if (materialized.isTemp) file else null,
      title = title,
      isAccessible = isAccessible
    )
  }

  private fun materializeFile(): MaterializedPdf {
    val base64 = source.base64
    if (!base64.isNullOrBlank()) {
      val cleaned = base64
        .removePrefix("data:application/pdf;base64,")
        .replace("\n", "")
        .replace("\r", "")
      val data = Base64.decode(cleaned, Base64.DEFAULT)
      val file = File(context.cacheDir, "accessible-pdf-${System.nanoTime()}.pdf")
      FileOutputStream(file).use { it.write(data) }
      return MaterializedPdf(file, isTemp = true)
    }

    val uri = source.uri
    if (uri.isNullOrBlank()) {
      throw IllegalArgumentException(messages.errorInvalidSource)
    }

    return when {
      uri.startsWith("file:") -> MaterializedPdf(File(URI(uri)), isTemp = false)
      uri.startsWith("/") -> MaterializedPdf(File(uri), isTemp = false)
      uri.startsWith("content:") -> {
        val file = File(context.cacheDir, "accessible-pdf-${System.nanoTime()}.pdf")
        context.contentResolver.openInputStream(android.net.Uri.parse(uri)).use { input ->
          requireNotNull(input) { messages.errorContentUri }
          FileOutputStream(file).use { output -> input.copyTo(output) }
        }
        MaterializedPdf(file, isTemp = true)
      }
      uri.startsWith("http://") || uri.startsWith("https://") -> {
        val file = File(context.cacheDir, "accessible-pdf-${System.nanoTime()}.pdf")
        // Completes GlobalSign/Sectigo R46 chains on Android < 14/15 without
        // trusting leaf certs or installing R46 as a root.
        val connection = RootMigrationSsl.openConnection(URL(uri)).apply {
          connectTimeout = 15000
          readTimeout = 30000
          instanceFollowRedirects = true
          requestMethod = "GET"
        }
        try {
          val code = connection.responseCode
          if (code !in 200..299) {
            throw IllegalStateException(
              formatTemplate(messages.errorHttpStatus, mapOf("code" to code.toString()))
            )
          }
          (connection.inputStream
              ?: throw IllegalStateException(messages.errorEmptyResponse)).use { input ->
            FileOutputStream(file).use { output -> input.copyTo(output) }
          }
          if (file.length() < 5) {
            throw IllegalStateException(messages.errorEmptyDownload)
          }
        } finally {
          connection.disconnect()
        }
        MaterializedPdf(file, isTemp = true)
      }
      else -> throw IllegalArgumentException(messages.errorUnsupportedScheme)
    }
  }

  private fun renderAllPages(pdfRenderer: PdfRenderer) {
    pageCount = pdfRenderer.pageCount
    val heights = IntArray(pageCount)
    val bitmaps = ArrayList<Bitmap>(pageCount)

    val targetWidth = pdfView.width.takeIf { it > 0 }
      ?: context.resources.displayMetrics.widthPixels

    for (index in 0 until pageCount) {
      pdfRenderer.openPage(index).use { page ->
        val scale = targetWidth.toFloat() / page.width.toFloat()
        val width = targetWidth
        val height = (page.height * scale).toInt().coerceAtLeast(1)
        heights[index] = height

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        bitmaps.add(bitmap)
      }
    }

    // Extract text for every PDF (tagged or not). Chrome-selectable text should be
    // readable via TalkBack even without /StructTreeRoot.
    val textBlocks =
      pdfFile?.let { file ->
        PdfTextBlocks.extract(file, targetWidth, heights)
      } ?: emptyList()
    val readable = lastAccessible || textBlocks.isNotEmpty()
    Log.d(
      TAG,
      "Extracted ${textBlocks.size} text block(s) for TalkBack " +
        "(tagged=$lastAccessible, readable=$readable)",
    )

    // Configure a11y before setPages so refreshAccessibility sees the final flags.
    applyScreenReaderPolicy(readable, lastTitle, notifyJs = true)
    pdfView.setPages(bitmaps, heights, textBlocks)
    onPageChanged?.invoke(1.0, pageCount.toDouble())
    Log.d(TAG, "Rendered $pageCount page(s) at width=$targetWidth")
  }

  private fun applyScreenReaderPolicy(
    isAccessible: Boolean,
    title: String,
    notifyJs: Boolean = false,
  ) {
    lastAccessible = isAccessible
    lastTitle = title
    pdfView.configureAccessibility(isAccessible, title)
    if (notifyJs) {
      onAccessibilityChanged?.invoke(isAccessible)
    }
  }

  private fun closeRenderer() {
    runCatching { renderer?.close() }
    runCatching { fileDescriptor?.close() }
    tempFile?.let { runCatching { it.delete() } }
    renderer = null
    fileDescriptor = null
    tempFile = null
    pdfFile = null
  }

  private fun mapOpenError(error: Throwable): PdfError {
    val rootCause = generateSequence(error) { it.cause }.last()
    return when {
      rootCause is SSLHandshakeException ||
        rootCause is CertPathValidatorException ||
        (error.message?.contains("Trust anchor", ignoreCase = true) == true) ->
        PdfError(message = messages.errorSslUntrusted, code = "SSL_UNTRUSTED")
      else ->
        PdfError(
          message = error.message ?: messages.errorOpenFailed,
          code = "OPEN_FAILED",
        )
    }
  }

  companion object {
    private const val TAG = "AccessiblePdf"

    private fun hasStructTreeRoot(bytes: ByteArray): Boolean {
      val haystack = bytes.toString(Charsets.ISO_8859_1)
      return haystack.contains("/StructTreeRoot")
    }

    private fun extractTitle(bytes: ByteArray): String? {
      val text = bytes.toString(Charsets.ISO_8859_1)
      val regex = Regex("""/Title\s*\((?:\\\)|[^)])*\)|/Title\s*<([0-9A-Fa-f]+)>""")
      val match = regex.find(text) ?: return null
      val hex = match.groupValues.getOrNull(1)
      if (!hex.isNullOrBlank()) {
        return runCatching {
          hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().toString(Charsets.UTF_16BE)
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
      }
      val literal = Regex("""/Title\s*\(((?:\\\)|[^)])*)\)""").find(text)?.groupValues?.getOrNull(1)
        ?: return null
      return literal
        .replace("\\)", ")")
        .replace("\\(", "(")
        .replace("\\\\", "\\")
        .trim()
        .takeIf { it.isNotEmpty() }
    }
  }
}

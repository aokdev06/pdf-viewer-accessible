package com.margelo.nitro.accessiblepdf

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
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
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.OverScroller
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeProviderCompat
import com.facebook.proguard.annotations.DoNotStrip
import com.facebook.react.uimanager.ThemedReactContext
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.net.URL
import java.security.cert.CertPathValidatorException
import java.util.concurrent.Executors
import javax.net.ssl.SSLHandshakeException
import kotlin.math.abs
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
  private companion object {
    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 4f
    const val DOUBLE_TAP_ZOOM = 2f
    const val ZOOM_ANIM_MS = 280L
  }

  private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
  private val scroller = OverScroller(context)
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private var velocityTracker: VelocityTracker? = null
  private var lastX = 0f
  private var lastY = 0f
  private var dragging = false
  private var scaling = false
  private var scrollOffsetX = 0
  private var scrollOffset = 0
  private var contentHeight = 0
  private var zoomScale = MIN_ZOOM
  private var zoomAnimator: ValueAnimator? = null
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
  var enableDoubleTapZoom: Boolean = true
  var onVisiblePageChanged: ((page: Int, numberOfPages: Int) -> Unit)? = null

  private val scaleDetector =
    ScaleGestureDetector(
      context,
      object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
          // Pinch only — quick-scale (double-tap drag) is disabled on the detector.
          if (isTouchExplorationEnabled() || pages.isEmpty()) return false
          if (zoomAnimator?.isRunning == true) return false
          cancelZoomAnimation()
          scaling = true
          dragging = false
          scroller.forceFinished(true)
          parent?.requestDisallowInterceptTouchEvent(true)
          return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
          if (!scaling) return false
          val factor = detector.scaleFactor
          if (!factor.isFinite() || factor <= 0f) return false
          applyZoom(
            detector.focusX,
            detector.focusY,
            currentZoom() * factor,
            emitPage = false,
          )
          return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
          scaling = false
          // Snap tiny overscroll back into range after pinch.
          scrollOffsetX = clampScrollX(scrollOffsetX)
          scrollOffset = clampScrollY(scrollOffset)
          invalidate()
          emitVisiblePage()
        }
      },
    ).also {
      // Critical: disable double-tap-drag zoom. After double-tap, one finger must pan only.
      it.isQuickScaleEnabled = false
    }

  private val gestureDetector =
    GestureDetector(
      context,
      object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
          if (zoomAnimator?.isRunning == true) return false
          // Sighted taps never enter reading mode — that is TalkBack ACTION_CLICK only.
          // In reading mode, tap focuses the paragraph under the finger.
          if (readingMode) {
            handleReadingTap(e.x, e.y)
            return true
          }
          return false
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
          // TalkBack owns double-tap-to-activate; don't steal it for zoom.
          if (!enableDoubleTapZoom || isTouchExplorationEnabled()) return false
          // Abort any in-progress pinch so the animated toggle owns the scale.
          scaling = false
          dragging = false
          animateToggleZoom(e.x, e.y)
          return true
        }

        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
          // Consume follow-up events after double-tap so they don't start a drag-zoom.
          return true
        }

        override fun onScroll(
          e1: MotionEvent?,
          e2: MotionEvent,
          distanceX: Float,
          distanceY: Float,
        ): Boolean {
          // Pan is handled in onTouchEvent for both axes when zoomed.
          return false
        }
      },
    ).also { it.setIsLongpressEnabled(false) }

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
    cancelZoomAnimation()
    scrollOffset = 0
    scrollOffsetX = 0
    zoomScale = MIN_ZOOM
    scaling = false
    dragging = false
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
    scrollOffset = clampScrollY((offset * currentZoom()).roundToInt())
    invalidate()
    emitVisiblePage()
  }

  private fun currentZoom(): Float {
    val z = zoomScale
    return if (z.isFinite() && z >= MIN_ZOOM) z.coerceIn(MIN_ZOOM, MAX_ZOOM) else MIN_ZOOM
  }

  private fun cancelZoomAnimation() {
    zoomAnimator?.cancel()
    zoomAnimator = null
    zoomScale = currentZoom()
  }

  private fun animateToggleZoom(focusX: Float, focusY: Float) {
    if (pages.isEmpty() || width <= 0 || height <= 0) return
    if (!focusX.isFinite() || !focusY.isFinite()) return

    val start = currentZoom()
    val target =
      if (start > MIN_ZOOM * 1.05f) {
        MIN_ZOOM
      } else {
        DOUBLE_TAP_ZOOM
      }
    if (abs(target - start) < 0.001f) return

    // Freeze the tapped content point so the animation stays anchored.
    val contentX = (scrollOffsetX + focusX) / start
    val contentY = (scrollOffset + focusY) / start
    if (!contentX.isFinite() || !contentY.isFinite()) return

    cancelZoomAnimation()
    scroller.forceFinished(true)
    parent?.requestDisallowInterceptTouchEvent(true)

    zoomAnimator =
      ValueAnimator.ofFloat(0f, 1f).apply {
        duration = ZOOM_ANIM_MS
        interpolator = DecelerateInterpolator()
        addUpdateListener { anim ->
          if (!isAttachedToWindow || pages.isEmpty()) return@addUpdateListener
          val t = (anim.animatedValue as Float).coerceIn(0f, 1f)
          val scale = (start + (target - start) * t).coerceIn(MIN_ZOOM, MAX_ZOOM)
          if (!scale.isFinite()) return@addUpdateListener
          zoomScale = scale
          val nextX = (contentX * scale - focusX)
          val nextY = (contentY * scale - focusY)
          if (!nextX.isFinite() || !nextY.isFinite()) return@addUpdateListener
          scrollOffsetX = clampScrollX(nextX.roundToInt())
          scrollOffset = clampScrollY(nextY.roundToInt())
          invalidate()
        }
        addListener(
          object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
              zoomAnimator = null
              zoomScale = currentZoom()
              scrollOffsetX = clampScrollX(scrollOffsetX)
              scrollOffset = clampScrollY(scrollOffset)
              parent?.requestDisallowInterceptTouchEvent(false)
              invalidate()
              emitVisiblePage()
            }

            override fun onAnimationCancel(animation: Animator) {
              zoomAnimator = null
              zoomScale = currentZoom()
              parent?.requestDisallowInterceptTouchEvent(false)
            }
          },
        )
        start()
      }
  }

  /** Zoom around a focus point in view coordinates, keeping that content under the fingers. */
  private fun applyZoom(
    focusX: Float,
    focusY: Float,
    rawScale: Float,
    emitPage: Boolean = true,
  ) {
    if (pages.isEmpty() || width <= 0 || height <= 0) return
    if (!focusX.isFinite() || !focusY.isFinite() || !rawScale.isFinite()) return

    val safeCurrent = currentZoom()
    val next = rawScale.coerceIn(MIN_ZOOM, MAX_ZOOM)
    if (!next.isFinite() || abs(next - safeCurrent) < 0.001f) return

    val contentX = (scrollOffsetX + focusX) / safeCurrent
    val contentY = (scrollOffset + focusY) / safeCurrent
    if (!contentX.isFinite() || !contentY.isFinite()) return

    val nextX = contentX * next - focusX
    val nextY = contentY * next - focusY
    if (!nextX.isFinite() || !nextY.isFinite()) return

    zoomScale = next
    scrollOffsetX = clampScrollX(nextX.roundToInt())
    scrollOffset = clampScrollY(nextY.roundToInt())
    scroller.forceFinished(true)
    invalidate()
    if (emitPage) {
      emitVisiblePage()
    }
  }

  /**
   * Touch taps must not call [performClick] / enter reading mode.
   * Reading mode is entered only via TalkBack ACTION_CLICK (gateway).
   * Otherwise double-tap-to-zoom races reading-mode and can crash.
   */
  private fun handleReadingTap(x: Float, y: Float) {
    if (!readingMode) return
    val id = virtualViewAt(x.toInt(), y.toInt())
    if (id >= 0) {
      focusVirtualNode(id)
    }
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
      val scale = currentZoom()
      val absoluteTop =
        ((pageOffsetY(block.pageIndex) + block.boundsInPage.top) * scale).roundToInt()
      val absoluteBottom =
        ((pageOffsetY(block.pageIndex) + block.boundsInPage.bottom) * scale).roundToInt()
      // Only scroll when the block is outside the visible viewport.
      val viewTop = scrollOffset
      val viewBottom = scrollOffset + height
      if (absoluteTop >= viewTop && absoluteBottom <= viewBottom) {
        invalidate()
        return
      }
      scrollOffset = clampScrollY(absoluteTop - height / 5)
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

    val scale = currentZoom()
    if (textBlocks.isNotEmpty()) {
      val block = textBlocks[index]
      val pageTop = pageOffsetY(block.pageIndex) * scale - scrollOffset
      rawTop = (pageTop + block.boundsInPage.top * scale).roundToInt()
      rawBottom = (pageTop + block.boundsInPage.bottom * scale).roundToInt()
      rawLeft = (block.boundsInPage.left * scale - scrollOffsetX).roundToInt()
      rawRight = (block.boundsInPage.right * scale - scrollOffsetX).roundToInt()
    } else {
      val y = (pageOffsetY(index) * scale - scrollOffset).roundToInt()
      rawTop = y
      rawBottom = y + (pageHeights[index] * scale).roundToInt()
      rawLeft = -scrollOffsetX
      rawRight = (viewW * scale).roundToInt() - scrollOffsetX
    }

    // Expand so the focus stroke sits around the glyphs, not on top of them.
    rawLeft -= padX
    rawRight += padX
    rawTop -= padY
    rawBottom += padY
    if (rawBottom < rawTop) {
      val swap = rawTop
      rawTop = rawBottom
      rawBottom = swap
    }
    if (rawRight < rawLeft) {
      val swap = rawLeft
      rawLeft = rawRight
      rawRight = swap
    }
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
      top = (viewH - 1).coerceAtLeast(0)
      bottom = viewH.coerceAtLeast(top + 1)
    } else {
      top = rawTop.coerceAtLeast(0).coerceAtMost(viewH - 1)
      bottom = rawBottom.coerceAtMost(viewH).coerceAtLeast(top + 1)
    }
    val left = rawLeft.coerceAtLeast(0).coerceAtMost((viewW - 1).coerceAtLeast(0))
    val right = rawRight.coerceAtMost(viewW).coerceAtLeast(left + 1)
    return Rect(left, top, right.coerceAtMost(viewW).coerceAtLeast(left + 1), bottom)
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
    if (pages.isEmpty() || width <= 0 || height <= 0) return

    val scale = currentZoom()
    if (!scale.isFinite() || scale <= 0f) return

    // Clip to the view so scaled page draws cannot explode the HWUI layer size.
    canvas.save()
    try {
      canvas.clipRect(0, 0, width, height)
      canvas.translate(-scrollOffsetX.toFloat(), -scrollOffset.toFloat())
      canvas.scale(scale, scale)

      var y = 0f
      val viewTop = scrollOffset / scale
      val viewBottom = (scrollOffset + height) / scale
      if (!viewTop.isFinite() || !viewBottom.isFinite()) {
        canvas.restore()
        return
      }
      for ((index, bitmap) in pages.withIndex()) {
        val pageH = pageHeights.getOrNull(index)?.toFloat() ?: continue
        val bottom = y + pageH
        if (!bitmap.isRecycled && bottom >= viewTop && y <= viewBottom) {
          try {
            canvas.drawBitmap(bitmap, 0f, y, paint)
          } catch (_: RuntimeException) {
            // Some devices throw on oversized GPU uploads; skip the page rather than crash.
          } catch (_: IllegalArgumentException) {
            // Defensive: bad bitmap/state during concurrent recycle.
          }
        }
        y = bottom
        if (y > viewBottom) break
      }
    } finally {
      canvas.restore()
    }
  }

  override fun onDetachedFromWindow() {
    cancelZoomAnimation()
    super.onDetachedFromWindow()
  }

  override fun computeScroll() {
    if (scroller.computeScrollOffset()) {
      scrollOffsetX = clampScrollX(scroller.currX)
      scrollOffset = clampScrollY(scroller.currY)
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

    // Ignore pan/pinch while the double-tap zoom animation is running.
    if (zoomAnimator?.isRunning == true) {
      when (event.actionMasked) {
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          velocityTracker?.recycle()
          velocityTracker = null
          dragging = false
          scaling = false
        }
      }
      return true
    }

    // Pinch zoom only (two fingers). Quick-scale is disabled on the detector.
    val isPinch = event.pointerCount >= 2 || scaling
    if (isPinch) {
      scaleDetector.onTouchEvent(event)
    } else {
      gestureDetector.onTouchEvent(event)
    }

    if (velocityTracker == null) {
      velocityTracker = VelocityTracker.obtain()
    }
    velocityTracker?.addMovement(event)

    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        if (!scroller.isFinished) scroller.abortAnimation()
        lastX = event.x
        lastY = event.y
        dragging = false
        scaling = false
        return true
      }
      MotionEvent.ACTION_POINTER_DOWN -> {
        dragging = false
        // Hand off to pinch.
        scaleDetector.onTouchEvent(event)
        return true
      }
      MotionEvent.ACTION_MOVE -> {
        if (scaling || event.pointerCount > 1) {
          scaleDetector.onTouchEvent(event)
          return true
        }
        // Single-finger pan (gallery-style). Never change zoom here.
        val dx = lastX - event.x
        val dy = lastY - event.y
        if (!dx.isFinite() || !dy.isFinite()) return true
        val zoomed = currentZoom() > MIN_ZOOM * 1.01f
        if (!dragging && (abs(dy) > touchSlop || (zoomed && abs(dx) > touchSlop))) {
          dragging = true
          parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (dragging) {
          scrollOffset = clampScrollY(scrollOffset + dy.roundToInt())
          // When zoomed, pan freely on both axes like a photo viewer.
          if (zoomed) {
            scrollOffsetX = clampScrollX(scrollOffsetX + dx.roundToInt())
          } else {
            scrollOffsetX = 0
          }
          lastX = event.x
          lastY = event.y
          invalidate()
          emitVisiblePage()
        }
        return true
      }
      MotionEvent.ACTION_POINTER_UP -> {
        scaleDetector.onTouchEvent(event)
        val index = if (event.actionIndex == 0) 1 else 0
        if (index < event.pointerCount) {
          lastX = event.getX(index)
          lastY = event.getY(index)
        }
        dragging = false
        return true
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        if (scaling) {
          scaleDetector.onTouchEvent(event)
        }
        val wasDragging = dragging
        if (wasDragging && !scaling) {
          velocityTracker?.computeCurrentVelocity(1000)
          val zoomed = currentZoom() > MIN_ZOOM * 1.01f
          val velocityX =
            if (zoomed) {
              -(velocityTracker?.xVelocity ?: 0f).roundToInt()
            } else {
              0
            }
          val velocityY = -(velocityTracker?.yVelocity ?: 0f).roundToInt()
          scroller.fling(
            scrollOffsetX,
            scrollOffset,
            velocityX,
            velocityY,
            0,
            maxScrollX(),
            0,
            maxScrollY(),
          )
          ViewCompat.postInvalidateOnAnimation(this)
        } else if (
          event.actionMasked == MotionEvent.ACTION_UP &&
            !enableDoubleTapZoom &&
            !scaling &&
            readingMode
        ) {
          // Zoom off: no double-tap wait — focus paragraph under finger if reading.
          handleReadingTap(event.x, event.y)
        }
        velocityTracker?.recycle()
        velocityTracker = null
        dragging = false
        scaling = false
        parent?.requestDisallowInterceptTouchEvent(false)
        return true
      }
    }
    return true
  }

  private fun maxScrollY(): Int {
    if (height <= 0) return 0
    val scale = currentZoom()
    val scaled = (contentHeight.toDouble() * scale).roundToInt().coerceAtLeast(0)
    return max(0, scaled - height)
  }

  private fun maxScrollX(): Int {
    if (width <= 0) return 0
    val scale = currentZoom()
    val scaled = (width.toDouble() * scale).roundToInt().coerceAtLeast(0)
    return max(0, scaled - width)
  }

  private fun clampScrollY(value: Int): Int {
    val maxY = maxScrollY().coerceAtLeast(0)
    return value.coerceIn(0, maxY)
  }

  private fun clampScrollX(value: Int): Int {
    val maxX = maxScrollX().coerceAtLeast(0)
    return value.coerceIn(0, maxX)
  }

  private fun emitVisiblePage() {
    if (pageHeights.isEmpty() || height <= 0) return
    val scale = currentZoom()
    val anchor = (scrollOffset + height / 3f) / scale
    if (!anchor.isFinite()) return
    var offset = 0f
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
  private var tempFile: File? = null
  /** Readable PDF path used for rendering + paragraph text extraction. */
  private var pdfFile: File? = null
  private var pendingRerender = false
  private var lastAccessible: Boolean = false
  private var lastTitle: String = defaultEnMessages().fallbackTitle

  override val view: View = pdfView

  private var _source: PdfSource = PdfSource(uri = null, base64 = null)
  override var source: PdfSource
    get() = _source
    set(value) {
      // Same document re-pushed from JS must not reload (would exit reading mode).
      if (_source.uri == value.uri && _source.base64 == value.base64) {
        return
      }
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

  private var _enableDoubleTapZoom: Boolean = true
  override var enableDoubleTapZoom: Boolean
    get() = _enableDoubleTapZoom
      set(value) {
      _enableDoubleTapZoom = value
      pdfView.enableDoubleTapZoom = value
    }

  override var onPageChanged: ((page: Double, numberOfPages: Double) -> Unit)? = null
  override var onError: ((error: PdfError) -> Unit)? = null
  override var onAccessibilityChanged: ((isAccessible: Boolean) -> Unit)? = null

  init {
    PdfTextBlocks.ensureInitialized(context)
    pdfView.setBackgroundColor(Color.WHITE)
    pdfView.messages = _messages
    pdfView.enableDoubleTapZoom = _enableDoubleTapZoom
    pdfView.onVisiblePageChanged = { page, numberOfPages ->
      onPageChanged?.invoke(page.toDouble(), numberOfPages.toDouble())
    }
    pdfView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
      val widthChanged = (right - left) != (oldRight - oldLeft)
      if (widthChanged && pdfFile != null && pendingRerender) {
        pendingRerender = false
        val file = pdfFile ?: return@addOnLayoutChangeListener
        scheduleRender(file, loadGeneration)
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
            closeDocument()
            tempFile = opened.tempFile
            pdfFile = opened.file
            lastTitle = opened.title
            lastAccessible = opened.isAccessible
            if (pdfView.width <= 0) {
              pendingRerender = true
              Log.d(TAG, "PDF opened; waiting for layout before pdfbox render")
            } else {
              scheduleRender(opened.file, generation)
            }
          },
          onFailure = { error ->
            closeDocument()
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

  private fun scheduleRender(file: File, generation: Int) {
    val targetWidth =
      pdfView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
    executor.execute {
      val rendered =
        runCatching { renderAllPages(file, targetWidth) }
      pdfView.post {
        if (generation != loadGeneration) {
          rendered.getOrNull()?.recycle()
          return@post
        }
        rendered.fold(
          onSuccess = { pages ->
            applyRenderedPages(pages)
          },
          onFailure = { error ->
            Log.e(TAG, "Failed to render PDF pages", error)
            onError?.invoke(
              PdfError(
                message = error.message ?: messages.errorRenderFailed,
                code = "RENDER_FAILED",
              )
            )
          },
        )
      }
    }
  }

  private data class OpenedDocument(
    val file: File,
    val tempFile: File?,
    val title: String,
    val isAccessible: Boolean,
  ) {
    fun closeQuietly() {
      tempFile?.let { runCatching { it.delete() } }
    }
  }

  private data class RenderedPages(
    val bitmaps: List<Bitmap>,
    val heights: IntArray,
    val textBlocks: List<PdfTextBlock>,
    val readable: Boolean,
  ) {
    fun recycle() {
      bitmaps.forEach { if (!it.isRecycled) it.recycle() }
    }
  }

  private data class MaterializedPdf(val file: File, val isTemp: Boolean)

  private fun resolveAndOpen(): OpenedDocument {
    // Do not touch instance tempFile here — main-thread closeDocument() would
    // delete the freshly downloaded file before rendering runs.
    val materialized = materializeFile()
    val file = materialized.file
    val bytes = file.readBytes()
    val isAccessible = hasStructTreeRoot(bytes)
    val title = extractTitle(bytes) ?: file.name.ifBlank { messages.fallbackTitle }

    // Validate the PDF opens (pdfbox remains available for text extraction).
    PDDocument.load(file).use { /* ok */ }

    return OpenedDocument(
      file = file,
      tempFile = if (materialized.isTemp) file else null,
      title = title,
      isAccessible = isAccessible,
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

  /**
   * Rasterize with Android PdfRenderer (Pdfium).
   *
   * pdfbox-android is kept for text extraction, but its clip handling fattens
   * borders that PDFs draw as oversized fills clipped to a thin ring (common in
   * bank receipts). Pdfium respects those clips and keeps hairlines thin.
   */
  private fun renderAllPages(file: File, targetWidth: Int): RenderedPages {
    PdfTextBlocks.ensureInitialized(context)
    val pfd =
      ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    return pfd.use { descriptor ->
      PdfRenderer(descriptor).use { pdfRenderer ->
        val count = pdfRenderer.pageCount
        val heights = IntArray(count)
        val bitmaps = ArrayList<Bitmap>(count)

        for (index in 0 until count) {
          pdfRenderer.openPage(index).use { page ->
            val pageWidthPt = page.width.coerceAtLeast(1)
            val pageHeightPt = page.height.coerceAtLeast(1)
            val height =
              (pageHeightPt.toFloat() * targetWidth / pageWidthPt.toFloat())
                .roundToInt()
                .coerceAtLeast(1)
            val bitmap =
              Bitmap.createBitmap(targetWidth, height, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            heights[index] = height
            bitmaps.add(bitmap)
          }
        }

        val textBlocks = PdfTextBlocks.extract(file, targetWidth, heights)
        val readable = lastAccessible || textBlocks.isNotEmpty()
        Log.d(
          TAG,
          "PdfRenderer rendered $count page(s) width=$targetWidth; " +
            "${textBlocks.size} text block(s) (tagged=$lastAccessible, readable=$readable)",
        )
        RenderedPages(bitmaps, heights, textBlocks, readable)
      }
    }
  }

  private fun applyRenderedPages(pages: RenderedPages) {
    pageCount = pages.bitmaps.size
    applyScreenReaderPolicy(pages.readable, lastTitle, notifyJs = true)
    pdfView.setPages(pages.bitmaps, pages.heights, pages.textBlocks)
    onPageChanged?.invoke(1.0, pageCount.toDouble())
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

  private fun closeDocument() {
    tempFile?.let { runCatching { it.delete() } }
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

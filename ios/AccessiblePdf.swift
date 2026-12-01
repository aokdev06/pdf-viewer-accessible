import UIKit
import PDFKit
import NitroModules

/// VoiceOver gateway button (Android TalkBack double-tap parity).
/// Uses UIAccessibilityElement so activate is not swallowed by the Nitro Fabric host.
private final class PdfGatewayAccessibilityElement: UIAccessibilityElement {
  var onActivate: (() -> Bool)?
  weak var hostView: UIView?

  override var accessibilityFrameInContainerSpace: CGRect {
    get { hostView?.bounds ?? .null }
    set { /* frame tracks the host view */ }
  }

  override func accessibilityActivate() -> Bool {
    guard let onActivate else { return false }
    // Defer tree swap so VoiceOver leaves this gateway before we replace elements.
    DispatchQueue.main.async {
      _ = onActivate()
    }
    return true
  }
}

/// Host view that gates VoiceOver entry into PDF content until double-tap activation.
private final class AccessiblePdfContainerView: UIView {
  var onActivateReading: (() -> Bool)?
  /// Two-finger Z / escape: leave reading mode and restore the gateway (Android: swipe to chrome).
  var onEscapeReading: (() -> Bool)?
  var onBoundsChange: (() -> Void)?
  /// Gateway and/or paragraph elements exposed via UIAccessibilityContainer.
  var readingAccessibilityElements: [UIAccessibilityElement] = []
  private var lastFittedSize: CGSize = .zero

  override func didMoveToSuperview() {
    super.didMoveToSuperview()
    // Nitro mounts us as contentView of RCTViewComponentView. That Fabric host
    // often steals VoiceOver focus/activate; keep it transparent to a11y.
    disableFabricHostAccessibility()
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    disableFabricHostAccessibility()
  }

  func disableFabricHostAccessibility() {
    guard let host = superview else { return }
    host.isAccessibilityElement = false
    host.accessibilityLabel = nil
    host.accessibilityHint = nil
    host.accessibilityTraits = []
    // Prefer this container (and its child a11y elements) over the Fabric wrapper.
    host.accessibilityElements = [self]
  }

  override func accessibilityPerformEscape() -> Bool {
    if let onEscapeReading, onEscapeReading() {
      return true
    }
    return super.accessibilityPerformEscape()
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    let size = bounds.size
    guard size.width > 1, size.height > 1 else { return }
    // Refit when the hybrid view receives its real size (first layout is often 0×0).
    if abs(size.width - lastFittedSize.width) > 0.5 || abs(size.height - lastFittedSize.height) > 0.5 {
      lastFittedSize = size
      onBoundsChange?()
    }
  }

  // MARK: UIAccessibilityContainer — gateway + reading blocks

  override func accessibilityElementCount() -> Int {
    if isAccessibilityElement { return 0 }
    return readingAccessibilityElements.count
  }

  override func accessibilityElement(at index: Int) -> Any? {
    guard index >= 0, index < readingAccessibilityElements.count else { return nil }
    return readingAccessibilityElements[index]
  }

  override func index(ofAccessibilityElement element: Any) -> Int {
    guard let el = element as? UIAccessibilityElement else { return NSNotFound }
    return readingAccessibilityElements.firstIndex(where: { $0 === el }) ?? NSNotFound
  }
}

class HybridAccessiblePdf : HybridAccessiblePdfSpec {

  private let container = AccessiblePdfContainerView()
  private let pdfView = PDFView()
  private var loadGeneration = 0
  private var pageObserver: NSObjectProtocol?
  private var tempFileURL: URL?
  private var readingMode = false
  private var documentTitle = MessageTemplates.defaultEn().fallbackTitle
  private var lastAccessible = false
  private var doubleTapRecognizer: UITapGestureRecognizer?
  private var zoomDisplayLink: CADisplayLink?
  private var zoomAnimationStart: CFTimeInterval = 0
  private var zoomFrom: CGFloat = 1
  private var zoomTo: CGFloat = 1
  private let zoomAnimationDuration: CFTimeInterval = 0.28
  /// After a new document load, snap to width-fit once real bounds arrive.
  private var needsInitialFit = false
  /// Paragraph blocks for VoiceOver swipe navigation (Android TalkBack parity).
  private var readingBlocks: [PdfReadingBlock] = []
  private var readingElements: [PdfReadingAccessibilityElement] = []
  private var lastEmittedPage: (page: Int, count: Int)?
  private var voiceOverObserver: NSObjectProtocol?

  var view: UIView { container }

  private var _source: PdfSource = PdfSource(uri: nil, base64: nil)
  var source: PdfSource {
    get { _source }
    set {
      // Nitro may re-push the same source on JS re-renders; reloading would
      // wipe reading mode and bounce VoiceOver back to the gateway button.
      if Self.sameSource(_source, newValue) {
        return
      }
      _source = newValue
      scheduleLoad()
    }
  }

  private var _messages: AccessiblePdfMessages = MessageTemplates.defaultEn()
  var messages: AccessiblePdfMessages {
    get { _messages }
    set {
      _messages = newValue
      if documentTitle.isEmpty || documentTitle == MessageTemplates.defaultEn().fallbackTitle {
        documentTitle = newValue.fallbackTitle
      }
      // Re-announce with the new locale without resetting reading mode when already reading.
      if readingMode {
        UIAccessibility.post(
          notification: .announcement,
          argument: newValue.readingModeHint
        )
      } else {
        applyScreenReaderPolicy(isAccessible: lastAccessible, title: documentTitle)
      }
    }
  }

  private var _enableDoubleTapZoom: Bool = true
  var enableDoubleTapZoom: Bool {
    get { _enableDoubleTapZoom }
    set {
      _enableDoubleTapZoom = newValue
      doubleTapRecognizer?.isEnabled = newValue
    }
  }

  var onPageChanged: ((_ page: Double, _ numberOfPages: Double) -> Void)?
  var onError: ((_ error: PdfError) -> Void)?
  var onAccessibilityChanged: ((_ isAccessible: Bool) -> Void)?

  override init() {
    super.init()
    container.backgroundColor = .systemBackground

    // Manual width-fit (Android-style). autoScales often leaves pages letterboxed.
    pdfView.autoScales = false
    pdfView.displayMode = .singlePageContinuous
    pdfView.displayDirection = .vertical
    pdfView.displayBox = .mediaBox
    pdfView.pageShadowsEnabled = false
    pdfView.pageBreakMargins = UIEdgeInsets(top: 8, left: 0, bottom: 8, right: 0)
    pdfView.minScaleFactor = 0.25
    pdfView.maxScaleFactor = 4.0
    pdfView.translatesAutoresizingMaskIntoConstraints = false
    container.addSubview(pdfView)

    NSLayoutConstraint.activate([
      pdfView.topAnchor.constraint(equalTo: container.topAnchor),
      pdfView.leadingAnchor.constraint(equalTo: container.leadingAnchor),
      pdfView.trailingAnchor.constraint(equalTo: container.trailingAnchor),
      pdfView.bottomAnchor.constraint(equalTo: container.bottomAnchor),
    ])

    let doubleTap = UITapGestureRecognizer(
      target: self,
      action: #selector(handleDoubleTapZoom(_:))
    )
    doubleTap.numberOfTapsRequired = 2
    doubleTap.cancelsTouchesInView = false
    pdfView.addGestureRecognizer(doubleTap)
    doubleTapRecognizer = doubleTap

    pageObserver = NotificationCenter.default.addObserver(
      forName: .PDFViewPageChanged,
      object: pdfView,
      queue: .main
    ) { [weak self] _ in
      self?.emitPageChanged()
    }

    container.onActivateReading = { [weak self] in
      self?.enterReadingMode() ?? false
    }
    container.onEscapeReading = { [weak self] in
      self?.exitReadingMode() ?? false
    }
    container.onBoundsChange = { [weak self] in
      guard let self else { return }
      // Resize: always refresh min/max. Snap to fit on first real layout after open,
      // or when the user is still at the previous fit scale (not pinched in).
      let nearFit = abs(self.pdfView.scaleFactor - self.pdfView.minScaleFactor) < 0.05
      self.fitDocumentToView(resetScale: self.needsInitialFit || nearFit)
      if self.pdfView.bounds.width > 1 {
        self.needsInitialFit = false
      }
    }
    voiceOverObserver = NotificationCenter.default.addObserver(
      forName: UIAccessibility.voiceOverStatusDidChangeNotification,
      object: nil,
      queue: .main
    ) { [weak self] _ in
      self?.handleVoiceOverStatusChange()
    }
    applyScreenReaderPolicy(isAccessible: false, title: messages.fallbackTitle)
  }

  @objc
  private func handleDoubleTapZoom(_ gesture: UITapGestureRecognizer) {
    guard enableDoubleTapZoom, !UIAccessibility.isVoiceOverRunning else { return }
    guard pdfView.document != nil else { return }

    let fit = fitScale()
    guard fit.isFinite, fit > 0 else { return }
    pdfView.minScaleFactor = fit
    pdfView.maxScaleFactor = max(fit * 4.0, fit + 0.1)

    let zoomedIn = pdfView.scaleFactor > fit * 1.15
    let target: CGFloat =
      zoomedIn ? fit : min(fit * 2.0, pdfView.maxScaleFactor)
    guard target.isFinite, abs(target - pdfView.scaleFactor) > 0.01 else { return }

    // UIView.animate(scaleFactor:) is a known PDFKit crash source — interpolate manually.
    startZoomAnimation(to: target)
  }

  /// Width-fit scale: view width / displayed page width (same framing as Android).
  private func fitScale() -> CGFloat {
    pdfView.layoutIfNeeded()
    let viewWidth = pdfView.bounds.width
    guard viewWidth > 1,
          let page = pdfView.document?.page(at: 0) else {
      return 1
    }
    let pageBounds = page.bounds(for: pdfView.displayBox)
    // Account for page /Rotate so displayed width matches what PDFView draws.
    let rotation = page.rotation % 360
    let pageWidth =
      (rotation == 90 || rotation == 270) ? pageBounds.height : pageBounds.width
    guard pageWidth > 0 else { return 1 }
    let fit = viewWidth / pageWidth
    return (fit.isFinite && fit > 0) ? fit : 1
  }

  private func firstScrollView(in root: UIView) -> UIScrollView? {
    if let scroll = root as? UIScrollView {
      return scroll
    }
    for child in root.subviews {
      if let found = firstScrollView(in: child) {
        return found
      }
    }
    return nil
  }

  /// Align page 0 to the top-leading edge of the view after scale changes.
  /// PDFKit continuous mode often centers pages inside a wider documentView, which
  /// looks like a left gutter + clipped right edge at width-fit scale.
  private func scrollToDocumentOrigin() {
    guard let page = pdfView.document?.page(at: 0),
          let scroll = firstScrollView(in: pdfView) else {
      return
    }
    let pageInView = pdfView.convert(page.bounds(for: pdfView.displayBox), from: page)
    let targetX = max(0, scroll.contentOffset.x + pageInView.minX)
    let topY = max(0, scroll.contentOffset.y + pageInView.minY)
    scroll.setContentOffset(CGPoint(x: targetX, y: topY), animated: false)
  }

  private func fitDocumentToView(resetScale: Bool) {
    guard resetScale, pdfView.document != nil, pdfView.bounds.width > 1 else { return }

    pdfView.minScaleFactor = 0.1
    pdfView.maxScaleFactor = 8.0
    pdfView.layoutDocumentView()
    pdfView.layoutIfNeeded()

    let fit = fitScale()
    guard fit.isFinite, fit > 0 else { return }

    pdfView.autoScales = false
    pdfView.scaleFactor = fit
    pdfView.minScaleFactor = fit
    pdfView.maxScaleFactor = max(fit * 4.0, fit + 0.1)
    pdfView.layoutDocumentView()
    scrollToDocumentOrigin()
    DispatchQueue.main.async { [weak self] in
      guard let self, self.pdfView.document != nil else { return }
      self.pdfView.scaleFactor = fit
      self.pdfView.minScaleFactor = fit
      self.pdfView.layoutDocumentView()
      self.scrollToDocumentOrigin()
    }
  }

  private func startZoomAnimation(to target: CGFloat) {
    stopZoomAnimation()
    zoomFrom = pdfView.scaleFactor
    zoomTo = target
    zoomAnimationStart = CACurrentMediaTime()
    let link = CADisplayLink(target: self, selector: #selector(handleZoomDisplayLink(_:)))
    link.add(to: .main, forMode: .common)
    zoomDisplayLink = link
  }

  @objc
  private func handleZoomDisplayLink(_ link: CADisplayLink) {
    let elapsed = CACurrentMediaTime() - zoomAnimationStart
    let t = min(1, elapsed / zoomAnimationDuration)
    // Ease-out cubic.
    let eased = 1 - pow(1 - t, 3)
    let scale = zoomFrom + (zoomTo - zoomFrom) * eased
    if scale.isFinite {
      pdfView.scaleFactor = scale
    }
    if t >= 1 {
      pdfView.scaleFactor = zoomTo
      stopZoomAnimation()
    }
  }

  private func stopZoomAnimation() {
    zoomDisplayLink?.invalidate()
    zoomDisplayLink = nil
  }

  deinit {
    stopZoomAnimation()
    if let voiceOverObserver {
      NotificationCenter.default.removeObserver(voiceOverObserver)
    }
    if let pageObserver {
      NotificationCenter.default.removeObserver(pageObserver)
    }
    clearTempFile()
  }

  private func scheduleLoad() {
    loadGeneration += 1
    let generation = loadGeneration

    DispatchQueue.global(qos: .userInitiated).async { [weak self] in
      guard let self else { return }
      let result = self.resolveDocumentURL()

      DispatchQueue.main.async {
        guard generation == self.loadGeneration else { return }

        switch result {
        case .failure(.pdf(let error)):
          self.pdfView.document = nil
          self.applyScreenReaderPolicy(isAccessible: false, title: self.messages.fallbackTitle)
          self.onError?(error)
        case .success(let resolved):
          self.openDocument(at: resolved.url, ownsTempFile: resolved.ownsTempFile)
        }
      }
    }
  }

  private struct ResolvedURL {
    let url: URL
    let ownsTempFile: Bool
  }

  // Nitro's C++-backed PdfError is not a Swift Error; keep Result Failure as a local Error type.
  private enum ResolveFailure: Error {
    case pdf(PdfError)
  }

  private func resolveDocumentURL() -> Result<ResolvedURL, ResolveFailure> {
    if let base64 = source.base64, !base64.isEmpty {
      let cleaned = base64
        .replacingOccurrences(of: "data:application/pdf;base64,", with: "")
        .replacingOccurrences(of: "\n", with: "")
        .replacingOccurrences(of: "\r", with: "")
      guard let data = Data(base64Encoded: cleaned) else {
        return .failure(.pdf(PdfError(message: messages.errorInvalidBase64, code: "INVALID_BASE64")))
      }
      do {
        let url = FileManager.default.temporaryDirectory
          .appendingPathComponent("accessible-pdf-\(UUID().uuidString).pdf")
        try data.write(to: url, options: .atomic)
        return .success(ResolvedURL(url: url, ownsTempFile: true))
      } catch {
        return .failure(
          .pdf(
            PdfError(
              message: MessageTemplates.format(
                messages.errorWriteFailed,
                ["detail": error.localizedDescription]
              ),
              code: "WRITE_FAILED"
            )
          )
        )
      }
    }

    guard let uri = source.uri, !uri.isEmpty else {
      return .failure(
        .pdf(PdfError(message: messages.errorInvalidSource, code: "INVALID_SOURCE"))
      )
    }

    if uri.hasPrefix("/") {
      return .success(ResolvedURL(url: URL(fileURLWithPath: uri), ownsTempFile: false))
    }

    if uri.hasPrefix("file://") {
      guard let url = URL(string: uri) else {
        return .failure(.pdf(PdfError(message: messages.errorInvalidFileUri, code: "INVALID_URI")))
      }
      return .success(ResolvedURL(url: url, ownsTempFile: false))
    }

    guard let remote = URL(string: uri) else {
      return .failure(.pdf(PdfError(message: messages.errorInvalidUri, code: "INVALID_URI")))
    }

    do {
      let data = try Data(contentsOf: remote)
      let url = FileManager.default.temporaryDirectory
        .appendingPathComponent("accessible-pdf-\(UUID().uuidString).pdf")
      try data.write(to: url, options: .atomic)
      return .success(ResolvedURL(url: url, ownsTempFile: true))
    } catch {
      return .failure(
        .pdf(
          PdfError(
            message: MessageTemplates.format(
              messages.errorDownloadFailed,
              ["detail": error.localizedDescription]
            ),
            code: "DOWNLOAD_FAILED"
          )
        )
      )
    }
  }

  private func openDocument(at url: URL, ownsTempFile: Bool) {
    clearTempFile()
    if ownsTempFile {
      tempFileURL = url
    }

    guard let document = PDFDocument(url: url) else {
      onError?(PdfError(message: messages.errorUnableToOpen, code: "OPEN_FAILED"))
      return
    }

    // Always render visually.
    needsInitialFit = true
    pdfView.document = document
    pdfView.layoutDocumentView()
    // Fit to width once bounds are known (matches Android initial page framing).
    fitDocumentToView(resetScale: true)
    if pdfView.bounds.width > 1 {
      needsInitialFit = false
    }
    DispatchQueue.main.async { [weak self] in
      guard let self else { return }
      self.fitDocumentToView(resetScale: true)
      if self.pdfView.bounds.width > 1 {
        self.needsInitialFit = false
      }
    }

    let title = documentTitle(from: document, url: url)
    // Tagged PDFs or any PDF with extractable text (same as Chrome selectable text).
    let accessible = isTaggedPDF(at: url) || hasExtractableText(document)
    // Pre-extract VoiceOver swipe targets (Android TalkBack virtual-node parity).
    readingBlocks = accessible ? PdfReadingBlocks.extract(from: document) : []
    applyScreenReaderPolicy(isAccessible: accessible, title: title, notifyJs: true)
    emitPageChanged()
  }

  private func handleVoiceOverStatusChange() {
    // Match Android: stay on gateway until explicit activate. If VoiceOver turns
    // off mid-reading, restore the gateway button for the next session.
    guard readingMode, !UIAccessibility.isVoiceOverRunning else { return }
    applyScreenReaderPolicy(isAccessible: lastAccessible, title: documentTitle)
  }

  private func emitPageChanged() {
    guard let document = pdfView.document else { return }
    let pageCount = document.pageCount
    let pageIndex: Int
    if let current = pdfView.currentPage {
      pageIndex = document.index(for: current)
    } else {
      pageIndex = 0
    }
    let page = pageIndex + 1
    if lastEmittedPage?.page == page, lastEmittedPage?.count == pageCount {
      return
    }
    lastEmittedPage = (page, pageCount)
    onPageChanged?(Double(page), Double(pageCount))
  }

  private static func sameSource(_ a: PdfSource, _ b: PdfSource) -> Bool {
    a.uri == b.uri && a.base64 == b.base64
  }

  private func documentTitle(from document: PDFDocument, url: URL) -> String {
    if let attributes = document.documentAttributes,
       let title = attributes[PDFDocumentAttribute.titleAttribute] as? String,
       !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      return title
    }
    let name = url.lastPathComponent
    if !name.isEmpty, name != "/" {
      return name
    }
    return messages.fallbackTitle
  }

  /// Tagged PDFs expose StructTreeRoot.
  private func isTaggedPDF(at url: URL) -> Bool {
    guard let provider = CGDataProvider(url: url as CFURL),
          let pdf = CGPDFDocument(provider),
          let catalog = pdf.catalog else {
      return false
    }
    var structTreeRoot: CGPDFDictionaryRef?
    return CGPDFDictionaryGetDictionary(catalog, "StructTreeRoot", &structTreeRoot)
  }

  /// True when pages contain selectable / extractable text (image-only scans return false).
  private func hasExtractableText(_ document: PDFDocument) -> Bool {
    let limit = min(document.pageCount, 8)
    for index in 0..<limit {
      guard let page = document.page(at: index),
            let raw = page.string else { continue }
      let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
      if trimmed.count >= 20 {
        return true
      }
    }
    return false
  }

  /**
   Visual PDF is always shown via PDFView.
   - Accessible (tagged or extractable text): gateway, then VoiceOver into PDFKit tree.
   - Not accessible (e.g. scanned image-only): title + notice only.
   */
  private func applyScreenReaderPolicy(
    isAccessible: Bool,
    title: String,
    notifyJs: Bool = false
  ) {
    documentTitle = title
    lastAccessible = isAccessible
    readingMode = false
    lastEmittedPage = nil

    // Keep cached readingBlocks; only drop the live VoiceOver element list.
    clearReadingElements(preserveBlocks: true)
    pdfView.accessibilityElementsHidden = true
    pdfView.isAccessibilityElement = false
    // Container is always a UIAccessibilityContainer; never the focused element itself
    // (Fabric host was intercepting accessibilityActivate on the UIView).
    container.isAccessibilityElement = false
    container.accessibilityLabel = nil
    container.accessibilityHint = nil
    container.accessibilityTraits = []
    container.disableFabricHostAccessibility()

    if isAccessible {
      let gateway = PdfGatewayAccessibilityElement(accessibilityContainer: container)
      gateway.hostView = container
      gateway.accessibilityTraits = .button
      gateway.accessibilityLabel = MessageTemplates.format(
        messages.accessibleShortLabel,
        ["title": title]
      )
      gateway.accessibilityHint = messages.doubleTapToRead
      gateway.onActivate = { [weak self] in
        self?.enterReadingMode() ?? false
      }
      container.readingAccessibilityElements = [gateway]
    } else {
      let notice = UIAccessibilityElement(accessibilityContainer: container)
      notice.accessibilityTraits = .staticText
      notice.accessibilityLabel = MessageTemplates.format(
        messages.notAccessibleLabel,
        ["title": title]
      )
      notice.accessibilityFrameInContainerSpace = container.bounds
      container.readingAccessibilityElements = [notice]
    }
    if notifyJs {
      onAccessibilityChanged?(isAccessible)
    }
  }

  @discardableResult
  private func enterReadingMode() -> Bool {
    guard !readingMode, let document = pdfView.document else { return false }
    readingMode = true

    // Prefer explicit paragraph elements (matches Android virtual nodes). PDFKit's
    // built-in tree is often page-sized and does not support line/paragraph swipes.
    if readingBlocks.isEmpty {
      readingBlocks = PdfReadingBlocks.extract(from: document)
    }
    let pageCount = document.pageCount
    let prefix = MessageTemplates.format(
      messages.readingModePrefix,
      ["pageCount": "\(pageCount)"]
    )
    readingElements = readingBlocks.enumerated().map { [weak self] index, block in
      guard let self else {
        return PdfReadingAccessibilityElement(
          block: block,
          pdfView: pdfView,
          container: container
        )
      }
      let element = PdfReadingAccessibilityElement(
        block: block,
        pdfView: self.pdfView,
        container: self.container
      )
      element.onEscape = { [weak self] in
        self?.exitReadingMode() ?? false
      }
      let body = self.readingLabel(for: block)
      // First node announces reading-mode intro (Android virtual-node parity).
      element.accessibilityLabel = index == 0 ? "\(prefix) \(body)" : body
      return element
    }

    container.isAccessibilityElement = false
    container.accessibilityLabel = nil
    container.accessibilityHint = nil
    container.accessibilityTraits = []
    pdfView.isAccessibilityElement = false
    // Host → container; container UIAccessibilityContainer exposes paragraph elements.
    container.disableFabricHostAccessibility()

    if readingElements.isEmpty {
      // Fallback: expose PDFKit's own tree if we could not extract blocks.
      pdfView.accessibilityElementsHidden = false
      container.readingAccessibilityElements = []
      // screenChanged moves VO off the gateway more reliably than layoutChanged.
      UIAccessibility.post(notification: .screenChanged, argument: pdfView)
    } else {
      pdfView.accessibilityElementsHidden = true
      container.readingAccessibilityElements = readingElements
      UIAccessibility.post(
        notification: .screenChanged,
        argument: readingElements.first
      )
    }
    return true
  }

  /// Match Android TalkBack image announcements (Image / Image. {alt}).
  private func readingLabel(for block: PdfReadingBlock) -> String {
    guard block.isImage else { return block.text }
    let alt = block.text.trimmingCharacters(in: .whitespacesAndNewlines)
    if alt.isEmpty
      || alt.caseInsensitiveCompare("Image") == .orderedSame
      || alt.caseInsensitiveCompare(messages.imageFallback) == .orderedSame {
      return messages.imageFallback
    }
    if alt.lowercased().hasPrefix("image")
      || alt.lowercased().hasPrefix(messages.imageFallback.lowercased()) {
      return alt
    }
    return MessageTemplates.format(messages.imageWithAlt, ["alt": alt])
  }

  /// Leave paragraph navigation and restore the gateway button (VO escape / two-finger Z).
  @discardableResult
  private func exitReadingMode() -> Bool {
    guard readingMode else { return false }
    applyScreenReaderPolicy(isAccessible: lastAccessible, title: documentTitle)
    UIAccessibility.post(
      notification: .screenChanged,
      argument: container.readingAccessibilityElements.first
    )
    return true
  }

  private func clearReadingElements(preserveBlocks: Bool = false) {
    if !preserveBlocks {
      readingBlocks = []
    }
    readingElements = []
    container.readingAccessibilityElements = []
  }

  private func clearTempFile() {
    if let tempFileURL {
      try? FileManager.default.removeItem(at: tempFileURL)
      self.tempFileURL = nil
    }
  }
}

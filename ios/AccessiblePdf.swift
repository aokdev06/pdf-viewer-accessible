import UIKit
import PDFKit
import NitroModules

/// Host view that gates VoiceOver entry into PDFKit until double-tap activation.
private final class AccessiblePdfContainerView: UIView {
  var onActivateReading: (() -> Bool)?

  override func accessibilityActivate() -> Bool {
    if let onActivateReading {
      return onActivateReading()
    }
    return super.accessibilityActivate()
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

  var view: UIView { container }

  private var _source: PdfSource = PdfSource(uri: nil, base64: nil)
  var source: PdfSource {
    get { _source }
    set {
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

  var onPageChanged: ((_ page: Double, _ numberOfPages: Double) -> Void)?
  var onError: ((_ error: PdfError) -> Void)?
  var onAccessibilityChanged: ((_ isAccessible: Bool) -> Void)?

  override init() {
    super.init()
    container.backgroundColor = .systemBackground

    pdfView.autoScales = true
    pdfView.displayMode = .singlePageContinuous
    pdfView.displayDirection = .vertical
    pdfView.translatesAutoresizingMaskIntoConstraints = false
    container.addSubview(pdfView)

    NSLayoutConstraint.activate([
      pdfView.topAnchor.constraint(equalTo: container.topAnchor),
      pdfView.leadingAnchor.constraint(equalTo: container.leadingAnchor),
      pdfView.trailingAnchor.constraint(equalTo: container.trailingAnchor),
      pdfView.bottomAnchor.constraint(equalTo: container.bottomAnchor),
    ])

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
    applyScreenReaderPolicy(isAccessible: false, title: messages.fallbackTitle)
  }

  deinit {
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
        case .failure(let error):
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

  private func resolveDocumentURL() -> Result<ResolvedURL, PdfError> {
    if let base64 = source.base64, !base64.isEmpty {
      let cleaned = base64
        .replacingOccurrences(of: "data:application/pdf;base64,", with: "")
        .replacingOccurrences(of: "\n", with: "")
        .replacingOccurrences(of: "\r", with: "")
      guard let data = Data(base64Encoded: cleaned) else {
        return .failure(PdfError(message: messages.errorInvalidBase64, code: "INVALID_BASE64"))
      }
      do {
        let url = FileManager.default.temporaryDirectory
          .appendingPathComponent("accessible-pdf-\(UUID().uuidString).pdf")
        try data.write(to: url, options: .atomic)
        return .success(ResolvedURL(url: url, ownsTempFile: true))
      } catch {
        return .failure(
          PdfError(
            message: MessageTemplates.format(
              messages.errorWriteFailed,
              ["detail": error.localizedDescription]
            ),
            code: "WRITE_FAILED"
          )
        )
      }
    }

    guard let uri = source.uri, !uri.isEmpty else {
      return .failure(
        PdfError(message: messages.errorInvalidSource, code: "INVALID_SOURCE")
      )
    }

    if uri.hasPrefix("/") {
      return .success(ResolvedURL(url: URL(fileURLWithPath: uri), ownsTempFile: false))
    }

    if uri.hasPrefix("file://") {
      guard let url = URL(string: uri) else {
        return .failure(PdfError(message: messages.errorInvalidFileUri, code: "INVALID_URI"))
      }
      return .success(ResolvedURL(url: url, ownsTempFile: false))
    }

    guard let remote = URL(string: uri) else {
      return .failure(PdfError(message: messages.errorInvalidUri, code: "INVALID_URI"))
    }

    do {
      let data = try Data(contentsOf: remote)
      let url = FileManager.default.temporaryDirectory
        .appendingPathComponent("accessible-pdf-\(UUID().uuidString).pdf")
      try data.write(to: url, options: .atomic)
      return .success(ResolvedURL(url: url, ownsTempFile: true))
    } catch {
      return .failure(
        PdfError(
          message: MessageTemplates.format(
            messages.errorDownloadFailed,
            ["detail": error.localizedDescription]
          ),
          code: "DOWNLOAD_FAILED"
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
    pdfView.document = document
    pdfView.layoutDocumentView()

    let title = documentTitle(from: document, url: url)
    // Tagged PDFs or any PDF with extractable text (same as Chrome selectable text).
    let accessible = isTaggedPDF(at: url) || hasExtractableText(document)
    applyScreenReaderPolicy(isAccessible: accessible, title: title, notifyJs: true)
    emitPageChanged()
  }

  private func emitPageChanged() {
    guard let document = pdfView.document else { return }
    let numberOfPages = Double(document.pageCount)
    let pageIndex: Int
    if let current = pdfView.currentPage {
      pageIndex = document.index(for: current)
    } else {
      pageIndex = 0
    }
    onPageChanged?(Double(pageIndex + 1), numberOfPages)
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

    if isAccessible {
      // Gateway: VoiceOver stays on the container until double-tap.
      pdfView.accessibilityElementsHidden = true
      pdfView.isAccessibilityElement = false
      container.isAccessibilityElement = true
      container.accessibilityTraits = .button
      container.accessibilityLabel = MessageTemplates.format(
        messages.accessibleShortLabel,
        ["title": title]
      )
      container.accessibilityHint = messages.doubleTapToRead
    } else {
      // Keep PDF visible; screen reader only hears title + non-accessible notice.
      pdfView.accessibilityElementsHidden = true
      container.isAccessibilityElement = true
      container.accessibilityTraits = .staticText
      container.accessibilityLabel = MessageTemplates.format(
        messages.notAccessibleLabel,
        ["title": title]
      )
      container.accessibilityHint = nil
    }
    if notifyJs {
      onAccessibilityChanged?(isAccessible)
    }
  }

  @discardableResult
  private func enterReadingMode() -> Bool {
    guard !readingMode, pdfView.document != nil else { return false }
    readingMode = true
    container.isAccessibilityElement = false
    container.accessibilityLabel = nil
    container.accessibilityHint = nil
    pdfView.accessibilityElementsHidden = false
    pdfView.isAccessibilityElement = false
    UIAccessibility.post(
      notification: .announcement,
      argument: messages.readingModeHint
    )
    UIAccessibility.post(notification: .layoutChanged, argument: pdfView)
    return true
  }

  private func clearTempFile() {
    if let tempFileURL {
      try? FileManager.default.removeItem(at: tempFileURL)
      self.tempFileURL = nil
    }
  }
}

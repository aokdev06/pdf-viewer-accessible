import Foundation

enum MessageTemplates {
  /// English defaults matching `src/messages.ts` `en` preset.
  static func defaultEn() -> AccessiblePdfMessages {
    AccessiblePdfMessages(
      loadingPdf: "Document loading",
      pdfUnavailable: "PDF viewer unavailable",
      fallbackTitle: "PDF document",
      accessibleLabel: "{title}. Accessible PDF. Double tap to read the document.",
      accessibleShortLabel: "{title}. Accessible PDF",
      doubleTapToRead: "Double tap to read the document",
      notAccessibleLabel: "{title}. This PDF is not accessible.",
      readingModePrefix: "Reading mode. {pageCount} pages.",
      readingModeHint:
        "Reading mode. Swipe right or left for the next paragraph.",
      pageOf: "Page {page} of {pageCount}",
      imageFallback: "Image",
      imageWithAlt: "Image. {alt}",
      errorInvalidSource: "PDF source must include a non-empty uri or base64 value.",
      errorInvalidBase64: "Invalid base64 PDF data.",
      errorWriteFailed: "Failed to write base64 PDF: {detail}",
      errorInvalidUri: "Invalid PDF URI.",
      errorInvalidFileUri: "Invalid file URI.",
      errorDownloadFailed: "Failed to download PDF: {detail}",
      errorOpenFailed: "Failed to open PDF",
      errorUnableToOpen: "Unable to open PDF document.",
      errorRenderFailed: "Failed to render PDF",
      errorSslUntrusted:
        "SSL certificate is not trusted for this PDF URL. Use a publicly trusted HTTPS host, or open a local/base64 file.",
      errorUnsupportedScheme: "Unsupported PDF URI scheme.",
      errorEmptyDownload: "Downloaded PDF is empty",
      errorEmptyResponse: "Empty PDF response",
      errorHttpStatus: "HTTP {code} while downloading PDF",
      errorContentUri: "Unable to open content URI"
    )
  }

  static func format(_ template: String, _ values: [String: String]) -> String {
    var out = template
    for (key, value) in values {
      out = out.replacingOccurrences(of: "{\(key)}", with: value)
    }
    return out
  }
}

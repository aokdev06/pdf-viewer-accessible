import Foundation
import PDFKit
import UIKit

/// One VoiceOver reading target (paragraph or tagged image), bounds in PDF page space.
struct PdfReadingBlock {
  let pageIndex: Int
  let text: String
  /// PDF page coordinates (origin bottom-left).
  let boundsInPage: CGRect
  let isImage: Bool

  init(pageIndex: Int, text: String, boundsInPage: CGRect, isImage: Bool = false) {
    self.pageIndex = pageIndex
    self.text = text
    self.boundsInPage = boundsInPage
    self.isImage = isImage
  }
}

enum PdfReadingBlocks {
  /// Vertical gap (pt) above which consecutive lines become a new paragraph.
  private static let paragraphGapPt: CGFloat = 8
  /// Horizontal gap (pt) that separates table columns on a near-shared baseline.
  private static let columnGapPt: CGFloat = 22
  private static let sameBaselinePt: CGFloat = 3

  /// Extract reading-order paragraph + tagged image blocks for VoiceOver.
  static func extract(from document: PDFDocument) -> [PdfReadingBlock] {
    var out: [PdfReadingBlock] = []
    let figuresByPage = collectStructureFigures(from: document)

    for pageIndex in 0..<document.pageCount {
      guard let page = document.page(at: pageIndex) else { continue }
      let pageRect = page.bounds(for: .mediaBox)
      guard pageRect.width > 0, pageRect.height > 0 else { continue }

      var pageBlocks: [PdfReadingBlock] = []

      if let pageSelection = page.selection(for: pageRect) {
        let lines = pageSelection.selectionsByLine().filter { selection in
          let t = selection.string?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
          let b = selection.bounds(for: page)
          return !t.isEmpty && b.width > 0 && b.height > 0
        }

        if lines.isEmpty {
          if let text = page.string?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty {
            pageBlocks.append(
              PdfReadingBlock(
                pageIndex: pageIndex,
                text: text,
                boundsInPage: pageRect.insetBy(dx: 8, dy: 8)
              )
            )
          }
        } else {
          var group: [PDFSelection] = []

          func flush() {
            guard !group.isEmpty else { return }
            let parts = group.compactMap {
              $0.string?.trimmingCharacters(in: .whitespacesAndNewlines)
            }.filter { !$0.isEmpty }
            let joined = parts.joined(separator: " ")
            guard !joined.isEmpty else {
              group.removeAll()
              return
            }
            var union = CGRect.null
            for selection in group {
              let b = selection.bounds(for: page)
              union = union.isNull ? b : union.union(b)
            }
            if union.isNull {
              union = pageRect.insetBy(dx: 8, dy: 8)
            }
            pageBlocks.append(
              PdfReadingBlock(pageIndex: pageIndex, text: joined, boundsInPage: union)
            )
            group.removeAll()
          }

          for line in lines {
            guard let last = group.last else {
              group.append(line)
              continue
            }
            let prev = last.bounds(for: page)
            let next = line.bounds(for: page)
            // PDF y grows upward: a lower line on the page has a smaller maxY.
            let verticalGap = prev.maxY - next.maxY
            let baselineDelta = abs(prev.midY - next.midY)
            let horizontalGap = next.minX - prev.maxX

            let newParagraph = verticalGap > paragraphGapPt
            let newColumn =
              baselineDelta <= sameBaselinePt && horizontalGap > columnGapPt

            if newParagraph || newColumn {
              flush()
            }
            group.append(line)
          }
          flush()
        }
      }

      // Tagged figures / images (Android PdfTextBlocks parity).
      // Pair structure alts with drawn image placements so VoiceOver frames hit
      // the real graphic (Figure nodes often omit /A/BBox).
      let figures = figuresByPage[pageIndex] ?? []
      let placements = collectImagePlacements(document: document, pageIndex: pageIndex)
      var imageBlocks: [PdfReadingBlock] = []

      func appendImage(alt: String, bounds: CGRect) {
        if let existing = imageBlocks.firstIndex(where: {
          abs($0.boundsInPage.midX - bounds.midX) < 4
            && abs($0.boundsInPage.midY - bounds.midY) < 4
        }) {
          let current = imageBlocks[existing]
          let currentWeak =
            current.text.caseInsensitiveCompare("Image") == .orderedSame
          let incomingStrong = alt.caseInsensitiveCompare("Image") != .orderedSame
          if currentWeak && incomingStrong {
            imageBlocks[existing] = PdfReadingBlock(
              pageIndex: pageIndex,
              text: alt,
              boundsInPage: bounds,
              isImage: true
            )
          }
          return
        }
        imageBlocks.append(
          PdfReadingBlock(
            pageIndex: pageIndex,
            text: alt,
            boundsInPage: bounds,
            isImage: true
          )
        )
      }

      let pairCount = max(figures.count, placements.count)
      for offset in 0..<pairCount {
        let figure = offset < figures.count ? figures[offset] : nil
        let placement = offset < placements.count ? placements[offset] : nil
        let bounds: CGRect
        if let placement {
          bounds = placement
        } else if let figure, figure.pageResolved,
                  let box = figure.bounds, box.width > 1, box.height > 1 {
          bounds = box
        } else if let placementMatch = figure.flatMap({ fig -> CGRect? in
          guard let box = fig.bounds else { return nil }
          return placements.first(where: { rectsOverlap($0, box) })
        }) {
          bounds = placementMatch
        } else {
          // Fallback strip — used for unresolved-page figures (not their BBox).
          let below =
            pageBlocks.map(\.boundsInPage.minY).min().map { $0 - 84 } ?? (pageRect.height * 0.55)
          let y = max(pageRect.minY + 8, below - CGFloat(offset) * 80)
          bounds = CGRect(
            x: pageRect.minX + pageRect.width * 0.08,
            y: y,
            width: pageRect.width * 0.84,
            height: 72
          )
        }
        var alt = figure?.alt ?? "Image"
        if let placement,
           let matched = figures.first(where: {
             $0.pageResolved && ($0.bounds.map { rectsOverlap(placement, $0) } ?? false)
           }) {
          alt = matched.alt
        }
        appendImage(alt: alt, bounds: bounds)
      }
      pageBlocks.append(contentsOf: imageBlocks)

      // Reading order: top-to-bottom (high maxY first), then left-to-right.
      pageBlocks.sort {
        if abs($0.boundsInPage.maxY - $1.boundsInPage.maxY) > 2 {
          return $0.boundsInPage.maxY > $1.boundsInPage.maxY
        }
        return $0.boundsInPage.minX < $1.boundsInPage.minX
      }
      out.append(contentsOf: pageBlocks)
    }

    return out
  }

  // MARK: - Structure tree figures (CGPDF)

  private struct StructureFigure {
    let pageIndex: Int
    let alt: String
    let bounds: CGRect?
    /// True when /Pg (or an ancestor) resolved — structure BBox is trustworthy.
    let pageResolved: Bool
  }

  private static func rectsOverlap(_ a: CGRect, _ b: CGRect) -> Bool {
    let inter = a.intersection(b)
    guard !inter.isNull, inter.width > 1, inter.height > 1 else { return false }
    let smaller = min(a.width * a.height, b.width * b.height)
    guard smaller > 1 else { return false }
    return (inter.width * inter.height) / smaller >= 0.35
  }

  /// Prefer the live CGPDFDocument behind PDFKit (avoids dataRepresentation
  /// round-trips that can drop or rewrite the structure tree).
  private static func cgpdfDocument(from document: PDFDocument) -> CGPDFDocument? {
    for index in 0..<document.pageCount {
      guard let page = document.page(at: index),
            let pageRef = page.pageRef else { continue }
      return pageRef.document
    }
    // Fallback: re-serialize (may lose some structure metadata).
    guard let data = document.dataRepresentation(),
          let provider = CGDataProvider(data: data as CFData) else {
      return nil
    }
    return CGPDFDocument(provider)
  }

  /// Walk StructTreeRoot for Figure / Formula / Image nodes (Android parity).
  private static func collectStructureFigures(
    from document: PDFDocument
  ) -> [Int: [StructureFigure]] {
    guard let pdf = cgpdfDocument(from: document),
          let catalog = pdf.catalog else {
      return [:]
    }

    var structTree: CGPDFDictionaryRef?
    guard CGPDFDictionaryGetDictionary(catalog, "StructTreeRoot", &structTree),
          let root = structTree else {
      return [:]
    }

    var figures: [StructureFigure] = []
    walkStructure(node: root, pdf: pdf, inheritedPageIndex: nil, out: &figures)

    var byPage: [Int: [StructureFigure]] = [:]
    for figure in figures {
      byPage[figure.pageIndex, default: []].append(figure)
    }
    return byPage
  }

  private static func walkStructure(
    node: CGPDFDictionaryRef,
    pdf: CGPDFDocument,
    inheritedPageIndex: Int?,
    out: inout [StructureFigure]
  ) {
    let resolvedPage = structurePageIndex(from: node, pdf: pdf) ?? inheritedPageIndex

    var typeName: UnsafePointer<CChar>?
    if CGPDFDictionaryGetName(node, "S", &typeName), let typeName {
      let type = String(cString: typeName)
      let isFigure =
        type.caseInsensitiveCompare("Figure") == .orderedSame
        || type.caseInsensitiveCompare("Formula") == .orderedSame
        || type.caseInsensitiveCompare("Image") == .orderedSame
      if isFigure {
        let alt = structureAlt(from: node)
        let bounds = structureBBox(from: node)
        // Android defaults unknown /Pg to 0 so alts still pair with placements.
        // Only trust structure BBox when the page was actually resolved —
        // otherwise a later-page figure's box can overlap page-1 images.
        out.append(
          StructureFigure(
            pageIndex: resolvedPage ?? 0,
            alt: alt,
            bounds: bounds,
            pageResolved: resolvedPage != nil
          )
        )
      }
    }

    // Kids: array or single dictionary (indirect refs resolve via GetDictionary).
    var kidsArray: CGPDFArrayRef?
    if CGPDFDictionaryGetArray(node, "K", &kidsArray), let kidsArray {
      let count = CGPDFArrayGetCount(kidsArray)
      for i in 0..<count {
        var kidDict: CGPDFDictionaryRef?
        if CGPDFArrayGetDictionary(kidsArray, i, &kidDict), let kidDict {
          walkStructure(
            node: kidDict,
            pdf: pdf,
            inheritedPageIndex: resolvedPage,
            out: &out
          )
        }
      }
      return
    }

    var kidDict: CGPDFDictionaryRef?
    if CGPDFDictionaryGetDictionary(node, "K", &kidDict), let kidDict {
      walkStructure(
        node: kidDict,
        pdf: pdf,
        inheritedPageIndex: resolvedPage,
        out: &out
      )
    }
  }

  private static func structureAlt(from node: CGPDFDictionaryRef) -> String {
    if let alt = pdfString(from: node, key: "Alt"), !alt.isEmpty { return alt }
    if let actual = pdfString(from: node, key: "ActualText"), !actual.isEmpty { return actual }
    if let title = pdfString(from: node, key: "T"), !title.isEmpty { return title }
    return "Image"
  }

  private static func structurePageIndex(
    from node: CGPDFDictionaryRef,
    pdf: CGPDFDocument
  ) -> Int? {
    var pageDict: CGPDFDictionaryRef?
    guard CGPDFDictionaryGetDictionary(node, "Pg", &pageDict), let pageDict else {
      return nil
    }
    for index in 0..<pdf.numberOfPages {
      guard let page = pdf.page(at: index + 1),
            let dict = page.dictionary else { continue }
      if dict == pageDict {
        return index
      }
    }
    return nil
  }

  private static func structureBBox(from node: CGPDFDictionaryRef) -> CGRect? {
    // /A may be a single attribute dict or an array of them.
    var attrsList: [CGPDFDictionaryRef] = []
    var attrs: CGPDFDictionaryRef?
    if CGPDFDictionaryGetDictionary(node, "A", &attrs), let attrs {
      attrsList.append(attrs)
    } else {
      var array: CGPDFArrayRef?
      if CGPDFDictionaryGetArray(node, "A", &array), let array {
        let count = CGPDFArrayGetCount(array)
        for i in 0..<count {
          var item: CGPDFDictionaryRef?
          if CGPDFArrayGetDictionary(array, i, &item), let item {
            attrsList.append(item)
          }
        }
      }
    }

    for attrs in attrsList {
      var bboxArray: CGPDFArrayRef?
      guard CGPDFDictionaryGetArray(attrs, "BBox", &bboxArray), let bboxArray,
            CGPDFArrayGetCount(bboxArray) >= 4 else {
        continue
      }
      var values: [CGFloat] = []
      for i in 0..<4 {
        var number: CGPDFReal = 0
        if CGPDFArrayGetNumber(bboxArray, i, &number) {
          values.append(CGFloat(number))
        }
      }
      guard values.count == 4 else { continue }
      let minX = min(values[0], values[2])
      let minY = min(values[1], values[3])
      let maxX = max(values[0], values[2])
      let maxY = max(values[1], values[3])
      let rect = CGRect(x: minX, y: minY, width: maxX - minX, height: maxY - minY)
      if rect.width > 1, rect.height > 1 {
        return rect
      }
    }
    return nil
  }

  private static func pdfString(from dict: CGPDFDictionaryRef, key: String) -> String? {
    var object: CGPDFObjectRef?
    guard CGPDFDictionaryGetObject(dict, key, &object), let object else { return nil }
    let type = CGPDFObjectGetType(object)
    if type == .string {
      var stringRef: CGPDFStringRef?
      if CGPDFObjectGetValue(object, .string, &stringRef), let stringRef,
         let cf = CGPDFStringCopyTextString(stringRef) {
        return (cf as String).trimmingCharacters(in: .whitespacesAndNewlines)
      }
    }
    return nil
  }

  // MARK: - Image placements from content stream (Android ImagePlacementCollector parity)

  private struct PdfAffine {
    var a: CGFloat
    var b: CGFloat
    var c: CGFloat
    var d: CGFloat
    var e: CGFloat
    var f: CGFloat

    static let identity = PdfAffine(a: 1, b: 0, c: 0, d: 1, e: 0, f: 0)

    /// PDF `cm`: CTM = matrix × CTM.
    func concatenating(_ m: PdfAffine) -> PdfAffine {
      PdfAffine(
        a: m.a * a + m.b * c,
        b: m.a * b + m.b * d,
        c: m.c * a + m.d * c,
        d: m.c * b + m.d * d,
        e: m.e * a + m.f * c + e,
        f: m.e * b + m.f * d + f
      )
    }

    func transform(_ x: CGFloat, _ y: CGFloat) -> CGPoint {
      CGPoint(x: a * x + c * y + e, y: b * x + d * y + f)
    }

    /// Bounds of the unit square after this transform (image Do space).
    var unitSquareBounds: CGRect {
      let corners = [transform(0, 0), transform(1, 0), transform(0, 1), transform(1, 1)]
      let xs = corners.map(\.x)
      let ys = corners.map(\.y)
      let minX = xs.min() ?? 0
      let maxX = xs.max() ?? 0
      let minY = ys.min() ?? 0
      let maxY = ys.max() ?? 0
      return CGRect(x: minX, y: minY, width: maxX - minX, height: maxY - minY)
    }
  }

  /// Drawn image rectangles in PDF page space (origin bottom-left).
  private static func collectImagePlacements(
    document: PDFDocument,
    pageIndex: Int
  ) -> [CGRect] {
    let pageDict: CGPDFDictionaryRef?
    if let pdfPage = document.page(at: pageIndex),
       let pageRef = pdfPage.pageRef {
      pageDict = pageRef.dictionary
    } else if let pdf = cgpdfDocument(from: document),
              let page = pdf.page(at: pageIndex + 1) {
      pageDict = page.dictionary
    } else {
      pageDict = nil
    }
    guard let pageDict else { return [] }

    let imageNames = imageXObjectNames(from: pageDict)
    guard !imageNames.isEmpty else { return [] }

    let streams = contentStreams(from: pageDict)
    guard !streams.isEmpty else { return [] }

    var placements: [CGRect] = []
    for streamData in streams {
      guard let text = String(data: streamData, encoding: .isoLatin1) else { continue }
      placements.append(
        contentsOf: parseImagePlacements(from: text, imageNames: imageNames)
      )
    }

    // Deduplicate near-identical placements.
    var unique: [CGRect] = []
    for rect in placements where rect.width > 1 && rect.height > 1 {
      if unique.contains(where: {
        abs($0.midX - rect.midX) < 2 && abs($0.midY - rect.midY) < 2
      }) {
        continue
      }
      unique.append(rect)
    }
    return unique
  }

  private static func imageXObjectNames(from pageDict: CGPDFDictionaryRef) -> Set<String> {
    var resources: CGPDFDictionaryRef?
    guard CGPDFDictionaryGetDictionary(pageDict, "Resources", &resources),
          let resources else { return [] }
    var xObjects: CGPDFDictionaryRef?
    guard CGPDFDictionaryGetDictionary(resources, "XObject", &xObjects),
          let xObjects else { return [] }

    final class NameBox {
      var names = Set<String>()
    }
    let box = NameBox()
    CGPDFDictionaryApplyBlock(xObjects, { key, object, info in
      guard let info else { return true }
      let box = Unmanaged<NameBox>.fromOpaque(info).takeUnretainedValue()
      let name = String(cString: key)
      // Stream XObjects: subtype lives on the stream dictionary.
      if CGPDFObjectGetType(object) == .stream {
        var stream: CGPDFStreamRef?
        if CGPDFObjectGetValue(object, .stream, &stream), let stream,
           let streamDict = CGPDFStreamGetDictionary(stream) {
          var subtype: UnsafePointer<CChar>?
          if CGPDFDictionaryGetName(streamDict, "Subtype", &subtype),
             let subtype,
             String(cString: subtype) == "Image" {
            box.names.insert("/\(name)")
          }
        }
      } else if CGPDFObjectGetType(object) == .dictionary {
        var dict: CGPDFDictionaryRef?
        if CGPDFObjectGetValue(object, .dictionary, &dict), let dict {
          var subtype: UnsafePointer<CChar>?
          if CGPDFDictionaryGetName(dict, "Subtype", &subtype),
             let subtype,
             String(cString: subtype) == "Image" {
            box.names.insert("/\(name)")
          }
        }
      }
      return true
    }, Unmanaged.passUnretained(box).toOpaque())
    return box.names
  }

  private static func contentStreams(from pageDict: CGPDFDictionaryRef) -> [Data] {
    var object: CGPDFObjectRef?
    guard CGPDFDictionaryGetObject(pageDict, "Contents", &object), let object else {
      return []
    }
    var out: [Data] = []
    switch CGPDFObjectGetType(object) {
    case .stream:
      if let data = dataFromPDFStreamObject(object) {
        out.append(data)
      }
    case .array:
      var array: CGPDFArrayRef?
      if CGPDFObjectGetValue(object, .array, &array), let array {
        let count = CGPDFArrayGetCount(array)
        for i in 0..<count {
          var item: CGPDFObjectRef?
          if CGPDFArrayGetObject(array, i, &item), let item,
             let data = dataFromPDFStreamObject(item) {
            out.append(data)
          }
        }
      }
    default:
      break
    }
    return out
  }

  private static func dataFromPDFStreamObject(_ object: CGPDFObjectRef) -> Data? {
    var stream: CGPDFStreamRef?
    guard CGPDFObjectGetType(object) == .stream,
          CGPDFObjectGetValue(object, .stream, &stream),
          let stream else { return nil }
    var format = CGPDFDataFormat.raw
    guard let cfData = CGPDFStreamCopyData(stream, &format) else { return nil }
    return cfData as Data
  }

  /// Blank PDF string literals and comments so tokens inside them are ignored.
  private static func sanitizeContentStream(_ content: String) -> String {
    var out = ""
    out.reserveCapacity(content.count)
    var i = content.startIndex
    while i < content.endIndex {
      let ch = content[i]
      if ch == "%" {
        while i < content.endIndex, content[i] != "\n", content[i] != "\r" {
          out.append(" ")
          i = content.index(after: i)
        }
        continue
      }
      if ch == "(" {
        out.append(" ")
        i = content.index(after: i)
        var depth = 1
        while i < content.endIndex, depth > 0 {
          let c = content[i]
          if c == "\\" {
            out.append(" ")
            i = content.index(after: i)
            if i < content.endIndex {
              out.append(" ")
              i = content.index(after: i)
            }
            continue
          }
          if c == "(" { depth += 1 }
          if c == ")" { depth -= 1 }
          out.append(" ")
          i = content.index(after: i)
        }
        continue
      }
      out.append(ch)
      i = content.index(after: i)
    }
    return out
  }

  private static func parseImagePlacements(
    from content: String,
    imageNames: Set<String>
  ) -> [CGRect] {
    var placements: [CGRect] = []
    var ctm = PdfAffine.identity
    var stack: [PdfAffine] = []
    var numbers: [CGFloat] = []
    var pendingName: String?

    let sanitized = sanitizeContentStream(content)
    let pattern =
      #"(/[^\s<>\[\](){}/%]+)|([+-]?(?:\d+\.\d*|\.\d+|\d+)(?:[eE][+-]?\d+)?)|([A-Za-z*]+)"#
    guard let regex = try? NSRegularExpression(pattern: pattern) else { return [] }
    let ns = sanitized as NSString
    let matches = regex.matches(in: sanitized, range: NSRange(location: 0, length: ns.length))

    for match in matches {
      if match.range(at: 1).location != NSNotFound {
        pendingName = ns.substring(with: match.range(at: 1))
        continue
      }
      if match.range(at: 2).location != NSNotFound {
        let raw = ns.substring(with: match.range(at: 2))
        if let value = Double(raw) {
          numbers.append(CGFloat(value))
        }
        continue
      }
      guard match.range(at: 3).location != NSNotFound else { continue }
      let op = ns.substring(with: match.range(at: 3))

      switch op {
      case "q":
        stack.append(ctm)
        numbers.removeAll(keepingCapacity: true)
        pendingName = nil
      case "Q":
        if let previous = stack.popLast() {
          ctm = previous
        }
        numbers.removeAll(keepingCapacity: true)
        pendingName = nil
      case "cm":
        if numbers.count >= 6 {
          let slice = Array(numbers.suffix(6))
          let matrix = PdfAffine(
            a: slice[0], b: slice[1], c: slice[2],
            d: slice[3], e: slice[4], f: slice[5]
          )
          ctm = ctm.concatenating(matrix)
        }
        numbers.removeAll(keepingCapacity: true)
        pendingName = nil
      case "Do":
        if let name = pendingName, imageNames.contains(name) {
          let bounds = ctm.unitSquareBounds
          if bounds.width > 1, bounds.height > 1 {
            placements.append(bounds)
          }
        }
        numbers.removeAll(keepingCapacity: true)
        pendingName = nil
      default:
        // Consumed by text/path ops — drop pending numbers/name to avoid false cm.
        if op == "Td" || op == "TD" || op == "Tm" || op == "Tj" || op == "TJ"
          || op == "T*" || op == "m" || op == "l" || op == "c" || op == "v"
          || op == "y" || op == "re" || op == "h" || op == "S" || op == "s"
          || op == "f" || op == "F" || op == "f*" || op == "B" || op == "b"
          || op == "B*" || op == "b*" || op == "n" || op == "W" || op == "W*"
          || op == "gs" || op == "rg" || op == "RG" || op == "g" || op == "G"
          || op == "k" || op == "K" || op == "cs" || op == "CS" || op == "sc"
          || op == "SC" || op == "scn" || op == "SCN" || op == "w" || op == "J"
          || op == "j" || op == "M" || op == "d" || op == "ri" || op == "i"
          || op == "Tr" || op == "Ts" || op == "Tw" || op == "Tc" || op == "TL"
          || op == "Tf" || op == "BT" || op == "ET" || op == "BMC" || op == "BDC"
          || op == "EMC" || op == "MP" || op == "DP" {
          numbers.removeAll(keepingCapacity: true)
          pendingName = nil
        }
      }
    }
    return placements
  }
}

/// VoiceOver focus target for one reading block; frame tracks live PDFView zoom/scroll.
final class PdfReadingAccessibilityElement: UIAccessibilityElement {
  let block: PdfReadingBlock
  private weak var pdfView: PDFView?
  /// Forward VO escape to the host so reading mode can restore the gateway.
  var onEscape: (() -> Bool)?

  init(block: PdfReadingBlock, pdfView: PDFView, container: UIView) {
    self.block = block
    self.pdfView = pdfView
    super.init(accessibilityContainer: container)
    accessibilityTraits = block.isImage ? .image : .staticText
    accessibilityLabel = block.text
  }

  override var accessibilityFrame: CGRect {
    get {
      guard let pdfView,
            let page = pdfView.document?.page(at: block.pageIndex) else {
        return .null
      }
      let inView = pdfView.convert(block.boundsInPage, from: page)
      let inScreen = pdfView.convert(inView, to: nil)
      return inScreen.insetBy(dx: -2, dy: -4)
    }
    set { /* live frame is computed from PDFView */ }
  }

  override func accessibilityPerformEscape() -> Bool {
    if let onEscape, onEscape() {
      return true
    }
    return super.accessibilityPerformEscape()
  }

  override func accessibilityElementDidBecomeFocused() {
    guard let pdfView,
          let page = pdfView.document?.page(at: block.pageIndex) else { return }
    let inView = pdfView.convert(block.boundsInPage, from: page)
    let visible = pdfView.bounds.insetBy(dx: 0, dy: 32)
    if visible.contains(inView.insetBy(dx: 4, dy: 4)) { return }

    let destPoint = CGPoint(x: block.boundsInPage.minX, y: block.boundsInPage.maxY)
    pdfView.go(to: PDFDestination(page: page, at: destPoint))
  }
}

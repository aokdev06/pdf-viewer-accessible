# Scope — react-native-accessible-pdf

## Goal

Ship a React Native PDF viewer that is usable with VoiceOver and TalkBack, without wrapping `react-native-pdf` or similar bitmap-only libraries.

## v1 — included

- Platforms: **iOS** and **Android**
- Package: Nitro View (`kotlin-swift`)
- Public API:
  - `source` — `{ uri }` or `{ base64 }`
  - `renderActivityIndicator` — custom loading UI
  - `onPageChanged(page, numberOfPages)`
  - `onError({ message, code? })`
- Visual rendering: **always** show the PDF on screen (accessible or not)
- Accessibility:
  - Tagged / structured PDF → content readable by screen readers (native reading order)
  - Non-tagged PDF → VoiceOver / TalkBack announce only **document title** (fallback: file name / “PDF document”) + **“Bu PDF erişilebilir değil”**; page bitmaps remain visible but are hidden from the accessibility tree
- Basic viewer chrome (scroll / zoom) as native defaults

## v1 — out of scope

- Flutter package (see [flutter-roadmap.md](flutter-roadmap.md))
- Form fill, text selection, search, password-protected PDFs, thumbnail strip
- Web / Windows / macOS
- Wrapper around `react-native-pdf` or other third-party viewers

## Current milestone

- Library scaffold + Expo example
- JS `PdfViewer` API surface
- iOS PDFKit + Android PdfRenderer visual rendering for uri/base64
- Non-accessible PDFs: visible on screen; screen readers get title + notice only
- Tagged detection via `/StructTreeRoot`

## Next milestones

1. Richer tagged PDF accessibility tree on both platforms
2. Live `onPageChanged` polish / zoom gestures
3. Example VoiceOver / TalkBack verification checklist
4. Flutter package

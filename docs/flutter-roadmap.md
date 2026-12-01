# Flutter roadmap

React Native is the first target. Flutter will follow once RN v1 accessibility behavior is proven on iOS and Android.

## Planned approach

- Separate Flutter plugin (or monorepo package) with the **same product rules**:
  - Tagged PDF → screen-reader content
  - Non-accessible PDF → title + “Bu PDF erişilebilir değil”
- Mirror the RN public API where it fits Flutter idioms:
  - `source` (uri / base64)
  - loading builder (equivalent of `renderActivityIndicator`)
  - `onPageChanged`
  - `onError`
- Reuse platform knowledge from the RN native layer (PDFKit on iOS; Android accessibility tree strategy), not the Nitro/JS bridge.

## Not started

No Flutter code or pubspec in this repository yet.

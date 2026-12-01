# react-native-accessible-pdf

Accessible PDF viewer for React Native (iOS & Android). Built as a **Nitro View** with Swift (PDFKit) and Kotlin (`PdfRenderer` + text extraction).

Most React Native PDF viewers paint pages as bitmaps, so VoiceOver and TalkBack cannot read the document. This library keeps a full visual render **and** exposes reading-order content when the PDF is tagged and/or has extractable text.

<p align="center">
  <img src="https://raw.githubusercontent.com/aokdev06/pdf-viewer-accessible/main/docs/images/demo-list.png" alt="Example app demo PDF list" width="220" />
  &nbsp;
  <img src="https://raw.githubusercontent.com/aokdev06/pdf-viewer-accessible/main/docs/images/accessible-badge.png" alt="Accessible badge on a loaded PDF" width="220" />
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/aokdev06/pdf-viewer-accessible/main/docs/images/reading-mode.png" alt="Reading mode with paragraph focus targets" width="220" />
  &nbsp;
  <img src="https://raw.githubusercontent.com/aokdev06/pdf-viewer-accessible/main/docs/images/table-focus.png" alt="Table rows exposed as screen-reader nodes" width="220" />
</p>

## Minimum requirements

| Requirement     | Detail                                                                      |
| --------------- | --------------------------------------------------------------------------- |
| React Native    | **New Architecture** (Fabric) required                                      |
| Peer dependency | [`react-native-nitro-modules`](https://github.com/mrousavy/nitro) `^0.37.2` |
| Android         | `minSdkVersion` **24**                                                      |
| iOS             | **15.1+** (React Native 0.88 / Expo SDK 58 baseline)                        |
| Expo            | Development build / prebuild — **not** Expo Go                              |
| Platforms       | iOS and Android (web fallback is a non-functional placeholder)              |

## Install

```sh
npm install react-native-accessible-pdf react-native-nitro-modules
# or
yarn add react-native-accessible-pdf react-native-nitro-modules
```

Rebuild the native app after install (`npx pod-install` on iOS, Gradle sync on Android).

### Integrating into an existing app

| Step | What to do |
| ---- | ---------- |
| New Architecture | Fabric / New Arch must be **on** (`newArchEnabled=true` on Android; iOS New Arch build). |
| Peer package | Install `react-native-nitro-modules` alongside this library (autolinking). |
| Native rebuild | After adding either package, run a full native rebuild (`pod-install` + iOS build; Android Gradle sync / rebuild). Expo Go is not supported — use a development build / prebuild. |
| SDK floors | Android `minSdkVersion` ≥ **24**; iOS deployment target ≥ **15.1**. |
| Remote PDFs | Android apps need the usual `INTERNET` permission. iOS uses normal App Transport Security (HTTPS or your existing ATS exceptions). |
| Android minify / R8 | If `minifyEnabled` is true in release, **no app-side ProGuard edits are required**. This package ships `consumer-rules.pro` (Nitro HybridView / JNI + pdfbox-android keep rules); Gradle applies them via `consumerProguardFiles`. |

## Usage

### Basic

```tsx
import { PdfViewer } from 'react-native-accessible-pdf';

export function DocumentScreen() {
  return (
    <PdfViewer
      source={{ uri: 'https://example.com/document.pdf' }}
      // or: source={{ base64: '...' }}
      style={{ flex: 1 }}
      onPageChanged={(page, numberOfPages) => {
        console.log(`Page ${page} of ${numberOfPages}`);
      }}
      onAccessibilityChanged={(isAccessible) => {
        console.log(isAccessible ? 'readable' : 'not accessible');
      }}
      onError={(error) => {
        console.error(error.code, error.message);
      }}
    />
  );
}
```

### Localization (English / Turkish / custom)

Built-in presets: `en` (default) and `tr`. Pass `locale` and/or partial `messages` overrides. Any language can be added by supplying a full `AccessiblePdfMessages` object (or overriding keys on top of a preset).

```tsx
import {
  PdfViewer,
  tr,
  type AccessiblePdfMessages,
} from 'react-native-accessible-pdf';

// Turkish preset
<PdfViewer source={source} locale="tr" style={{ flex: 1 }} />

// Custom language (example: German) — start from English and override keys
const de: Partial<AccessiblePdfMessages> = {
  loadingPdf: 'PDF wird geladen',
  notAccessibleLabel: '{title}. Dieses PDF ist nicht barrierefrei.',
  doubleTapToRead: 'Doppeltippen, um das Dokument zu lesen',
  readingModeHint: 'Lesemodus. Wischen Sie, um durch das Dokument zu navigieren.',
};

<PdfViewer source={source} locale="en" messages={de} style={{ flex: 1 }} />

// Or replace the entire table
<PdfViewer source={source} messages={{ ...tr, loadingPdf: 'Özel yükleme…' }} />
```

Placeholders available in templates: `{title}`, `{page}`, `{pageCount}`, `{alt}`, `{detail}`, `{code}`.

Exported helpers: `en`, `tr`, `resolveMessages`, `formatMessage`.

### Custom loading UI

```tsx
<PdfViewer
  source={source}
  renderActivityIndicator={() => <MySpinner />}
  style={{ flex: 1 }}
/>
```

## Props

| Prop                      | Type                                  | Description                                                                     |
| ------------------------- | ------------------------------------- | ------------------------------------------------------------------------------- |
| `source`                  | `{ uri?: string; base64?: string }`   | Remote/local URI or base64 PDF                                                  |
| `locale`                  | `'en' \| 'tr' \| string`              | Message preset (unknown → English). Default: `'en'`                             |
| `messages`                | `Partial<AccessiblePdfMessages>`      | Overrides merged onto the locale preset                                         |
| `style`                   | `StyleProp<ViewStyle>`                | Container style                                                                 |
| `renderActivityIndicator` | `() => ReactNode`                     | Custom loading UI (default: `ActivityIndicator`)                                |
| `enableDoubleTapZoom`      | `boolean`                             | Double-tap toggles zoom (fit ↔ ~2×, animated). Pinch zoom is always on. Default: `true` |
| `onPageChanged`           | `(page, numberOfPages) => void`       | Visible page (1-based) and total pages                                          |
| `onError`                 | `(error: { message; code? }) => void` | Load / render failures (`code` is stable English; `message` follows `messages`) |
| `onAccessibilityChanged`  | `(isAccessible: boolean) => void`     | `true` when tagged and/or extractable text is available                         |

## Accessibility behavior

| PDF type                                           | Visual          | Screen reader                                                                                                                            |
| -------------------------------------------------- | --------------- | ---------------------------------------------------------------------------------------------------------------------------------------- |
| Tagged (`/StructTreeRoot`) and/or extractable text | Always rendered | Gateway announcement → double-tap enters **reading mode** with paragraph / image / table-row nodes (TalkBack) or PDFKit tree (VoiceOver) |
| Image-only / no extractable text                   | Always rendered | Title + “not accessible” notice only; page content is hidden from the a11y tree                                                          |

## Sample documents

The example app ships:

| Sample                           | Distribution         | Notes                                       |
| -------------------------------- | -------------------- | ------------------------------------------- |
| PDFreactor accessibility demo    | Bundled + remote URL | Public vendor sample for tagged PDF testing |
| Project-owned “Erişilebilir PDF” | Bundled              | Small tagged sample owned by this project   |

Do not bundle third-party branded PDFs (for example internal corporate hosts) when publishing this package.

## Example app

```sh
yarn
yarn example ios
# or
yarn example android
```

The example uses an Expo development build / prebuild (native Nitro view).

- **Open URL** / **Open file** — load any remote or on-device PDF (in addition to the built-in samples)
- **EN / TR** — switch localized screen-reader announcements on the viewer screen

## Development

```sh
yarn
yarn nitrogen   # regenerate Nitro bindings after *.nitro.ts changes
yarn typecheck
yarn lint
yarn test
```

## Scope

See [docs/scope.md](docs/scope.md) for v1 in/out. Flutter is planned later — [docs/flutter-roadmap.md](docs/flutter-roadmap.md).

## License

MIT

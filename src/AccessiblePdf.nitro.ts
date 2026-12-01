import type {
  HybridView,
  HybridViewMethods,
  HybridViewProps,
} from 'react-native-nitro-modules';
import type { AccessiblePdfMessages } from './messages';

/**
 * PDF input. Provide either a remote/local `uri` or a `base64` payload.
 */
export interface PdfSource {
  uri?: string;
  base64?: string;
}

export interface PdfError {
  message: string;
  code?: string;
}

export interface AccessiblePdfProps extends HybridViewProps {
  source: PdfSource;
  /**
   * Fully resolved localization table (see `resolveMessages`).
   * Always passed from `PdfViewer` so native code never hardcodes UI copy.
   */
  messages: AccessiblePdfMessages;
  /**
   * When true, double-tapping the PDF toggles zoom (fit ↔ ~2×, animated).
   * Pinch-to-zoom works regardless. Ignored while VoiceOver / TalkBack
   * exploration owns the gesture.
   */
  enableDoubleTapZoom: boolean;
  onPageChanged?: (page: number, numberOfPages: number) => void;
  onError?: (error: PdfError) => void;
  /**
   * Fired after native inspection. `true` when the PDF is screen-reader readable:
   * tagged (`/StructTreeRoot`) and/or has extractable text (same as selectable text in Chrome).
   */
  onAccessibilityChanged?: (isAccessible: boolean) => void;
}

export interface AccessiblePdfMethods extends HybridViewMethods {}

export type AccessiblePdf = HybridView<
  AccessiblePdfProps,
  AccessiblePdfMethods
>;

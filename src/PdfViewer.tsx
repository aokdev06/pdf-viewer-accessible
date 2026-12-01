import {
  useCallback,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from 'react';
import {
  AccessibilityInfo,
  ActivityIndicator,
  StyleSheet,
  View,
  type StyleProp,
  type ViewStyle,
} from 'react-native';
import { callback } from 'react-native-nitro-modules';
import type { PdfError, PdfSource } from './AccessiblePdf.nitro';
import { AccessiblePdfView } from './AccessiblePdfView';
import {
  resolveMessages,
  type AccessiblePdfMessages,
  type LocaleCode,
} from './messages';

export type { PdfError, PdfSource };

export type PdfViewerProps = {
  /**
   * PDF source. Pass `{ uri }` for a remote/local file, or `{ base64 }` for
   * an encoded document.
   */
  source: PdfSource;
  style?: StyleProp<ViewStyle>;
  /**
   * Built-in message preset. Defaults to `'en'`. Unknown values fall back to English.
   */
  locale?: LocaleCode | string;
  /**
   * Partial or full overrides applied on top of the selected locale preset.
   * Use this to add another language or customize individual strings.
   */
  messages?: Partial<AccessiblePdfMessages>;
  /**
   * Custom loading UI. Defaults to React Native's ActivityIndicator.
   */
  renderActivityIndicator?: () => ReactNode;
  /**
   * Double-tap to toggle zoom (fit ↔ ~2×, animated). Pinch-to-zoom is always on.
   * Defaults to `true`.
   */
  enableDoubleTapZoom?: boolean;
  /**
   * Fired when the visible page changes. `page` is 1-based.
   */
  onPageChanged?: (page: number, numberOfPages: number) => void;
  /**
   * Fired when the document fails to load or render.
   */
  onError?: (error: PdfError) => void;
  /**
   * Fired when the PDF is screen-reader readable (tagged and/or extractable text).
   */
  onAccessibilityChanged?: (isAccessible: boolean) => void;
};

function sourceKey(source: PdfSource): string {
  if (source.uri) {
    return `uri:${source.uri}`;
  }
  if (source.base64) {
    return `base64:${source.base64.length}:${source.base64.slice(0, 32)}`;
  }
  return 'empty';
}

/**
 * Accessible PDF viewer for React Native.
 *
 * PDFs are always rendered visually. Tagged / structured PDFs expose content
 * to VoiceOver and TalkBack. Non-accessible PDFs stay on screen, but screen
 * readers only hear the document title plus that the file is not
 * accessibility-compliant (handled on the native side).
 */
export function PdfViewer({
  source,
  style,
  locale = 'en',
  messages: messageOverrides,
  renderActivityIndicator,
  enableDoubleTapZoom = true,
  onPageChanged,
  onError,
  onAccessibilityChanged,
}: PdfViewerProps) {
  const [loading, setLoading] = useState(true);
  const key = useMemo(() => sourceKey(source), [source]);
  const resolvedMessages = useMemo(
    () => resolveMessages(locale, messageOverrides),
    [locale, messageOverrides]
  );

  useEffect(() => {
    setLoading(true);
  }, [key]);

  // Announce as soon as the loading overlay appears (TalkBack / VoiceOver).
  useEffect(() => {
    if (!loading) {
      return;
    }
    AccessibilityInfo.announceForAccessibility(resolvedMessages.loadingPdf);
  }, [loading, key, resolvedMessages.loadingPdf]);

  const handlePageChanged = useCallback(
    (page: number, numberOfPages: number) => {
      setLoading(false);
      onPageChanged?.(page, numberOfPages);
    },
    [onPageChanged]
  );

  const handleError = useCallback(
    (error: PdfError) => {
      setLoading(false);
      onError?.(error);
    },
    [onError]
  );

  const handleAccessibilityChanged = useCallback(
    (isAccessible: boolean) => {
      onAccessibilityChanged?.(isAccessible);
    },
    [onAccessibilityChanged]
  );

  const onPageChangedCallback = useMemo(
    () => callback(handlePageChanged),
    [handlePageChanged]
  );

  const onErrorCallback = useMemo(() => callback(handleError), [handleError]);

  const onAccessibilityChangedCallback = useMemo(
    () => callback(handleAccessibilityChanged),
    [handleAccessibilityChanged]
  );

  return (
    // Keep the RN wrapper out of the a11y tree so native gateway / reading
    // blocks (VoiceOver swipe targets) are reachable — same idea as Android
    // importantForAccessibility on the host view.
    <View
      style={[styles.container, style]}
      accessible={false}
      importantForAccessibility="yes"
    >
      <AccessiblePdfView
        source={source}
        messages={resolvedMessages}
        enableDoubleTapZoom={enableDoubleTapZoom}
        style={StyleSheet.absoluteFill}
        onPageChanged={onPageChangedCallback}
        onError={onErrorCallback}
        onAccessibilityChanged={onAccessibilityChangedCallback}
      />
      {loading ? (
        <View
          style={styles.loading}
          accessible
          accessibilityRole="progressbar"
          accessibilityLabel={resolvedMessages.loadingPdf}
          accessibilityLiveRegion="polite"
          importantForAccessibility="yes"
        >
          {renderActivityIndicator?.() ?? <ActivityIndicator size="large" />}
        </View>
      ) : null}
    </View>
  );
}

const styles = StyleSheet.create({
  container: {
    flex: 1,
    overflow: 'hidden',
  },
  loading: {
    ...StyleSheet.absoluteFill,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255, 255, 255, 0.72)',
  },
});

import { View, type StyleProp, type ViewStyle } from 'react-native';
import type { AccessiblePdfProps } from './AccessiblePdf.nitro';
import { resolveMessages } from './messages';

type Props = Omit<
  AccessiblePdfProps,
  'onPageChanged' | 'onError' | 'onAccessibilityChanged' | 'messages'
> & {
  style?: StyleProp<ViewStyle>;
  messages?: AccessiblePdfProps['messages'];
  // Native builds accept Nitro `callback(...)` wrappers; keep web typings loose.
  onPageChanged?: object;
  onError?: object;
  onAccessibilityChanged?: object;
};

/**
 * Web / non-native fallback. Native platforms use AccessiblePdfView.native.tsx.
 */
export function AccessiblePdfView({ style, messages }: Props) {
  const label =
    messages?.pdfUnavailable ?? resolveMessages('en').pdfUnavailable;
  return <View style={style} accessibilityLabel={label} />;
}

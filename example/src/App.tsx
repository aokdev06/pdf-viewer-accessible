import { Ionicons } from '@expo/vector-icons';
import { Asset } from 'expo-asset';
import * as DocumentPicker from 'expo-document-picker';
import { StatusBar } from 'expo-status-bar';
import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  AccessibilityInfo,
  ActivityIndicator,
  Alert,
  BackHandler,
  FlatList,
  KeyboardAvoidingView,
  Modal,
  Platform,
  Pressable,
  StyleSheet,
  Text,
  TextInput,
  View,
} from 'react-native';
import { SafeAreaProvider, SafeAreaView } from 'react-native-safe-area-context';
import {
  PdfViewer,
  resolveMessages,
  type LocaleCode,
  type PdfSource,
} from 'react-native-accessible-pdf';
import pdfreactorAccessibility from '../assets/pdfs/pdfreactor-accessibility.pdf';
import erisilebilirPdf from '../assets/pdfs/erisilebilir-pdf.pdf';

type DemoPdf = {
  id: string;
  title: string;
  description: string;
  /** Remote URL and/or bundled module asset. */
  uri?: string;
  module?: number;
  /** User-added entry; can be removed from the list. */
  custom?: boolean;
};

/**
 * Sample documents for the example app:
 * - Bundled: PDFreactor public accessibility demo + project-owned tagged PDF.
 * - Remote links are not redistributed; they open from the publisher's host.
 *
 * Source: https://www.pdfreactor.com/product/samples/accessibility/accessibility.pdf
 */
const ACCESSIBLE_PDF_URL =
  'https://www.pdfreactor.com/product/samples/accessibility/accessibility.pdf';

const BUILTIN_PDFS: DemoPdf[] = [
  {
    id: 'pdfreactor-accessibility-url',
    title: 'Tagged accessibility sample (URL)',
    description: 'PDFreactor tagged / accessible PDF',
    uri: ACCESSIBLE_PDF_URL,
  },
  {
    id: 'pdfreactor-accessibility-local',
    title: 'Tagged accessibility sample (local)',
    description: 'Same tagged PDF bundled in the app',
    module: pdfreactorAccessibility,
  },
  {
    id: 'custom-pdf',
    title: 'Erişilebilir PDF (TR)',
    description: 'Project-owned tagged sample',
    module: erisilebilirPdf,
  },
];

function fileNameFromUri(uri: string): string {
  try {
    const cleaned = uri.split('?')[0] ?? uri;
    const part = cleaned.split('/').pop() ?? 'document.pdf';
    return decodeURIComponent(part) || 'document.pdf';
  } catch {
    return 'document.pdf';
  }
}

function normalizePdfUrl(raw: string): string | null {
  const trimmed = raw.trim();
  if (!trimmed) {
    return null;
  }
  if (/^https?:\/\//i.test(trimmed)) {
    return trimmed;
  }
  if (trimmed.startsWith('file://') || trimmed.startsWith('content://')) {
    return trimmed;
  }
  if (trimmed.startsWith('/')) {
    return `file://${trimmed}`;
  }
  // Allow pasting hosts without a scheme.
  if (trimmed.includes('.') && !trimmed.includes(' ')) {
    return `https://${trimmed}`;
  }
  return null;
}

export default function App() {
  return (
    <SafeAreaProvider>
      <StatusBar style="dark" />
      <AppContent />
    </SafeAreaProvider>
  );
}

function AppContent() {
  const [customPdfs, setCustomPdfs] = useState<DemoPdf[]>([]);
  const [selected, setSelected] = useState<DemoPdf | null>(null);
  const [source, setSource] = useState<PdfSource | null>(null);
  const [status, setStatus] = useState('Select a PDF');
  const [resolving, setResolving] = useState(false);
  const [isAccessible, setIsAccessible] = useState<boolean | null>(null);
  const [locale, setLocale] = useState<LocaleCode>('en');
  const [urlModalVisible, setUrlModalVisible] = useState(false);
  const [urlDraft, setUrlDraft] = useState('');

  const pdfList = useMemo(() => [...customPdfs, ...BUILTIN_PDFS], [customPdfs]);
  const uiMessages = useMemo(() => resolveMessages(locale), [locale]);

  useEffect(() => {
    if (!selected) {
      return;
    }

    const subscription = BackHandler.addEventListener(
      'hardwareBackPress',
      () => {
        setSelected(null);
        setIsAccessible(null);
        return true;
      }
    );

    return () => subscription.remove();
  }, [selected]);

  useEffect(() => {
    if (!resolving) {
      return;
    }
    AccessibilityInfo.announceForAccessibility(uiMessages.loadingPdf);
  }, [resolving, uiMessages.loadingPdf]);

  useEffect(() => {
    let cancelled = false;

    async function resolveSource() {
      if (!selected) {
        setSource(null);
        setStatus('Select a PDF');
        return;
      }

      setResolving(true);
      setIsAccessible(null);
      setStatus(`Opening ${selected.title}…`);

      try {
        if (selected.uri) {
          if (cancelled) {
            return;
          }
          setSource({ uri: selected.uri });
          setStatus('Loading…');
          return;
        }

        if (selected.module == null) {
          throw new Error('Demo PDF has neither uri nor module');
        }

        const asset = Asset.fromModule(selected.module);
        await asset.downloadAsync();
        if (cancelled) {
          return;
        }

        const uri = asset.localUri ?? asset.uri;
        if (!uri) {
          throw new Error('Could not resolve local PDF URI');
        }

        setSource({ uri });
        setStatus('Loading…');
      } catch (error) {
        if (cancelled) {
          return;
        }
        const message =
          error instanceof Error ? error.message : 'Failed to open PDF';
        setSource(null);
        setStatus(`Error: ${message}`);
      } finally {
        if (!cancelled) {
          setResolving(false);
        }
      }
    }

    resolveSource();
    return () => {
      cancelled = true;
    };
  }, [selected]);

  const openPdf = useCallback((item: DemoPdf) => {
    setSelected(item);
  }, []);

  const addAndOpen = useCallback(
    (item: DemoPdf) => {
      setCustomPdfs((prev) => [item, ...prev.filter((p) => p.id !== item.id)]);
      openPdf(item);
    },
    [openPdf]
  );

  const openFromUrl = useCallback(() => {
    const uri = normalizePdfUrl(urlDraft);
    if (!uri) {
      Alert.alert('Invalid URL', 'Enter a full http(s) link to a PDF file.');
      return;
    }
    const title = fileNameFromUri(uri);
    setUrlModalVisible(false);
    setUrlDraft('');
    addAndOpen({
      id: `url-${Date.now()}`,
      title,
      description: 'Opened from URL',
      uri,
      custom: true,
    });
  }, [addAndOpen, urlDraft]);

  const openFromFile = useCallback(async () => {
    try {
      const result = await DocumentPicker.getDocumentAsync({
        type: 'application/pdf',
        copyToCacheDirectory: true,
        multiple: false,
      });
      if (result.canceled || !result.assets?.[0]) {
        return;
      }
      const asset = result.assets[0];
      const uri = asset.uri;
      const title = asset.name?.trim() || fileNameFromUri(uri);
      addAndOpen({
        id: `file-${Date.now()}`,
        title,
        description: 'Opened from device storage',
        uri,
        custom: true,
      });
    } catch (error) {
      const message =
        error instanceof Error
          ? error.message
          : 'Could not open the file picker';
      Alert.alert('File picker', message);
    }
  }, [addAndOpen]);

  const removeCustom = useCallback((id: string) => {
    setCustomPdfs((prev) => prev.filter((item) => item.id !== id));
  }, []);

  const onPageChanged = useCallback((page: number, numberOfPages: number) => {
    setStatus(`Page ${page} / ${numberOfPages}`);
  }, []);

  const onError = useCallback((error: { message: string; code?: string }) => {
    setIsAccessible(null);
    setStatus(`Error${error.code ? ` (${error.code})` : ''}: ${error.message}`);
  }, []);

  const onAccessibilityChanged = useCallback((accessible: boolean) => {
    setIsAccessible(accessible);
  }, []);

  if (selected) {
    return (
      <SafeAreaView
        style={styles.safe}
        edges={['top', 'right', 'bottom', 'left']}
      >
        <View style={styles.header}>
          <Pressable
            accessibilityRole="button"
            accessibilityLabel="Back to PDF list"
            hitSlop={8}
            onPress={() => {
              setSelected(null);
              setIsAccessible(null);
            }}
            style={({ pressed }) => [
              styles.backButton,
              pressed ? styles.backButtonPressed : null,
            ]}
          >
            <Ionicons
              name={Platform.OS === 'ios' ? 'chevron-back' : 'arrow-back'}
              size={22}
              color="#0b57d0"
            />
            <Text style={styles.backText}>List</Text>
          </Pressable>
          <Text
            accessible={false}
            importantForAccessibility="no"
            style={styles.headerTitle}
            numberOfLines={1}
          >
            {selected.title}
          </Text>
          <View style={styles.localeToggle}>
            {(['en', 'tr'] as LocaleCode[]).map((code) => {
              const active = locale === code;
              return (
                <Pressable
                  key={code}
                  accessibilityRole="button"
                  accessibilityState={{ selected: active }}
                  accessibilityLabel={`Use ${code === 'en' ? 'English' : 'Turkish'} messages`}
                  onPress={() => setLocale(code)}
                  style={[
                    styles.localeChip,
                    active ? styles.localeChipActive : null,
                  ]}
                >
                  <Text
                    style={[
                      styles.localeChipText,
                      active ? styles.localeChipTextActive : null,
                    ]}
                  >
                    {code.toUpperCase()}
                  </Text>
                </Pressable>
              );
            })}
          </View>
        </View>
        <Text
          accessible={false}
          importantForAccessibility="no"
          style={styles.status}
        >
          {status}
        </Text>
        {/* Do not set accessibilityViewIsModal — TalkBack/VoiceOver must reach List/Back. */}
        <View style={styles.viewer}>
          {resolving || !source ? (
            <View
              style={styles.loading}
              accessible
              accessibilityRole="progressbar"
              accessibilityLabel={uiMessages.loadingPdf}
              accessibilityLiveRegion="polite"
            >
              <ActivityIndicator size="large" color="#0b57d0" />
              <Text style={styles.loadingText} accessible={false}>
                {uiMessages.loadingPdf}…
              </Text>
            </View>
          ) : (
            <PdfViewer
              source={source}
              locale={locale}
              style={styles.pdf}
              onPageChanged={onPageChanged}
              onError={onError}
              onAccessibilityChanged={onAccessibilityChanged}
              renderActivityIndicator={() => (
                <>
                  <ActivityIndicator size="large" color="#0b57d0" />
                  <Text style={styles.loadingText} accessible={false}>
                    {uiMessages.loadingPdf}…
                  </Text>
                </>
              )}
            />
          )}
          {isAccessible != null ? (
            <Text
              pointerEvents="none"
              accessible
              accessibilityRole="text"
              accessibilityLabel={
                isAccessible ? 'Accessible' : 'Not accessible'
              }
              style={[
                styles.a11yBadge,
                styles.a11yBadgeText,
                isAccessible ? styles.a11yBadgeOk : styles.a11yBadgeBad,
                isAccessible ? styles.a11yBadgeTextOk : styles.a11yBadgeTextBad,
              ]}
            >
              {isAccessible ? '✓ Accessible' : '✕ Not accessible'}
            </Text>
          ) : null}
        </View>
      </SafeAreaView>
    );
  }

  return (
    <SafeAreaView
      style={styles.safe}
      edges={['top', 'right', 'bottom', 'left']}
    >
      <Text style={styles.title}>react-native-accessible-pdf</Text>
      <Text style={styles.subtitle}>Demo PDFs</Text>

      <View style={styles.actions}>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel="Open PDF from URL"
          onPress={() => setUrlModalVisible(true)}
          style={({ pressed }) => [
            styles.actionButton,
            pressed ? styles.actionButtonPressed : null,
          ]}
        >
          <Ionicons name="link-outline" size={18} color="#0b57d0" />
          <Text style={styles.actionButtonText}>Open URL</Text>
        </Pressable>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel="Open PDF from files"
          onPress={openFromFile}
          style={({ pressed }) => [
            styles.actionButton,
            pressed ? styles.actionButtonPressed : null,
          ]}
        >
          <Ionicons name="folder-open-outline" size={18} color="#0b57d0" />
          <Text style={styles.actionButtonText}>Open file</Text>
        </Pressable>
      </View>

      <FlatList
        data={pdfList}
        keyExtractor={(item) => item.id}
        contentContainerStyle={styles.list}
        renderItem={({ item }) => (
          <View style={styles.row}>
            <Pressable
              accessibilityRole="button"
              accessibilityLabel={`Open ${item.title}`}
              onPress={() => openPdf(item)}
              style={({ pressed }) => [
                styles.rowMain,
                pressed ? styles.rowPressed : null,
              ]}
            >
              <Text style={styles.rowTitle}>{item.title}</Text>
              <Text style={styles.rowDescription}>{item.description}</Text>
            </Pressable>
            {item.custom ? (
              <Pressable
                accessibilityRole="button"
                accessibilityLabel={`Remove ${item.title}`}
                hitSlop={8}
                onPress={() => removeCustom(item.id)}
                style={styles.removeButton}
              >
                <Ionicons name="close" size={18} color="#666" />
              </Pressable>
            ) : null}
          </View>
        )}
      />

      <Modal
        visible={urlModalVisible}
        transparent
        animationType="fade"
        onRequestClose={() => setUrlModalVisible(false)}
      >
        <KeyboardAvoidingView
          behavior={Platform.OS === 'ios' ? 'padding' : undefined}
          style={styles.modalBackdrop}
        >
          <Pressable
            style={StyleSheet.absoluteFill}
            onPress={() => setUrlModalVisible(false)}
            accessibilityLabel="Dismiss"
          />
          <View style={styles.modalCard}>
            <Text style={styles.modalTitle}>Open PDF from URL</Text>
            <TextInput
              autoCapitalize="none"
              autoCorrect={false}
              autoFocus
              keyboardType="url"
              placeholder="https://example.com/file.pdf"
              placeholderTextColor="#999"
              value={urlDraft}
              onChangeText={setUrlDraft}
              onSubmitEditing={openFromUrl}
              style={styles.modalInput}
            />
            <View style={styles.modalActions}>
              <Pressable
                accessibilityRole="button"
                onPress={() => {
                  setUrlModalVisible(false);
                  setUrlDraft('');
                }}
                style={styles.modalSecondary}
              >
                <Text style={styles.modalSecondaryText}>Cancel</Text>
              </Pressable>
              <Pressable
                accessibilityRole="button"
                onPress={openFromUrl}
                style={styles.modalPrimary}
              >
                <Text style={styles.modalPrimaryText}>Open</Text>
              </Pressable>
            </View>
          </View>
        </KeyboardAvoidingView>
      </Modal>
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safe: {
    flex: 1,
    backgroundColor: '#f6f7f9',
  },
  title: {
    marginHorizontal: 16,
    marginTop: 12,
    fontSize: 18,
    fontWeight: '600',
  },
  subtitle: {
    marginHorizontal: 16,
    marginTop: 4,
    marginBottom: 8,
    color: '#555',
  },
  actions: {
    flexDirection: 'row',
    gap: 10,
    marginHorizontal: 12,
    marginBottom: 10,
  },
  actionButton: {
    flex: 1,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 6,
    backgroundColor: '#fff',
    borderRadius: 10,
    paddingVertical: 12,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: '#d8dde6',
  },
  actionButtonPressed: {
    backgroundColor: '#eef3fb',
  },
  actionButtonText: {
    color: '#0b57d0',
    fontSize: 14,
    fontWeight: '600',
  },
  list: {
    paddingHorizontal: 12,
    paddingBottom: 24,
    gap: 10,
  },
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    backgroundColor: '#fff',
    borderRadius: 10,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: '#d8dde6',
    overflow: 'hidden',
  },
  rowMain: {
    flex: 1,
    paddingHorizontal: 14,
    paddingVertical: 14,
  },
  rowPressed: {
    backgroundColor: '#eef3fb',
  },
  rowTitle: {
    fontSize: 16,
    fontWeight: '600',
    color: '#111',
  },
  rowDescription: {
    marginTop: 4,
    fontSize: 13,
    color: '#555',
  },
  removeButton: {
    paddingHorizontal: 12,
    paddingVertical: 14,
  },
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    marginHorizontal: 12,
    marginTop: 8,
  },
  backButton: {
    flexDirection: 'row',
    alignItems: 'center',
    paddingVertical: 6,
    paddingRight: 4,
    marginLeft: -4,
    borderRadius: 8,
  },
  backButtonPressed: {
    opacity: 0.55,
  },
  backText: {
    color: '#0b57d0',
    fontSize: 16,
    fontWeight: '600',
    marginLeft: 2,
  },
  headerTitle: {
    flex: 1,
    fontSize: 16,
    fontWeight: '600',
  },
  localeToggle: {
    flexDirection: 'row',
    gap: 4,
  },
  localeChip: {
    paddingHorizontal: 8,
    paddingVertical: 4,
    borderRadius: 6,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: '#d8dde6',
    backgroundColor: '#fff',
  },
  localeChipActive: {
    backgroundColor: '#0b57d0',
    borderColor: '#0b57d0',
  },
  localeChipText: {
    fontSize: 12,
    fontWeight: '700',
    color: '#444',
  },
  localeChipTextActive: {
    color: '#fff',
  },
  status: {
    marginHorizontal: 16,
    marginTop: 4,
    marginBottom: 8,
    color: '#444',
  },
  viewer: {
    flex: 1,
    marginHorizontal: 12,
    marginBottom: 12,
    borderRadius: 8,
    overflow: 'hidden',
    backgroundColor: '#fff',
  },
  pdf: {
    flex: 1,
  },
  a11yBadge: {
    position: 'absolute',
    top: 10,
    right: 10,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    paddingHorizontal: 10,
    paddingVertical: 6,
    borderRadius: 20,
    borderWidth: StyleSheet.hairlineWidth,
  },
  a11yBadgeOk: {
    backgroundColor: 'rgba(230, 244, 234, 0.96)',
    borderColor: '#137333',
  },
  a11yBadgeBad: {
    backgroundColor: 'rgba(252, 232, 230, 0.96)',
    borderColor: '#a50e0e',
  },
  a11yBadgeText: {
    fontSize: 13,
    fontWeight: '600',
  },
  a11yBadgeTextOk: {
    color: '#137333',
  },
  a11yBadgeTextBad: {
    color: '#a50e0e',
  },
  loading: {
    ...StyleSheet.absoluteFill,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255,255,255,0.85)',
    gap: 8,
  },
  loadingText: {
    color: '#0b57d0',
  },
  modalBackdrop: {
    flex: 1,
    backgroundColor: 'rgba(0,0,0,0.4)',
    justifyContent: 'center',
    paddingHorizontal: 24,
  },
  modalCard: {
    backgroundColor: '#fff',
    borderRadius: 12,
    padding: 16,
    gap: 12,
  },
  modalTitle: {
    fontSize: 17,
    fontWeight: '600',
    color: '#111',
  },
  modalInput: {
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: '#c9d0db',
    borderRadius: 8,
    paddingHorizontal: 12,
    paddingVertical: Platform.OS === 'ios' ? 12 : 8,
    fontSize: 15,
    color: '#111',
  },
  modalActions: {
    flexDirection: 'row',
    justifyContent: 'flex-end',
    gap: 8,
  },
  modalSecondary: {
    paddingHorizontal: 12,
    paddingVertical: 10,
  },
  modalSecondaryText: {
    color: '#555',
    fontSize: 15,
    fontWeight: '500',
  },
  modalPrimary: {
    backgroundColor: '#0b57d0',
    borderRadius: 8,
    paddingHorizontal: 16,
    paddingVertical: 10,
  },
  modalPrimaryText: {
    color: '#fff',
    fontSize: 15,
    fontWeight: '600',
  },
});

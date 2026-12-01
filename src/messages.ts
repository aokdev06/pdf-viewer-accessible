/**
 * Localizable copy for the accessible PDF viewer (UI + screen-reader strings).
 *
 * Placeholders (replace at runtime):
 * - `{title}` — document title
 * - `{page}` — 1-based page number
 * - `{pageCount}` — total pages
 * - `{alt}` — image alternative text
 * - `{detail}` — nested error detail
 * - `{code}` — HTTP status code
 *
 * Ship `en` / `tr` presets, or pass a full custom object / partial overrides.
 */
export type AccessiblePdfMessages = {
  loadingPdf: string;
  pdfUnavailable: string;
  fallbackTitle: string;
  /** e.g. "{title}. Accessible PDF. Double tap to read the document." */
  accessibleLabel: string;
  /** e.g. "{title}. Accessible PDF" (iOS label without hint) */
  accessibleShortLabel: string;
  /** e.g. "Double tap to read the document" */
  doubleTapToRead: string;
  /** e.g. "{title}. This PDF is not accessible." */
  notAccessibleLabel: string;
  /** e.g. "Reading mode. {pageCount} pages." */
  readingModePrefix: string;
  /** e.g. "Reading mode. Swipe to move through the document." */
  readingModeHint: string;
  /** e.g. "Page {page} of {pageCount}" */
  pageOf: string;
  imageFallback: string;
  /** e.g. "Image. {alt}" */
  imageWithAlt: string;
  errorInvalidSource: string;
  errorInvalidBase64: string;
  errorWriteFailed: string;
  errorInvalidUri: string;
  errorInvalidFileUri: string;
  errorDownloadFailed: string;
  errorOpenFailed: string;
  errorUnableToOpen: string;
  errorRenderFailed: string;
  errorSslUntrusted: string;
  errorUnsupportedScheme: string;
  errorEmptyDownload: string;
  errorEmptyResponse: string;
  errorHttpStatus: string;
  errorContentUri: string;
};

export type LocaleCode = 'en' | 'tr';

export const en: AccessiblePdfMessages = {
  loadingPdf: 'Document loading',
  pdfUnavailable: 'PDF viewer unavailable',
  fallbackTitle: 'PDF document',
  accessibleLabel: '{title}. Accessible PDF. Double tap to read the document.',
  accessibleShortLabel: '{title}. Accessible PDF',
  doubleTapToRead: 'Double tap to read the document',
  notAccessibleLabel: '{title}. This PDF is not accessible.',
  readingModePrefix: 'Reading mode. {pageCount} pages.',
  readingModeHint: 'Reading mode. Swipe right or left for the next paragraph.',
  pageOf: 'Page {page} of {pageCount}',
  imageFallback: 'Image',
  imageWithAlt: 'Image. {alt}',
  errorInvalidSource:
    'PDF source must include a non-empty uri or base64 value.',
  errorInvalidBase64: 'Invalid base64 PDF data.',
  errorWriteFailed: 'Failed to write base64 PDF: {detail}',
  errorInvalidUri: 'Invalid PDF URI.',
  errorInvalidFileUri: 'Invalid file URI.',
  errorDownloadFailed: 'Failed to download PDF: {detail}',
  errorOpenFailed: 'Failed to open PDF',
  errorUnableToOpen: 'Unable to open PDF document.',
  errorRenderFailed: 'Failed to render PDF',
  errorSslUntrusted:
    'SSL certificate is not trusted for this PDF URL. Use a publicly trusted HTTPS host, or open a local/base64 file.',
  errorUnsupportedScheme: 'Unsupported PDF URI scheme.',
  errorEmptyDownload: 'Downloaded PDF is empty',
  errorEmptyResponse: 'Empty PDF response',
  errorHttpStatus: 'HTTP {code} while downloading PDF',
  errorContentUri: 'Unable to open content URI',
};

export const tr: AccessiblePdfMessages = {
  loadingPdf: 'Döküman yükleniyor',
  pdfUnavailable: 'PDF görüntüleyici kullanılamıyor',
  fallbackTitle: 'PDF belgesi',
  accessibleLabel:
    '{title}. Erişilebilir PDF. Belgeyi okumak için çift dokunun.',
  accessibleShortLabel: '{title}. Erişilebilir PDF',
  doubleTapToRead: 'Belgeyi okumak için çift dokunun',
  notAccessibleLabel: '{title}. Bu PDF erişilebilir değil.',
  readingModePrefix: 'Okuma modu. {pageCount} sayfa.',
  readingModeHint: 'Okuma modu. Sonraki paragraf için sağa veya sola kaydırın.',
  pageOf: 'Sayfa {page} / {pageCount}',
  imageFallback: 'Görsel',
  imageWithAlt: 'Görsel. {alt}',
  errorInvalidSource:
    'PDF kaynağı boş olmayan bir uri veya base64 değeri içermelidir.',
  errorInvalidBase64: 'Geçersiz base64 PDF verisi.',
  errorWriteFailed: 'Base64 PDF yazılamadı: {detail}',
  errorInvalidUri: 'Geçersiz PDF URI.',
  errorInvalidFileUri: 'Geçersiz dosya URI.',
  errorDownloadFailed: 'PDF indirilemedi: {detail}',
  errorOpenFailed: 'PDF açılamadı',
  errorUnableToOpen: 'PDF belgesi açılamadı.',
  errorRenderFailed: 'PDF işlenemedi',
  errorSslUntrusted:
    'Bu PDF URL’sinin SSL sertifikasına güvenilmiyor. Genel güvenilir bir HTTPS adresi kullanın veya yerel/base64 dosya açın.',
  errorUnsupportedScheme: 'Desteklenmeyen PDF URI şeması.',
  errorEmptyDownload: 'İndirilen PDF boş',
  errorEmptyResponse: 'Boş PDF yanıtı',
  errorHttpStatus: 'PDF indirilirken HTTP {code}',
  errorContentUri: 'Content URI açılamadı',
};

const PRESETS: Record<LocaleCode, AccessiblePdfMessages> = {
  en,
  tr,
};

/**
 * Resolve the message table for a locale, then apply optional overrides.
 * Unknown locales fall back to English.
 */
export function resolveMessages(
  locale: LocaleCode | string = 'en',
  overrides?: Partial<AccessiblePdfMessages>
): AccessiblePdfMessages {
  const base = locale in PRESETS ? PRESETS[locale as LocaleCode] : PRESETS.en;
  if (!overrides) {
    return { ...base };
  }
  return { ...base, ...overrides };
}

/** Replace `{key}` placeholders in a message template. */
export function formatMessage(
  template: string,
  values: Record<string, string | number>
): string {
  return template.replace(/\{(\w+)\}/g, (match, key: string) => {
    const value = values[key];
    return value === undefined ? match : String(value);
  });
}

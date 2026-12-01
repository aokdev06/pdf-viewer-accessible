import { describe, expect, it } from '@jest/globals';
import { en, formatMessage, resolveMessages, tr } from '../messages';

describe('resolveMessages', () => {
  it('returns English by default', () => {
    const messages = resolveMessages();
    expect(messages.loadingPdf).toBe(en.loadingPdf);
    expect(messages.notAccessibleLabel).toContain('{title}');
  });

  it('returns Turkish for locale tr', () => {
    const messages = resolveMessages('tr');
    expect(messages.loadingPdf).toBe(tr.loadingPdf);
    expect(messages.notAccessibleLabel).toBe(
      '{title}. Bu PDF erişilebilir değil.'
    );
  });

  it('falls back to English for unknown locales', () => {
    const messages = resolveMessages('de');
    expect(messages.loadingPdf).toBe(en.loadingPdf);
  });

  it('applies partial overrides on top of the locale', () => {
    const messages = resolveMessages('tr', {
      loadingPdf: 'Özel yükleme',
      doubleTapToRead: 'Custom hint',
    });
    expect(messages.loadingPdf).toBe('Özel yükleme');
    expect(messages.doubleTapToRead).toBe('Custom hint');
    expect(messages.fallbackTitle).toBe(tr.fallbackTitle);
  });

  it('does not mutate the preset objects', () => {
    const before = en.loadingPdf;
    resolveMessages('en', { loadingPdf: 'mutated' });
    expect(en.loadingPdf).toBe(before);
  });
});

describe('formatMessage', () => {
  it('replaces placeholders', () => {
    expect(formatMessage(en.pageOf, { page: 2, pageCount: 10 })).toBe(
      'Page 2 of 10'
    );
  });

  it('leaves unknown placeholders intact', () => {
    expect(formatMessage('Hello {name}', {})).toBe('Hello {name}');
  });
});

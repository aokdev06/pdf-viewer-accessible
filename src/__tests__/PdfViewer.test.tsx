import { describe, expect, it, jest } from '@jest/globals';
import TestRenderer, { act } from 'react-test-renderer';
import { createElement } from 'react';
import { en, resolveMessages, tr } from '../messages';

const mockHostProps: Record<string, unknown>[] = [];

jest.mock('react-native-nitro-modules', () => ({
  callback: (fn: unknown) => fn,
  getHostComponent: () => {
    return function MockAccessiblePdfView(props: Record<string, unknown>) {
      mockHostProps.push(props);
      return null;
    };
  },
}));

jest.mock('../AccessiblePdfView', () => {
  const { getHostComponent } = require('react-native-nitro-modules');
  return {
    AccessiblePdfView: getHostComponent(),
  };
});

describe('PdfViewer', () => {
  it('passes resolved English messages to the native view by default', async () => {
    mockHostProps.length = 0;
    const { PdfViewer } = await import('../PdfViewer');

    await act(async () => {
      TestRenderer.create(
        createElement(PdfViewer, {
          source: { uri: 'https://example.com/a.pdf' },
        })
      );
    });

    expect(mockHostProps.length).toBeGreaterThan(0);
    const props = mockHostProps[mockHostProps.length - 1]!;
    expect(props.messages).toEqual(resolveMessages('en'));
    expect((props.messages as typeof en).loadingPdf).toBe(en.loadingPdf);
  });

  it('passes Turkish messages when locale is tr', async () => {
    mockHostProps.length = 0;
    const { PdfViewer } = await import('../PdfViewer');

    await act(async () => {
      TestRenderer.create(
        createElement(PdfViewer, {
          source: { uri: 'https://example.com/a.pdf' },
          locale: 'tr',
        })
      );
    });

    const props = mockHostProps[mockHostProps.length - 1]!;
    expect(props.messages).toEqual(resolveMessages('tr'));
    expect((props.messages as typeof tr).notAccessibleLabel).toBe(
      tr.notAccessibleLabel
    );
  });

  it('merges message overrides into the locale preset', async () => {
    mockHostProps.length = 0;
    const { PdfViewer } = await import('../PdfViewer');

    await act(async () => {
      TestRenderer.create(
        createElement(PdfViewer, {
          source: { uri: 'https://example.com/a.pdf' },
          locale: 'en',
          messages: { loadingPdf: 'Please wait…' },
        })
      );
    });

    const props = mockHostProps[mockHostProps.length - 1]!;
    const messages = props.messages as typeof en;
    expect(messages.loadingPdf).toBe('Please wait…');
    expect(messages.fallbackTitle).toBe(en.fallbackTitle);
  });

  it('passes enableDoubleTapZoom (default true, overridable)', async () => {
    mockHostProps.length = 0;
    const { PdfViewer } = await import('../PdfViewer');

    await act(async () => {
      TestRenderer.create(
        createElement(PdfViewer, {
          source: { uri: 'https://example.com/a.pdf' },
        })
      );
    });
    expect(mockHostProps[mockHostProps.length - 1]!.enableDoubleTapZoom).toBe(
      true
    );

    mockHostProps.length = 0;
    await act(async () => {
      TestRenderer.create(
        createElement(PdfViewer, {
          source: { uri: 'https://example.com/a.pdf' },
          enableDoubleTapZoom: false,
        })
      );
    });
    expect(mockHostProps[mockHostProps.length - 1]!.enableDoubleTapZoom).toBe(
      false
    );
  });
});

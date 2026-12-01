import { describe, expect, it, jest } from '@jest/globals';

jest.mock('react-native-nitro-modules', () => ({
  callback: (fn: unknown) => fn,
  getHostComponent: () => 'AccessiblePdfView',
}));

describe('react-native-accessible-pdf', () => {
  it('exports PdfViewer and message helpers', async () => {
    const mod = await import('../index');
    expect(mod.PdfViewer).toBeDefined();
    expect(mod.en).toBeDefined();
    expect(mod.tr).toBeDefined();
    expect(typeof mod.resolveMessages).toBe('function');
    expect(typeof mod.formatMessage).toBe('function');
    expect(mod.resolveMessages('tr').loadingPdf).toBe(mod.tr.loadingPdf);
  });
});

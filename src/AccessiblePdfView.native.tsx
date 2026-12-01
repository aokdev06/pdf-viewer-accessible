import { getHostComponent } from 'react-native-nitro-modules';
import type {
  AccessiblePdfMethods,
  AccessiblePdfProps,
} from './AccessiblePdf.nitro';

const AccessiblePdfConfig = require('react-native-accessible-pdf/nitrogen/generated/shared/json/AccessiblePdfConfig.json');

export const AccessiblePdfView = getHostComponent<
  AccessiblePdfProps,
  AccessiblePdfMethods
>('AccessiblePdf', () => AccessiblePdfConfig);

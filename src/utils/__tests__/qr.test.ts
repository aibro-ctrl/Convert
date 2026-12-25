import { describe, expect, it } from 'vitest';
import { qrDataUrl } from '../qr';

describe('qrDataUrl', () => {
  it('renders a client-side QR image data URL', () => {
    const url = qrDataUrl('00001 00002 00003');
    expect(url.startsWith('data:image/')).toBe(true);
    expect(url.length).toBeGreaterThan(200);
    expect(qrDataUrl('00001 00002 00003')).toBe(url);
  });

  it('changes the code when text changes', () => {
    expect(qrDataUrl('code-a')).not.toBe(qrDataUrl('code-b'));
  });
});

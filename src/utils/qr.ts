import qrcode from 'qrcode-generator';

/** Client-side QR data URL; keeps safety-number QR independent from the server. */
export function qrDataUrl(text: string, cellSize = 4, margin = 2): string {
  const qr = qrcode(0, 'M');
  qr.addData(text, 'Byte');
  qr.make();
  return qr.createDataURL(cellSize, margin);
}

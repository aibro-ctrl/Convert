import { afterEach, describe, expect, it, vi } from 'vitest';
import { webcrypto } from 'node:crypto';
import { __e2eeCryptoTests as c, b64urlDecode, b64urlEncode } from '../e2ee';

const realCrypto = globalThis.crypto;
const enc = new TextEncoder();

function useSubtle() {
  vi.stubGlobal('crypto', { getRandomValues: (arr: Uint8Array) => webcrypto.getRandomValues(arr), subtle: webcrypto.subtle });
}
function useFallback() {
  vi.stubGlobal('crypto', { getRandomValues: (arr: Uint8Array) => webcrypto.getRandomValues(arr) });
}

afterEach(() => {
  vi.stubGlobal('crypto', realCrypto);
});

describe('E2EE pure-JS fallback for plain HTTP origins', () => {
  it('matches WebCrypto hashing/HKDF and AES-GCM', async () => {
    const data = enc.encode('convert fallback test');
    const salt = enc.encode('salt');
    const info = enc.encode('info');
    useSubtle();
    const expectedHash = await c.sha256(data);
    const expectedHkdf = await c.hkdf(data, salt, info, 32);
    const iv = new Uint8Array(12).fill(7);
    const key = new Uint8Array(32).fill(3);
    const expectedCt = await c.aesGcmEncrypt(key, iv, data);
    useFallback();
    expect(await c.sha256(data)).toEqual(expectedHash);
    expect(await c.hkdf(data, salt, info, 32)).toEqual(expectedHkdf);
    const ct = await c.aesGcmEncrypt(key, iv, data);
    expect(ct).toEqual(expectedCt);
    expect(await c.aesGcmDecrypt(key, iv, ct)).toEqual(data);
    useSubtle();
    expect(await c.aesGcmDecrypt(key, iv, ct)).toEqual(data);
  });

  it('interoperates P-256 ECDH and ECDSA with WebCrypto/Kotlin key formats', async () => {
    useFallback();
    const fallbackA = await c.generateAgreementKeyPair();
    const fallbackSign = await c.generateSigningKeyPair();
    useSubtle();
    const webA = await c.generateAgreementKeyPair();
    const webSign = await c.generateSigningKeyPair();

    useFallback();
    const sharedFallback = await c.agree(fallbackA.privateKey, webA.publicKey);
    const sharedMixed = await c.agree(webA.privateKey, fallbackA.publicKey);
    useSubtle();
    const sharedWeb = await c.agree(webA.privateKey, fallbackA.publicKey);
    expect(sharedFallback).toHaveLength(32);
    expect(sharedFallback).toEqual(sharedWeb);
    expect(sharedMixed).toEqual(sharedWeb);

    const message = enc.encode('signed prekey');
    useFallback();
    const fallbackSig = await c.signDer(fallbackSign.privateKey, message);
    const webSig = await c.signDer(webSign.privateKey, message);
    expect(await c.verifyDer(fallbackSign.publicKey, message, fallbackSig)).toBe(true);
    expect(await c.verifyDer(webSign.publicKey, message, webSig)).toBe(true);
    useSubtle();
    expect(await c.verifyDer(fallbackSign.publicKey, message, fallbackSig)).toBe(true);
    expect(await c.verifyDer(webSign.publicKey, message, webSig)).toBe(true);
    useFallback();
    expect(await c.verifyDer(webSign.publicKey, enc.encode('tampered'), webSig)).toBe(false);
  });

  it('derives the same backup key with PBKDF2 fallback', async () => {
    const salt = enc.encode('backup salt');
    useSubtle();
    const expected = await c.deriveBackupKeyBytes('password123', salt, 1000);
    useFallback();
    const actual = await c.deriveBackupKeyBytes('password123', salt, 1000);
    expect(actual).toEqual(expected);
  });
});

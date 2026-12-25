/**
 * Client-side envelope encryption (unaudited baseline, not Signal/MLS).
 *
 * Wire format is shared with Kotlin `E2eeClient`:
 *  - identity key: ECDSA P-256 (SPKI/PKCS8 base64url, DER signatures)
 *  - signed prekey + one-time prekeys: ECDH P-256
 *  - per-device envelope: ECDH(ephemeral, signedPrekey [+ oneTimePrekey]) -> HKDF-SHA256 -> AES-256-GCM
 *  - attachments: random AES-256-GCM key per file; key/iv travel inside the encrypted message payload
 *  - calls: random room key wrapped per participant device; server only relays opaque envelopes
 *
 * The UI must not describe this as audited E2EE. Private device keys are stored in IndexedDB and
 * protected by the browser origin; a hardware/non-exportable key store remains a later step.
 * Pure-JS fallbacks (noble) are used when crypto.subtle is unavailable (plain HTTP origins).
 */
import { p256 } from '@noble/curves/nist.js';
import { gcm } from '@noble/ciphers/aes.js';
import { sha256 as nobleSha256 } from '@noble/hashes/sha2.js';
import { hkdf as nobleHkdf } from '@noble/hashes/hkdf.js';
import { pbkdf2Async as noblePbkdf2Async } from '@noble/hashes/pbkdf2.js';
import { authStorage, request } from './api';

export const E2EE_VERSION = 'convert.e2ee.v1';
type ReadyListener = () => void;
const readyListeners = new Set<ReadyListener>();
function notifyE2eeReady(): void {
  for (const listener of Array.from(readyListeners)) {
    try { listener(); } catch { /* ignore listener errors */ }
  }
}
/** Subscribe to changes that may make previously undecryptable envelopes readable (keys synced/backup restored). */
export function subscribeE2eeReady(listener: ReadyListener): () => void {
  readyListeners.add(listener);
  return () => { readyListeners.delete(listener); };
}
const INFO = 'convert-e2ee-v1';
const LEGACY_STORAGE_KEY = 'convert_e2ee_device_v1';
const IDB_NAME = 'convert-e2ee';
const IDB_STORE = 'device';
const IDB_KEY = 'local-device';
const IDB_BACKUP_KEY = 'backup-devices';
const BACKUP_KDF = 'pbkdf2-sha256';
const BACKUP_ITERATIONS = 210_000;
const PREKEY_COUNT = 20;

export interface SignedPrekey { keyId: number; publicKey: string; signature: string }
export interface OneTimePrekey { keyId: number; publicKey: string }
export interface PrekeyBundle {
  userId: string; deviceId: number; registrationId: number; identityKey: string;
  signedPrekey: SignedPrekey; oneTimePrekey?: OneTimePrekey | null;
}
export interface DeviceEnvelope {
  userId: string; deviceId: number; epk: string; spkId: number; opkId?: number | null; iv: string; ct: string;
}
export interface E2eeEnvelope {
  c: string; senderUserId: string; senderDeviceId: number; envelopes: DeviceEnvelope[];
}
export interface E2eeAttachmentRef { id: string; key: string; iv: string; fileName?: string; contentType?: string }
export interface E2eePayload {
  kind?: string; text?: string; type?: string; attachments?: E2eeAttachmentRef[]; callKey?: string;
}
interface StoredDevice {
  deviceId: number; registrationId: number;
  identityPublic: string; identityPrivate: string;
  signedPrekeyId: number; signedPrekeyPublic: string; signedPrekeyPrivate: string;
  oneTimePrekeys: Array<{ keyId: number; publicKey: string; privateKey: string }>;
}

export function b64urlEncode(bytes: Uint8Array): string {
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

export function b64urlDecode(value: string): Uint8Array {
  const clean = value.trim().replace(/-/g, '+').replace(/_/g, '/');
  const padded = clean + '='.repeat((4 - (clean.length % 4)) % 4);
  const bin = atob(padded);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

const enc = new TextEncoder();
const dec = new TextDecoder();

function buf(bytes: Uint8Array): ArrayBuffer { return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer; }
function concat(a: Uint8Array, b: Uint8Array): Uint8Array {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0); out.set(b, a.length);
  return out;
}
function u32(n: number): Uint8Array { return new Uint8Array([(n >>> 24) & 255, (n >>> 16) & 255, (n >>> 8) & 255, n & 255]); }

function hasSubtle(): boolean {
  return typeof globalThis.crypto !== 'undefined' && !!globalThis.crypto.subtle;
}

function hexBytes(hex: string): Uint8Array {
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  return out;
}

const SPKI_P256_PREFIX = hexBytes('3059301306072a8648ce3d020106082a8648ce3d030107034200');
const PKCS8_P256_PREFIX = hexBytes('308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b0201010420');
const PKCS8_P256_MID = hexBytes('a144034200');

function spkiFromPublic(raw65: Uint8Array): Uint8Array {
  return concat(SPKI_P256_PREFIX, raw65);
}

function publicFromSpki(spki: Uint8Array): Uint8Array {
  if (spki.length >= 65 && spki[spki.length - 65] === 0x04) return spki.slice(spki.length - 65);
  throw new Error('Unsupported P-256 public key format');
}

function pkcs8FromScalar(scalar: Uint8Array): Uint8Array {
  const pub = p256.getPublicKey(scalar, false);
  return concat(concat(PKCS8_P256_PREFIX, scalar), concat(PKCS8_P256_MID, pub));
}

function readDer(data: Uint8Array, offset: number): { tag: number; len: number; start: number; end: number } {
  const tag = data[offset];
  let len = data[offset + 1];
  let header = 2;
  if (len & 0x80) {
    const count = len & 0x7f;
    len = 0;
    for (let i = 0; i < count; i++) len = (len << 8) | data[offset + 2 + i];
    header += count;
  }
  return { tag, len, start: offset + header, end: offset + header + len };
}

function scalarFromPkcs8(pkcs8: Uint8Array): Uint8Array {
  const outer = readDer(pkcs8, 0);
  let pos = outer.start;
  const version = readDer(pkcs8, pos); pos = version.end;
  const algorithm = readDer(pkcs8, pos); pos = algorithm.end;
  const privateKeyOctet = readDer(pkcs8, pos);
  const ecPrivateKey = readDer(pkcs8, privateKeyOctet.start);
  let innerPos = ecPrivateKey.start;
  const innerVersion = readDer(pkcs8, innerPos); innerPos = innerVersion.end;
  const privateOctet = readDer(pkcs8, innerPos);
  if (privateOctet.tag !== 0x04 || privateOctet.len !== 32) throw new Error('Unsupported P-256 private key format');
  return pkcs8.slice(privateOctet.start, privateOctet.end);
}

async function sha256(data: Uint8Array): Promise<Uint8Array> {
  if (hasSubtle()) return new Uint8Array(await crypto.subtle.digest('SHA-256', buf(data)));
  return nobleSha256(data);
}

async function hkdf(ikm: Uint8Array, salt: Uint8Array, info: Uint8Array, length: number): Promise<Uint8Array> {
  if (hasSubtle()) {
    const key = await crypto.subtle.importKey('raw', buf(ikm), 'HKDF', false, ['deriveBits']);
    const bits = await crypto.subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt: buf(salt), info: buf(info) }, key, length * 8);
    return new Uint8Array(bits);
  }
  return nobleHkdf(nobleSha256, ikm, salt, info, length);
}

// WebCrypto ECDSA signatures are raw r||s; JVM uses DER. Normalize to DER on the wire.
function rawToDer(raw: Uint8Array): Uint8Array {
  const trim = (part: Uint8Array) => { let i = 0; while (i < part.length - 1 && part[i] === 0) i++; return part.slice(i); };
  const r = trim(raw.slice(0, 32));
  const s = trim(raw.slice(32, 64));
  const encInt = (v: Uint8Array) => {
    const needsZero = (v[0] & 0x80) !== 0;
    return concat(new Uint8Array([0x02, v.length + (needsZero ? 1 : 0), ...(needsZero ? [0] : []), ...v]), new Uint8Array());
  };
  const body = concat(encInt(r), encInt(s));
  return concat(new Uint8Array([0x30, body.length]), body);
}

function derToRaw(der: Uint8Array): Uint8Array {
  let offset = 2;
  if (der[1] & 0x80) offset = 2 + (der[1] & 0x7f);
  const readInt = (): Uint8Array => {
    const len = der[offset + 1]; offset += 2;
    let value = der.slice(offset, offset + len); offset += len;
    while (value.length > 32 && value[0] === 0) value = value.slice(1);
    const out = new Uint8Array(32);
    out.set(value, 32 - value.length);
    return out;
  };
  return concat(readInt(), readInt());
}

async function generateSigningKeyPair(): Promise<{ publicKey: string; privateKey: string }> {
  if (hasSubtle()) {
    const pair = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']) as CryptoKeyPair;
    const pub = new Uint8Array(await crypto.subtle.exportKey('spki', pair.publicKey));
    const priv = new Uint8Array(await crypto.subtle.exportKey('pkcs8', pair.privateKey));
    return { publicKey: b64urlEncode(pub), privateKey: b64urlEncode(priv) };
  }
  const scalar = p256.utils.randomSecretKey();
  const pub = p256.getPublicKey(scalar, false);
  return { publicKey: b64urlEncode(spkiFromPublic(pub)), privateKey: b64urlEncode(pkcs8FromScalar(scalar)) };
}

async function generateAgreementKeyPair(): Promise<{ publicKey: string; privateKey: string }> {
  if (hasSubtle()) {
    const pair = await crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits']) as CryptoKeyPair;
    const pub = new Uint8Array(await crypto.subtle.exportKey('spki', pair.publicKey));
    const priv = new Uint8Array(await crypto.subtle.exportKey('pkcs8', pair.privateKey));
    return { publicKey: b64urlEncode(pub), privateKey: b64urlEncode(priv) };
  }
  const scalar = p256.utils.randomSecretKey();
  const pub = p256.getPublicKey(scalar, false);
  return { publicKey: b64urlEncode(spkiFromPublic(pub)), privateKey: b64urlEncode(pkcs8FromScalar(scalar)) };
}

async function signDer(privateKeyB64: string, message: Uint8Array): Promise<string> {
  if (hasSubtle()) {
    const key = await crypto.subtle.importKey('pkcs8', buf(b64urlDecode(privateKeyB64)), { name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign']);
    const raw = new Uint8Array(await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, key, buf(message)));
    return b64urlEncode(rawToDer(raw));
  }
  const scalar = scalarFromPkcs8(b64urlDecode(privateKeyB64));
  const hash = nobleSha256(message);
  const raw = p256.sign(hash, scalar, { prehash: false, lowS: false });
  return b64urlEncode(rawToDer(raw));
}

async function verifyDer(publicKeyB64: string, message: Uint8Array, signatureB64: string): Promise<boolean> {
  try {
    if (hasSubtle()) {
      const key = await crypto.subtle.importKey('spki', buf(b64urlDecode(publicKeyB64)), { name: 'ECDSA', namedCurve: 'P-256' }, false, ['verify']);
      const raw = derToRaw(b64urlDecode(signatureB64));
      return await crypto.subtle.verify({ name: 'ECDSA', hash: 'SHA-256' }, key, buf(raw), buf(message));
    }
    const raw = derToRaw(b64urlDecode(signatureB64));
    const pub = publicFromSpki(b64urlDecode(publicKeyB64));
    const hash = nobleSha256(message);
    return p256.verify(raw, hash, pub, { prehash: false, lowS: false });
  } catch { return false; }
}

async function agree(privateKeyB64: string, publicKeyB64: string): Promise<Uint8Array> {
  if (hasSubtle()) {
    const priv = await crypto.subtle.importKey('pkcs8', buf(b64urlDecode(privateKeyB64)), { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
    const pub = await crypto.subtle.importKey('spki', buf(b64urlDecode(publicKeyB64)), { name: 'ECDH', namedCurve: 'P-256' }, false, []);
    return new Uint8Array(await crypto.subtle.deriveBits({ name: 'ECDH', public: pub }, priv, 256));
  }
  const scalar = scalarFromPkcs8(b64urlDecode(privateKeyB64));
  const pub = publicFromSpki(b64urlDecode(publicKeyB64));
  // JVM/WebCrypto ECDH returns the 32-byte x coordinate; noble returns 0x04 || X || Y.
  return p256.getSharedSecret(scalar, pub, false).slice(1, 33);
}

async function aesGcmEncrypt(keyBytes: Uint8Array, iv: Uint8Array, plaintext: Uint8Array): Promise<Uint8Array> {
  if (hasSubtle()) {
    const key = await crypto.subtle.importKey('raw', buf(keyBytes), 'AES-GCM', false, ['encrypt']);
    return new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: buf(iv) }, key, buf(plaintext)));
  }
  return gcm(keyBytes, iv).encrypt(plaintext);
}

async function aesGcmDecrypt(keyBytes: Uint8Array, iv: Uint8Array, ciphertext: Uint8Array): Promise<Uint8Array> {
  if (hasSubtle()) {
    const key = await crypto.subtle.importKey('raw', buf(keyBytes), 'AES-GCM', false, ['decrypt']);
    return new Uint8Array(await crypto.subtle.decrypt({ name: 'AES-GCM', iv: buf(iv) }, key, buf(ciphertext)));
  }
  return gcm(keyBytes, iv).decrypt(ciphertext);
}

// Device keys live in IndexedDB (not localStorage). The legacy localStorage entry is migrated once
// and removed. If IndexedDB is unavailable (private mode) keys stay in memory for this tab only.
let cachedDevice: StoredDevice | null | undefined;
let idbPromise: Promise<IDBDatabase | null> | null = null;

function openIdb(): Promise<IDBDatabase | null> {
  if (idbPromise) return idbPromise;
  idbPromise = new Promise((resolve) => {
    try {
      if (typeof indexedDB === 'undefined') { resolve(null); return; }
      const request = indexedDB.open(IDB_NAME, 1);
      request.onupgradeneeded = () => { request.result.createObjectStore(IDB_STORE); };
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => resolve(null);
    } catch { resolve(null); }
  });
  return idbPromise;
}

function idbGet(key: string): Promise<unknown> {
  return openIdb().then((db) => new Promise((resolve) => {
    if (!db) { resolve(undefined); return; }
    try {
      const req = db.transaction(IDB_STORE, 'readonly').objectStore(IDB_STORE).get(key);
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => resolve(undefined);
    } catch { resolve(undefined); }
  }));
}

function idbPut(key: string, value: unknown): Promise<void> {
  return openIdb().then((db) => new Promise((resolve) => {
    if (!db) { resolve(); return; }
    try {
      const tx = db.transaction(IDB_STORE, 'readwrite');
      tx.objectStore(IDB_STORE).put(value, key);
      tx.oncomplete = () => resolve();
      tx.onerror = () => resolve();
    } catch { resolve(); }
  }));
}

async function loadDevice(): Promise<StoredDevice | null> {
  if (cachedDevice !== undefined) return cachedDevice;
  try {
    let stored = await idbGet(IDB_KEY);
    if (!stored) {
      // One-time migration from the old localStorage key (removed immediately after copy).
      try {
        const legacy = localStorage.getItem(LEGACY_STORAGE_KEY);
        if (legacy) {
          stored = JSON.parse(legacy) as StoredDevice;
          await idbPut(IDB_KEY, stored);
          localStorage.removeItem(LEGACY_STORAGE_KEY);
        }
      } catch { /* ignore */ }
    }
    cachedDevice = (stored as StoredDevice | undefined) ?? null;
    return cachedDevice;
  } catch { cachedDevice = null; return null; }
}

async function saveDevice(device: StoredDevice): Promise<void> {
  cachedDevice = device;
  await idbPut(IDB_KEY, device);
}

// ---- Encrypted cross-device key backup ----
// Private device keys are merged into an encrypted blob on the home server. The blob is encrypted
// with AES-GCM using a PBKDF2-SHA256 key derived from the login password (never stored or sent to
// the server). A new device that logs in with the password can therefore decrypt history which was
// addressed to older own devices (e.g. messages sent from the phone before the Web session existed).
let backupPassword: string | null = null;
let backupSyncedFor: string | null = null;
let cachedBackupDevices: StoredDevice[] | null = null;

export function primeKeyBackupPassword(password: string): void {
  backupPassword = password;
  backupSyncedFor = null;
}

export function clearKeyBackupPassword(): void {
  backupPassword = null;
  backupSyncedFor = null;
}

async function loadCachedBackupDevices(): Promise<StoredDevice[]> {
  if (cachedBackupDevices) return cachedBackupDevices;
  const stored = await idbGet(IDB_BACKUP_KEY);
  cachedBackupDevices = Array.isArray(stored) ? (stored as StoredDevice[]) : [];
  return cachedBackupDevices;
}

async function saveCachedBackupDevices(devices: StoredDevice[]): Promise<void> {
  cachedBackupDevices = devices;
  await idbPut(IDB_BACKUP_KEY, devices);
}

async function deriveBackupKeyBytes(password: string, salt: Uint8Array, iterations: number): Promise<Uint8Array> {
  if (hasSubtle()) {
    const base = await crypto.subtle.importKey('raw', enc.encode(password), 'PBKDF2', false, ['deriveBits']);
    const bits = await crypto.subtle.deriveBits({ name: 'PBKDF2', salt: buf(salt), iterations, hash: 'SHA-256' }, base, 256);
    return new Uint8Array(bits);
  }
  // PBKDF2 is intentionally slow; the async variant yields to the UI thread between blocks.
  return noblePbkdf2Async(nobleSha256, enc.encode(password), salt, { c: iterations, dkLen: 32 });
}

async function encryptBackup(devices: StoredDevice[], password: string): Promise<any> {
  const salt = crypto.getRandomValues(new Uint8Array(16));
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const keyBytes = await deriveBackupKeyBytes(password, salt, BACKUP_ITERATIONS);
  const plain = enc.encode(JSON.stringify(devices));
  const ct = await aesGcmEncrypt(keyBytes, iv, plain);
  return {
    ciphertext: b64urlEncode(ct),
    nonce: b64urlEncode(iv),
    salt: b64urlEncode(salt),
    kdf: BACKUP_KDF,
    iterations: BACKUP_ITERATIONS,
  };
}

async function decryptBackup(backup: any, password: string): Promise<StoredDevice[] | null> {
  try {
    if (!backup || backup.kdf !== BACKUP_KDF) return null;
    const keyBytes = await deriveBackupKeyBytes(password, b64urlDecode(String(backup.salt)), Number(backup.iterations));
    const plain = await aesGcmDecrypt(keyBytes, b64urlDecode(String(backup.nonce)), b64urlDecode(String(backup.ciphertext)));
    const parsed = JSON.parse(dec.decode(plain));
    return Array.isArray(parsed) ? parsed as StoredDevice[] : null;
  } catch {
    return null;
  }
}

export async function changeKeyBackupPassword(newPassword: string): Promise<void> {
  if (!backupPassword) return;
  backupPassword = newPassword;
  backupSyncedFor = null;
  const device = await loadDevice();
  if (device) {
    await syncKeyBackup(device);
    notifyE2eeReady();
  }
}

/**
 * Unlocks encrypted history on a restored/QR session by verifying the account password and
 * downloading the encrypted device-key backup. Resolves true when the backup was decrypted.
 */
export async function unlockKeyHistory(password: string): Promise<boolean> {
  await request('/auth/verify-password', { method: 'POST', body: JSON.stringify({ password }) });
  primeKeyBackupPassword(password);
  const device = await ensureE2eeRegistered();
  const synced = await syncKeyBackup(device);
  notifyE2eeReady();
  return synced;
}

async function syncKeyBackup(device: StoredDevice): Promise<boolean> {
  const password = backupPassword;
  if (!password) return false;
  const marker = `${device.deviceId}`;
  if (backupSyncedFor === marker) return true;
  let existing: any = null;
  try {
    const data: any = await request('/e2ee/backup');
    existing = data?.backup || null;
  } catch {
    return false; // Offline: keep the server copy untouched and retry on a later call.
  }
  let existingDevices: StoredDevice[] = [];
  if (existing) {
    const decoded = await decryptBackup(existing, password);
    // Never overwrite a backup we cannot decrypt (e.g. wrong or rotated password).
    if (!decoded) return false;
    existingDevices = decoded;
  }
  const merged = [...existingDevices.filter((d) => d.deviceId !== device.deviceId), device];
  await saveCachedBackupDevices(merged);
  try {
    await request('/e2ee/backup', { method: 'PUT', body: JSON.stringify(await encryptBackup(merged, password)) });
    backupSyncedFor = marker;
  } catch { /* keep local cache; next login/sync retries */ }
  return true;
}

async function devicesForDecryption(): Promise<StoredDevice[]> {
  const result: StoredDevice[] = [];
  const current = await loadDevice();
  if (current) result.push(current);
  for (const old of await loadCachedBackupDevices()) {
    if (!result.some((d) => d.deviceId === old.deviceId)) result.push(old);
  }
  return result;
}

let registering: Promise<StoredDevice> | null = null;

export async function ensureE2eeRegistered(): Promise<StoredDevice> {
  if (registering) return registering;
  registering = (async () => {
    let device = await loadDevice();
    const createdNew = !device;
    if (!device) {
      const identity = await generateSigningKeyPair();
      const spk = await generateAgreementKeyPair();
      const bytes = crypto.getRandomValues(new Uint8Array(4));
      const spkId = 1 + (((bytes[0] << 16) | (bytes[1] << 8) | bytes[2]) % 1_000_000);
      const prekeys: StoredDevice['oneTimePrekeys'] = [];
      for (let i = 1; i <= PREKEY_COUNT; i++) {
        const pair = await generateAgreementKeyPair();
        prekeys.push({ keyId: i, publicKey: pair.publicKey, privateKey: pair.privateKey });
      }
      const deviceId = 1 + (((bytes[2] << 16) | (bytes[3] << 8) | bytes[0]) % 900_000);
      const registrationId = ((bytes[1] << 8) | bytes[2]) % 16_000;
      device = {
        deviceId, registrationId,
        identityPublic: identity.publicKey, identityPrivate: identity.privateKey,
        signedPrekeyId: spkId, signedPrekeyPublic: spk.publicKey, signedPrekeyPrivate: spk.privateKey,
        oneTimePrekeys: prekeys,
      };
      await saveDevice(device);
    }
    // Existing devices must not re-upload one-time prekeys the server already consumed.
    let existing: any = null;
    if (!createdNew) {
      try {
        const data: any = await request('/e2ee/devices');
        existing = (data.devices || []).find((d: any) => d.deviceId === device!.deviceId) || null;
      } catch { existing = null; }
    }
    if (createdNew || !existing) {
      const signature = await signDer(device.identityPrivate, enc.encode(device.signedPrekeyPublic));
      await request(`/e2ee/devices/${device.deviceId}`, {
        method: 'PUT',
        body: JSON.stringify({
          registrationId: device.registrationId,
          identityKey: device.identityPublic,
          signedPrekey: { keyId: device.signedPrekeyId, publicKey: device.signedPrekeyPublic, signature },
          oneTimePrekeys: device.oneTimePrekeys.map((p) => ({ keyId: p.keyId, publicKey: p.publicKey })),
        }),
      });
    } else {
      const remaining = Number(existing.oneTimePrekeyCount ?? 0);
      if (remaining <= 5) {
        let maxId = device.oneTimePrekeys.reduce((m, p) => Math.max(m, p.keyId), 0);
        const fresh: StoredDevice['oneTimePrekeys'] = [];
        for (let i = 0; i < PREKEY_COUNT; i++) {
          maxId += 1;
          const pair = await generateAgreementKeyPair();
          fresh.push({ keyId: maxId, publicKey: pair.publicKey, privateKey: pair.privateKey });
        }
        device.oneTimePrekeys = [...device.oneTimePrekeys, ...fresh];
        await saveDevice(device);
        await request(`/e2ee/devices/${device.deviceId}/prekeys`, {
          method: 'POST',
          body: JSON.stringify({ oneTimePrekeys: fresh.map((p) => ({ keyId: p.keyId, publicKey: p.publicKey })) }),
        });
      }
    }
    if (backupPassword) await syncKeyBackup(device);
    notifyE2eeReady();
    return device;
  })();
  try { return await registering; } finally { registering = null; }
}

function currentUserId(): string | null {
  try { return JSON.parse(authStorage.get('user') || 'null')?.id || null; } catch { return null; }
}

function deriveSalt(userId: string, deviceId: number, spkId: number, opkId?: number | null): Promise<Uint8Array> {
  return sha256(enc.encode(`${userId}:${deviceId}:${spkId}:${opkId ?? 0}`));
}

async function wrapForBundle(plaintext: Uint8Array, bundle: PrekeyBundle): Promise<DeviceEnvelope> {
  const ok = await verifyDer(bundle.identityKey, enc.encode(bundle.signedPrekey.publicKey), bundle.signedPrekey.signature);
  if (!ok) throw new Error(`Invalid signed prekey signature for device ${bundle.deviceId}`);
  const eph = await generateAgreementKeyPair();
  let ikm = await agree(eph.privateKey, bundle.signedPrekey.publicKey);
  if (bundle.oneTimePrekey) ikm = concat(ikm, await agree(eph.privateKey, bundle.oneTimePrekey.publicKey));
  const salt = await deriveSalt(bundle.userId, bundle.deviceId, bundle.signedPrekey.keyId, bundle.oneTimePrekey?.keyId ?? 0);
  const key = await hkdf(ikm, salt, enc.encode(INFO), 32);
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = await aesGcmEncrypt(key, iv, plaintext);
  return {
    userId: bundle.userId, deviceId: bundle.deviceId, epk: eph.publicKey,
    spkId: bundle.signedPrekey.keyId, opkId: bundle.oneTimePrekey?.keyId ?? null,
    iv: b64urlEncode(iv), ct: b64urlEncode(ct),
  };
}

export async function fetchBundles(userId: string): Promise<PrekeyBundle[]> {
  const data: any = await request(`/e2ee/users/${encodeURIComponent(userId)}/bundles`);
  return data.bundles || [];
}

export async function encryptForMembers(memberIds: string[], payload: E2eePayload): Promise<string | null> {
  const device = await ensureE2eeRegistered();
  const senderUserId = currentUserId();
  if (!senderUserId) return null;
  const members = Array.from(new Set([...memberIds, senderUserId]));
  const plaintext = enc.encode(JSON.stringify(payload));
  const bundles: PrekeyBundle[] = [];
  for (const memberId of members) {
    let list: PrekeyBundle[] = [];
    try { list = await fetchBundles(memberId); } catch { list = []; }
    if (list.length > 0) bundles.push(...list);
  }
  // Every available device gets an envelope. A member who has not registered a device yet is not
  // a reason to downgrade the message to plaintext; the message stays encrypted for all devices.
  if (bundles.length === 0) return null;
  const envelopes: DeviceEnvelope[] = [];
  for (const bundle of bundles) envelopes.push(await wrapForBundle(plaintext, bundle));
  const outer: E2eeEnvelope = { c: E2EE_VERSION, senderUserId, senderDeviceId: device.deviceId, envelopes };
  return JSON.stringify(outer);
}

/** Returns the public identity key of the local E2EE device (registering it if needed). */
export async function getOwnIdentityKey(): Promise<string> {
  const device = await ensureE2eeRegistered();
  return device.identityPublic;
}

/** Returns active peer device identity keys and how many key-change events exist in the server history. */
export async function getPeerE2eeState(userId: string): Promise<{ identityKeys: string[]; identityChanges: number }> {
  const data: any = await request(`/e2ee/users/${encodeURIComponent(userId)}/history`);
  const events = Array.isArray(data?.events) ? data.events : [];
  const active = new Map<number, string>();
  let identityChanges = 0;
  for (const event of events) {
    const deviceId = Number(event?.deviceId);
    if (!Number.isFinite(deviceId)) continue;
    if (event?.event === 'revoked') {
      active.delete(deviceId);
      continue;
    }
    if (typeof event?.identityKey === 'string' && event.identityKey.trim()) {
      if (event.event === 'identity_changed') identityChanges += 1;
      active.set(deviceId, event.identityKey.trim());
    }
  }
  return { identityKeys: Array.from(new Set(active.values())).sort(), identityChanges };
}

export async function decryptEnvelope(content: string): Promise<E2eePayload | null> {
  if (!content.startsWith('{') || !content.includes(E2EE_VERSION)) return null;
  const devices = await devicesForDecryption();
  const userId = currentUserId();
  if (devices.length === 0 || !userId) return null;
  let outer: E2eeEnvelope;
  try { outer = JSON.parse(content) as E2eeEnvelope; } catch { return null; }
  if (outer.c !== E2EE_VERSION || !Array.isArray(outer.envelopes)) return null;
  for (const device of devices) {
    for (const env of outer.envelopes) {
      if (env.userId !== userId || env.deviceId !== device.deviceId) continue;
      try {
        let ikm = await agree(device.signedPrekeyPrivate, env.epk);
        if (env.opkId != null) {
          const opk = device.oneTimePrekeys.find((p) => p.keyId === env.opkId);
          if (!opk) continue;
          ikm = concat(ikm, await agree(opk.privateKey, env.epk));
        }
        const salt = await deriveSalt(env.userId, env.deviceId, env.spkId, env.opkId);
        const key = await hkdf(ikm, salt, enc.encode(INFO), 32);
        const plain = await aesGcmDecrypt(key, b64urlDecode(env.iv), b64urlDecode(env.ct));
        return JSON.parse(dec.decode(plain)) as E2eePayload;
      } catch { /* try next envelope/device */ }
    }
  }
  return null;
}

export async function encryptAttachmentBytes(bytes: Uint8Array): Promise<{ key: string; iv: string; ciphertext: Uint8Array }> {
  const key = crypto.getRandomValues(new Uint8Array(32));
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ciphertext = await aesGcmEncrypt(key, iv, bytes);
  return { key: b64urlEncode(key), iv: b64urlEncode(iv), ciphertext };
}

export async function decryptAttachmentBytes(keyB64: string, ivB64: string, ciphertext: Uint8Array): Promise<Uint8Array> {
  return aesGcmDecrypt(b64urlDecode(keyB64), b64urlDecode(ivB64), ciphertext);
}

export async function encryptCallKey(participantIds: string[], callKeyB64: string): Promise<DeviceEnvelope[]> {
  await ensureE2eeRegistered();
  const bundles: PrekeyBundle[] = [];
  for (const id of Array.from(new Set(participantIds))) bundles.push(...await fetchBundles(id));
  const plaintext = enc.encode(JSON.stringify({ kind: 'callKey', callKey: callKeyB64 }));
  const envelopes: DeviceEnvelope[] = [];
  for (const bundle of bundles) envelopes.push(await wrapForBundle(plaintext, bundle));
  return envelopes;
}

export async function decryptCallKey(envelopes: DeviceEnvelope[]): Promise<string | null> {
  const devices = await devicesForDecryption();
  const userId = currentUserId();
  if (devices.length === 0 || !userId) return null;
  for (const device of devices) {
    for (const env of envelopes) {
      if (env.userId !== userId || env.deviceId !== device.deviceId) continue;
      try {
        let ikm = await agree(device.signedPrekeyPrivate, env.epk);
        if (env.opkId != null) {
          const opk = device.oneTimePrekeys.find((p) => p.keyId === env.opkId);
          if (!opk) continue;
          ikm = concat(ikm, await agree(opk.privateKey, env.epk));
        }
        const salt = await deriveSalt(env.userId, env.deviceId, env.spkId, env.opkId);
        const key = await hkdf(ikm, salt, enc.encode(INFO), 32);
        const plain = JSON.parse(dec.decode(await aesGcmDecrypt(key, b64urlDecode(env.iv), b64urlDecode(env.ct))));
        if (plain?.callKey) return String(plain.callKey);
      } catch { /* next */ }
    }
  }
  return null;
}

/** True when every conversation member (except the sender) has at least one registered E2EE device. */
export async function canEncryptConversation(memberIds: string[]): Promise<boolean> {
  const me = currentUserId();
  if (!me) return false;
  await ensureE2eeRegistered();
  for (const id of Array.from(new Set(memberIds)).filter((id) => id !== me)) {
    const bundles = await fetchBundles(id).catch(() => []);
    if (bundles.length === 0) return false;
  }
  return true;
}

/**
 * Uploads a file encrypted with a random AES-GCM key when conversation E2EE is possible.
 * Key and IV are placed after `#` in the returned URL; the URL itself is encrypted inside the
 * message envelope, so the server never sees the key. Falls back to a plain upload when any
 * participant lacks E2EE keys.
 */
export async function uploadFileMaybeEncrypted(file: File, memberIds: string[] | null, allowPlaintext: boolean = false, onProgress?: (percent: number) => void, signal?: AbortSignal): Promise<{ url: string; encrypted: boolean }> {
  const { storageAPI } = await import('./api');
  if (memberIds && memberIds.length > 0) {
    await ensureE2eeRegistered();
    const plain = new Uint8Array(await file.arrayBuffer());
    const encResult = await encryptAttachmentBytes(plain);
    const encryptedFile = new File([buf(encResult.ciphertext)], `${file.name}.enc`, { type: 'application/octet-stream' });
    const uploaded = await storageAPI.uploadFile(encryptedFile, onProgress, signal);
    const meta = `${encResult.key}:${encResult.iv}:${encodeURIComponent(file.name)}:${encodeURIComponent(file.type || 'application/octet-stream')}`;
    return { url: `${uploaded.url}#e2ee=${meta}`, encrypted: true };
  }
  if (!allowPlaintext) throw new Error('Не удалось определить участников чата для шифрования вложения.');
  const uploaded = await storageAPI.uploadFile(file, onProgress, signal);
  return { url: uploaded.url, encrypted: false };
}

/** Replaces `#e2ee=key:iv:name:type` URLs inside decrypted content with local decrypted blob URLs. */
export async function resolveEncryptedMediaUrls(content: string): Promise<string> {
  if (!content.includes('#e2ee=')) return content;
  const pattern = /(https?:\/\/[^\s)]+)#e2ee=([A-Za-z0-9_-]+):([A-Za-z0-9_-]+):([^:\s)]*):([^\s)]*)/g;
  const matches = Array.from(content.matchAll(pattern));
  let result = content;
  for (const match of matches) {
    const [full, url, key, iv, encName, encType] = match;
    try {
      const response = await fetch(url);
      if (!response.ok) continue;
      const cipher = new Uint8Array(await response.arrayBuffer());
      const plain = await decryptAttachmentBytes(key, iv, cipher);
      const type = decodeURIComponent(encType) || 'application/octet-stream';
      const name = decodeURIComponent(encName) || 'file';
      const blobUrl = URL.createObjectURL(new Blob([buf(plain)], { type }));
      // File cards need a human-friendly name suffix; media elements only need a usable blob URL.
      result = result.split(full).join(`${blobUrl}#name=${encodeURIComponent(name)}`);
    } catch { /* keep the original URL if decryption fails */ }
  }
  return result;
}

export async function getConversationMemberIds(roomId: string): Promise<string[]> {
  try {
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}`);
    return data?.conversation?.memberIds || data?.conversation?.members?.map((m: any) => m.userId || m.id) || [];
  } catch { return []; }
}

export async function encryptForConversation(roomId: string, payload: E2eePayload): Promise<string | null> {
  const members = await getConversationMemberIds(roomId);
  if (members.length === 0) return null;
  return encryptForMembers(members, payload);
}

export async function uploadForConversation(file: File, roomId?: string | null, allowPlaintext: boolean = false, onProgress?: (percent: number) => void, signal?: AbortSignal): Promise<{ url: string; encrypted: boolean }> {
  const members = roomId ? await getConversationMemberIds(roomId) : null;
  if (!roomId) throw new Error('Не удалось определить чат для шифрования вложения.');
  return uploadFileMaybeEncrypted(file, members && members.length > 0 ? members : null, allowPlaintext, onProgress, signal);
}

/** Low-level crypto helpers exposed only for cross-implementation interoperability tests. */
export const __e2eeCryptoTests = {
  sha256,
  hkdf,
  generateSigningKeyPair,
  generateAgreementKeyPair,
  signDer,
  verifyDer,
  agree,
  aesGcmEncrypt,
  aesGcmDecrypt,
  deriveBackupKeyBytes,
};

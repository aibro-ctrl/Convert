import { useEffect, useState } from 'react';
import { subscribeE2eeReady } from '../utils/e2ee';

/** Re-renders when local E2EE keys/backup devices become available so decryption can be retried. */
export function useE2eeReadyVersion(): number {
  const [version, setVersion] = useState(0);
  useEffect(() => subscribeE2eeReady(() => setVersion((value) => value + 1)), []);
  return version;
}

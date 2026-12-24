import { useEffect, useState } from 'react';
import { subscribePresence } from '../utils/presence';

/** Re-renders the calling component whenever the WebSocket presence snapshot changes. */
export function usePresenceVersion(): number {
  const [version, setVersion] = useState(0);
  useEffect(() => subscribePresence(() => setVersion((value) => value + 1)), []);
  return version;
}

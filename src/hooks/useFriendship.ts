import { useCallback, useEffect, useRef, useState } from 'react';
import { usersAPI } from '../utils/api';
import { toast } from '../components/ui/sonner';

export type FriendshipStatus = 'loading' | 'none' | 'outgoing' | 'incoming' | 'friend';

/**
 * Tracks the friendship state between the signed-in user and one other user, and exposes the
 * corresponding actions (send request, accept, reject). Shared by the chat header, chat info
 * panel and profile views so friend actions are available wherever a person is shown.
 */
export function useFriendship(userId: string | null | undefined, address?: string | null) {
  const [status, setStatus] = useState<FriendshipStatus>('loading');
  const [incomingKey, setIncomingKey] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const outgoingRef = useRef(false);

  const load = useCallback(async () => {
    if (!userId) { setStatus('none'); return; }
    try {
      const [friendsRes, requestsRes] = await Promise.all([
        usersAPI.getFriends(),
        usersAPI.getFriendRequests(),
      ]);
      const isFriend = (friendsRes.friends || []).some((f) => f.id === userId);
      if (isFriend) {
        outgoingRef.current = false;
        setIncomingKey(null);
        setStatus('friend');
        return;
      }
      const incoming = (requestsRes.requests || []).find((r) => r.id === userId);
      if (incoming) {
        outgoingRef.current = false;
        setIncomingKey(incoming.requestKey || userId);
        setStatus('incoming');
        return;
      }
      setIncomingKey(null);
      setStatus(outgoingRef.current ? 'outgoing' : 'none');
    } catch {
      // Keep the previous status when the network is unavailable.
    }
  }, [userId]);

  useEffect(() => {
    outgoingRef.current = false;
    setIncomingKey(null);
    setStatus(userId ? 'loading' : 'none');
    void load();
  }, [userId, load]);

  useEffect(() => {
    if (!userId) return;
    const onRealtime = (event: Event) => {
      const type = (event as CustomEvent).detail?.type;
      if (type === 'friend.accepted' || type === 'friend.rejected' || type === 'friend.request' || type === 'user.blocked') {
        void load();
      }
    };
    window.addEventListener('convert:realtime', onRealtime);
    return () => window.removeEventListener('convert:realtime', onRealtime);
  }, [userId, load]);

  const sendRequest = useCallback(async () => {
    if (!userId || busy) return;
    setBusy(true);
    try {
      await usersAPI.sendFriendRequest(userId, address || undefined);
      outgoingRef.current = true;
      setStatus('outgoing');
      toast.success('Заявка в друзья отправлена');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось отправить заявку');
    } finally {
      setBusy(false);
    }
  }, [userId, address, busy]);

  const respond = useCallback(async (accept: boolean) => {
    if (!userId || busy) return;
    setBusy(true);
    try {
      const key = incomingKey || userId;
      if (accept) await usersAPI.acceptFriendRequest(key);
      else await usersAPI.rejectFriendRequest(key);
      toast.success(accept ? 'Теперь вы друзья' : 'Заявка отклонена');
      outgoingRef.current = false;
      setIncomingKey(null);
      setStatus(accept ? 'friend' : 'none');
      void load();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось обработать заявку');
    } finally {
      setBusy(false);
    }
  }, [userId, incomingKey, busy, load]);

  return {
    status,
    busy,
    sendRequest,
    acceptRequest: () => respond(true),
    rejectRequest: () => respond(false),
    refresh: load,
  };
}

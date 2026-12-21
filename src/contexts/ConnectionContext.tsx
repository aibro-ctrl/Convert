import React, { createContext, useContext, useState, useEffect, useCallback, useRef } from 'react';
import { getApiOrigin } from '../utils/api';
import {
  MeshPreferences,
  MeshRuntimeSnapshot,
  meshRuntime,
} from '../services/mesh/runtime';
import { toast } from '../components/ui/sonner';

interface ConnectionContextType {
  isOnline: boolean;
  isConnecting: boolean;
  checkConnection: () => Promise<boolean>;
  /** Current mesh discovery/selection/gateway state (always available, never null). */
  mesh: MeshRuntimeSnapshot;
  /** Re-run discovery/selection/session restoration on demand (e.g. after login). */
  reconnect: () => Promise<void>;
  /** Fail over immediately if the active gateway stops responding. */
  failover: () => Promise<void>;
  updateMeshPreferences: (patch: Partial<MeshPreferences>) => Promise<void>;
  resetMeshPreferences: () => Promise<void>;
}

const ConnectionContext = createContext<ConnectionContextType | undefined>(undefined);

const INITIAL_MESH: MeshRuntimeSnapshot = meshRuntime.snapshot();

export function ConnectionProvider({ children }: { children: React.ReactNode }) {
  const [isOnline, setIsOnline] = useState(true);
  const [isConnecting, setIsConnecting] = useState(false);
  const [mesh, setMesh] = useState<MeshRuntimeSnapshot>(INITIAL_MESH);
  const lastGatewayRef = useRef<string | null>(INITIAL_MESH.gateway?.serverId ?? null);

  const applySnapshot = useCallback((snapshot: MeshRuntimeSnapshot) => {
    const nextGatewayId = snapshot.gateway?.serverId ?? null;
    const previousGatewayId = lastGatewayRef.current;
    const switched = Boolean(previousGatewayId && nextGatewayId && previousGatewayId !== nextGatewayId);
    if (switched && (snapshot.lastEvent?.type === 'failover' || snapshot.lastEvent?.type === 'server_switched')) {
      // Non-intrusive notification: ordinary users only see that the connection moved, not infra details.
      toast.info(
        snapshot.lastEvent?.type === 'failover' ? 'Соединение переключено на резервный сервер' : 'Выбран более подходящий сервер',
        { description: snapshot.gateway?.name },
      );
    }
    lastGatewayRef.current = nextGatewayId;
    setMesh(snapshot);
  }, []);

  const checkConnection = useCallback(async () => {
    try {
      setIsConnecting(true);
      const response = await fetch(`${getApiOrigin()}/api/v1/health`, {
        method: 'GET',
        signal: AbortSignal.timeout(5000),
      });
      const online = response.ok;
      setIsOnline(online);
      return online;
    } catch {
      setIsOnline(false);
      return false;
    } finally {
      setIsConnecting(false);
    }
  }, []);

  const reconnect = useCallback(async () => {
    const snapshot = await meshRuntime.connect();
    applySnapshot(snapshot);
    await checkConnection();
  }, [applySnapshot, checkConnection]);

  const failover = useCallback(async () => {
    const snapshot = await meshRuntime.failover();
    applySnapshot(snapshot);
    await checkConnection();
  }, [applySnapshot, checkConnection]);

  const updateMeshPreferences = useCallback(async (patch: Partial<MeshPreferences>) => {
    const snapshot = await meshRuntime.updatePreferences(patch);
    applySnapshot(snapshot);
    await checkConnection();
  }, [applySnapshot, checkConnection]);

  const resetMeshPreferences = useCallback(async () => {
    const snapshot = await meshRuntime.resetPreferences();
    applySnapshot(snapshot);
    await checkConnection();
  }, [applySnapshot, checkConnection]);

  useEffect(() => {
    meshRuntime.setListener(applySnapshot);
    meshRuntime.start();
    applySnapshot(meshRuntime.snapshot());
    checkConnection();

    const interval = setInterval(() => {
      checkConnection();
    }, 30000);

    const handleOnline = () => {
      checkConnection();
      void reconnect();
    };
    const handleOffline = () => {
      setIsOnline(false);
    };
    const handleVisibility = () => {
      if (document.visibilityState === 'visible') {
        checkConnection();
        void reconnect();
      }
    };
    window.addEventListener('online', handleOnline);
    window.addEventListener('offline', handleOffline);
    document.addEventListener('visibilitychange', handleVisibility);

    return () => {
      clearInterval(interval);
      meshRuntime.setListener(null);
      meshRuntime.stop();
      window.removeEventListener('online', handleOnline);
      window.removeEventListener('offline', handleOffline);
      document.removeEventListener('visibilitychange', handleVisibility);
    };
  }, [applySnapshot, checkConnection, reconnect]);

  return (
    <ConnectionContext.Provider
      value={{
        isOnline,
        isConnecting,
        checkConnection,
        mesh,
        reconnect,
        failover,
        updateMeshPreferences,
        resetMeshPreferences,
      }}
    >
      {children}
    </ConnectionContext.Provider>
  );
}

export function useConnection() {
  const context = useContext(ConnectionContext);
  if (context === undefined) {
    throw new Error('useConnection must be used within a ConnectionProvider');
  }
  return context;
}

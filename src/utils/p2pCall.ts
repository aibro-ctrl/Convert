// Peer-to-peer WebRTC voice/video calls signaled through the existing Convert realtime WebSocket.
// Media travels directly between devices (DTLS-SRTP encrypted by WebRTC) and works without an SFU.

export interface P2PParticipant {
  userId: string;
  name: string;
}

export type P2PSignal =
  | { kind: 'offer'; sdp: RTCSessionDescriptionInit }
  | { kind: 'answer'; sdp: RTCSessionDescriptionInit }
  | { kind: 'ice'; candidate: RTCIceCandidateInit };

export interface P2PPeerView {
  userId: string;
  name: string;
  stream: MediaStream | null;
  connected: boolean;
}

export interface P2PView {
  localStream: MediaStream | null;
  screenStream: MediaStream | null;
  peers: P2PPeerView[];
  micOn: boolean;
  camOn: boolean;
  screenOn: boolean;
  connected: boolean;
  status: string;
}

interface PeerEntry {
  pc: RTCPeerConnection;
  remoteStream: MediaStream | null;
  pendingIce: RTCIceCandidateInit[];
  localCandidates: RTCIceCandidateInit[];
  lastOfferSdp?: string;
  restarting?: boolean;
}

export interface P2PCallOptions {
  callId: string;
  selfUserId: string;
  kind: 'audio' | 'video';
  isCaller: boolean;
  participants: P2PParticipant[];
  sendSignal: (toUserId: string, data: P2PSignal) => void;
  onUpdate: () => void;
  onError?: (message: string) => void;
}

export class P2PCallSession {
  private readonly opts: P2PCallOptions;
  private readonly names = new Map<string, string>();
  private readonly peers = new Map<string, PeerEntry>();
  private localStream: MediaStream | null = null;
  private screenStream: MediaStream | null = null;
  private micOn = true;
  private camOn = false;
  private screenOn = false;
  private status = 'Подключение…';
  private destroyed = false;
  private started = false;
  private startPromise: Promise<void> = Promise.resolve();
  private signalChain: Promise<void> = Promise.resolve();
  private retryTimer: number | null = null;

  constructor(opts: P2PCallOptions) {
    this.opts = opts;
    for (const p of opts.participants) {
      if (p.userId !== opts.selfUserId) this.names.set(p.userId, p.name);
    }
  }

  get callId(): string { return this.opts.callId; }

  getView(): P2PView {
    const peers: P2PPeerView[] = [];
    for (const [userId, entry] of this.peers) {
      peers.push({
        userId,
        name: this.names.get(userId) || 'Участник',
        stream: entry.remoteStream,
        connected: entry.pc.connectionState === 'connected' || entry.pc.iceConnectionState === 'connected' || entry.pc.iceConnectionState === 'completed',
      });
    }
    return {
      localStream: this.localStream,
      screenStream: this.screenStream,
      peers,
      micOn: this.micOn,
      camOn: this.camOn,
      screenOn: this.screenOn,
      connected: peers.some((p) => p.connected),
      status: this.status,
    };
  }

  isConnected(): boolean {
    return this.getView().connected;
  }

  private emit(): void {
    if (!this.destroyed) this.opts.onUpdate();
  }

  private setStatus(status: string): void {
    this.status = status;
    this.emit();
  }

  start(): Promise<void> {
    if (this.started) return this.startPromise;
    this.started = true;
    this.startPromise = this.startInternal();
    return this.startPromise;
  }

  private async startInternal(): Promise<void> {
    if (this.destroyed) return;
    this.setStatus('Получение доступа к микрофону…');
    if (!navigator.mediaDevices?.getUserMedia) {
      this.status = 'Ошибка доступа';
      this.opts.onError?.('Для звонка с микрофоном и камерой откройте Конверт по защищённому адресу (HTTPS).');
      this.emit();
      return;
    }
    try {
      const constraints: MediaStreamConstraints = {
        audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
        video: this.opts.kind === 'video'
          ? { width: { ideal: 1280 }, height: { ideal: 720 }, facingMode: 'user' }
          : false,
      };
      this.localStream = await navigator.mediaDevices.getUserMedia(constraints);
      this.micOn = this.localStream.getAudioTracks().length > 0;
      this.camOn = this.opts.kind === 'video' && this.localStream.getVideoTracks().length > 0;
      for (const track of this.localStream.getAudioTracks()) track.enabled = this.micOn;
      for (const track of this.localStream.getVideoTracks()) track.enabled = this.camOn;
    } catch (error: any) {
      const message = error?.name === 'NotAllowedError'
        ? 'Нет доступа к микрофону или камере. Разрешите использование устройств в браузере.'
        : error?.name === 'NotFoundError'
          ? 'Микрофон или камера не найдены на этом устройстве.'
          : (error?.message || 'Не удалось получить доступ к микрофону или камере');
      this.status = 'Ошибка доступа';
      this.opts.onError?.(message);
      this.emit();
      return;
    }
    if (this.destroyed) return;
    this.status = this.opts.isCaller ? 'Ожидание ответа…' : 'Подключение…';
    this.emit();
    // Deterministic initiator per pair (smaller user id) keeps the mesh free of glare.
    for (const userId of Array.from(this.names.keys()).sort()) {
      if (this.opts.selfUserId < userId) {
        try { await this.createOffer(userId); } catch (e) { console.warn('P2P offer failed', e); }
      }
    }
    // Signaling frames can be lost while the callee is still ringing / opening the call stage.
    // Re-send the current local description and ICE candidates until media actually connects.
    if (this.retryTimer == null) {
      this.retryTimer = window.setInterval(() => this.retryPendingSignals(), 1200);
    }
  }

  private ensurePeer(userId: string): PeerEntry {
    const existing = this.peers.get(userId);
    if (existing) return existing;
    const pc = new RTCPeerConnection({
      iceServers: [
        { urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302', 'stun:stun.cloudflare.com:3478'] },
        {
          urls: ['turn:153.76.208.62:34780?transport=udp', 'turn:153.76.208.62:34780?transport=tcp'],
          username: 'convert',
          credential: 'ConvTurn2026!',
        },
      ],
      iceCandidatePoolSize: 4,
      bundlePolicy: 'max-bundle',
      rtcpMuxPolicy: 'require',
    });
    const entry: PeerEntry = { pc, remoteStream: null, pendingIce: [], localCandidates: [] };
    this.peers.set(userId, entry);
    if (this.localStream) {
      for (const track of this.localStream.getTracks()) pc.addTrack(track, this.localStream);
    }
    pc.onicecandidate = (event) => {
      if (event.candidate && !this.destroyed) {
        const candidate = event.candidate.toJSON();
        entry.localCandidates.push(candidate);
        if (entry.localCandidates.length > 80) entry.localCandidates.shift();
        this.opts.sendSignal(userId, { kind: 'ice', candidate });
      }
    };
    pc.oniceconnectionstatechange = () => {
      if (this.destroyed) return;
      if (this.isConnected()) this.status = 'Подключено';
      this.emit();
    };
    pc.ontrack = (event) => {
      if (!entry.remoteStream) entry.remoteStream = new MediaStream();
      if (!entry.remoteStream.getTracks().some((t) => t.id === event.track.id)) {
        entry.remoteStream.addTrack(event.track);
      }
      this.emit();
    };
    pc.onconnectionstatechange = () => {
      if (this.destroyed) return;
      const connected = this.isConnected();
      if (connected) this.status = 'Подключено';
      else if (pc.connectionState === 'connecting') this.status = 'Подключение…';
      else if (pc.connectionState === 'failed') {
        this.status = 'Ошибка соединения';
        this.opts.onError?.('Не удалось установить соединение. Возможно, сеть блокирует прямой канал.');
      }
      this.emit();
    };
    this.emit();
    return entry;
  }

  private async createOffer(userId: string): Promise<void> {
    const entry = this.ensurePeer(userId);
    const offer = await entry.pc.createOffer();
    await entry.pc.setLocalDescription(offer);
    this.opts.sendSignal(userId, { kind: 'offer', sdp: entry.pc.localDescription || offer });
  }

  private sendCandidates(userId: string, entry: PeerEntry): void {
    for (const candidate of entry.localCandidates.slice(-40)) {
      this.opts.sendSignal(userId, { kind: 'ice', candidate });
    }
  }

  private retryPendingSignals(): void {
    if (this.destroyed) return;
    for (const [userId, entry] of this.peers) {
      const pc = entry.pc;
      const connected = pc.connectionState === 'connected' || pc.iceConnectionState === 'connected' || pc.iceConnectionState === 'completed';
      if (connected || pc.connectionState === 'closed') continue;
      const local = pc.localDescription;
      if (local?.type === 'offer' && pc.signalingState === 'have-local-offer' && !pc.remoteDescription) {
        this.opts.sendSignal(userId, { kind: 'offer', sdp: local });
      } else if (local?.type === 'answer' && pc.signalingState === 'stable') {
        this.opts.sendSignal(userId, { kind: 'answer', sdp: local });
      }
      this.sendCandidates(userId, entry);
      if (pc.connectionState === 'failed' && !entry.restarting && this.opts.selfUserId < userId) {
        entry.restarting = true;
        window.setTimeout(() => { entry.restarting = false; }, 4000);
        void this.restartIce(userId, entry);
      }
    }
  }

  private async restartIce(userId: string, entry: PeerEntry): Promise<void> {
    try {
      const pc = entry.pc;
      if (this.destroyed || pc.signalingState !== 'stable') return;
      pc.restartIce();
      const offer = await pc.createOffer({ iceRestart: true });
      await pc.setLocalDescription(offer);
      entry.localCandidates = [];
      this.opts.sendSignal(userId, { kind: 'offer', sdp: pc.localDescription || offer });
    } catch (error) {
      console.warn('P2P ICE restart failed', error);
    }
  }

  handleSignal(fromUserId: string, data: P2PSignal): void {
    this.signalChain = this.signalChain.then(async () => {
      await this.startPromise.catch(() => {});
      if (this.destroyed || !data || !fromUserId || fromUserId === this.opts.selfUserId) return;
      if (!this.names.has(fromUserId)) this.names.set(fromUserId, 'Участник');
      const entry = this.ensurePeer(fromUserId);
      const pc = entry.pc;
      try {
        if (data.kind === 'offer') {
          if (pc.signalingState !== 'stable') return;
          const offerSdp = data.sdp?.sdp || '';
          // The same offer may be retried while ringing or when the answer was lost; reply with
          // the existing answer and candidates instead of renegotiating the peer connection.
          if (entry.lastOfferSdp && entry.lastOfferSdp === offerSdp && pc.remoteDescription && pc.localDescription?.type === 'answer') {
            this.opts.sendSignal(fromUserId, { kind: 'answer', sdp: pc.localDescription });
            this.sendCandidates(fromUserId, entry);
            return;
          }
          await pc.setRemoteDescription(new RTCSessionDescription(data.sdp));
          entry.lastOfferSdp = offerSdp;
          await this.flushIce(entry);
          const answer = await pc.createAnswer();
          await pc.setLocalDescription(answer);
          this.opts.sendSignal(fromUserId, { kind: 'answer', sdp: pc.localDescription || answer });
          this.sendCandidates(fromUserId, entry);
        } else if (data.kind === 'answer') {
          if (pc.signalingState !== 'have-local-offer') return;
          await pc.setRemoteDescription(new RTCSessionDescription(data.sdp));
          await this.flushIce(entry);
        } else if (data.kind === 'ice') {
          if (pc.remoteDescription) {
            await pc.addIceCandidate(new RTCIceCandidate(data.candidate)).catch(() => {});
          } else {
            entry.pendingIce.push(data.candidate);
          }
        }
      } catch (error) {
        console.warn('P2P signal handling failed', error);
      }
    }).catch(() => {});
  }

  private async flushIce(entry: PeerEntry): Promise<void> {
    const pending = entry.pendingIce.splice(0);
    for (const candidate of pending) {
      await entry.pc.addIceCandidate(new RTCIceCandidate(candidate)).catch(() => {});
    }
  }

  setMicEnabled(enabled: boolean): void {
    this.micOn = enabled;
    const tracks = this.localStream?.getAudioTracks() || [];
    if (enabled && tracks.length === 0 && !this.destroyed) {
      void navigator.mediaDevices.getUserMedia({ audio: true }).then((stream) => {
        const track = stream.getAudioTracks()[0];
        if (!track || this.destroyed) return;
        if (!this.localStream) this.localStream = new MediaStream();
        this.localStream.addTrack(track);
        for (const entry of this.peers.values()) entry.pc.addTrack(track, this.localStream);
        this.emit();
      }).catch(() => {
        this.micOn = false;
        this.opts.onError?.('Нет доступа к микрофону');
        this.emit();
      });
    }
    tracks.forEach((t) => { t.enabled = enabled; });
    this.emit();
  }

  setCamEnabled(enabled: boolean): void {
    this.camOn = enabled;
    const tracks = this.localStream?.getVideoTracks() || [];
    if (enabled && tracks.length === 0 && !this.destroyed && this.opts.kind === 'video') {
      void navigator.mediaDevices.getUserMedia({ video: { width: { ideal: 1280 }, height: { ideal: 720 }, facingMode: 'user' } }).then((stream) => {
        const track = stream.getVideoTracks()[0];
        if (!track || this.destroyed) return;
        if (!this.localStream) this.localStream = new MediaStream();
        this.localStream.addTrack(track);
        for (const entry of this.peers.values()) {
          const sender = entry.pc.getSenders().find((s) => s.track?.kind === 'video' || s.track === null);
          if (sender) void sender.replaceTrack(track).catch(() => {});
          else entry.pc.addTrack(track, this.localStream);
        }
        this.emit();
      }).catch(() => {
        this.camOn = false;
        this.opts.onError?.('Нет доступа к камере');
        this.emit();
      });
    }
    tracks.forEach((t) => { t.enabled = enabled; });
    this.emit();
  }

  async toggleScreenShare(): Promise<void> {
    if (this.screenOn) {
      this.stopScreenShare();
      return;
    }
    if (this.opts.kind !== 'video') return;
    const display = await navigator.mediaDevices.getDisplayMedia({ video: true, audio: false });
    const screenTrack = display.getVideoTracks()[0];
    if (!screenTrack) return;
    this.screenStream = display;
    this.screenOn = true;
    screenTrack.onended = () => this.stopScreenShare();
    for (const entry of this.peers.values()) {
      const sender = entry.pc.getSenders().find((s) => s.track?.kind === 'video' || (s.track === null && s.replaceTrack));
      if (sender) {
        await sender.replaceTrack(screenTrack).catch(() => {});
      } else if (this.localStream) {
        entry.pc.addTrack(screenTrack, display);
      }
    }
    this.emit();
  }

  stopScreenShare(): void {
    if (!this.screenOn) return;
    const cameraTrack = this.localStream?.getVideoTracks()[0] || null;
    if (cameraTrack) cameraTrack.enabled = this.camOn;
    for (const entry of this.peers.values()) {
      const sender = entry.pc.getSenders().find((s) => s.track?.kind === 'video' || (s.track === null && s.replaceTrack));
      if (sender && cameraTrack) void sender.replaceTrack(cameraTrack).catch(() => {});
    }
    this.screenStream?.getTracks().forEach((t) => t.stop());
    this.screenStream = null;
    this.screenOn = false;
    this.emit();
  }

  async switchCamera(): Promise<void> {
    if (this.opts.kind !== 'video' || !this.localStream) return;
    const devices = (await navigator.mediaDevices.enumerateDevices()).filter((d) => d.kind === 'videoinput');
    if (devices.length < 2) return;
    const current = this.localStream.getVideoTracks()[0];
    const currentId = current?.getSettings().deviceId;
    const index = Math.max(0, devices.findIndex((d) => d.deviceId === currentId));
    const next = devices[(index + 1) % devices.length];
    const stream = await navigator.mediaDevices.getUserMedia({
      video: { deviceId: { exact: next.deviceId }, width: { ideal: 1280 }, height: { ideal: 720 } },
    });
    const newTrack = stream.getVideoTracks()[0];
    if (!newTrack) return;
    newTrack.enabled = this.camOn;
    for (const entry of this.peers.values()) {
      const sender = entry.pc.getSenders().find((s) => s.track?.kind === 'video' || (s.track === null && s.replaceTrack));
      if (sender) await sender.replaceTrack(newTrack).catch(() => {});
      else entry.pc.addTrack(newTrack, this.localStream);
    }
    if (current) {
      this.localStream.removeTrack(current);
      current.stop();
    }
    this.localStream.addTrack(newTrack);
    this.camOn = true;
    this.emit();
  }

  destroy(): void {
    if (this.destroyed) return;
    this.destroyed = true;
    if (this.retryTimer != null) { window.clearInterval(this.retryTimer); this.retryTimer = null; }
    for (const entry of this.peers.values()) {
      try { entry.pc.onicecandidate = null; entry.pc.ontrack = null; entry.pc.onconnectionstatechange = null; entry.pc.close(); } catch { /* ignore */ }
    }
    this.peers.clear();
    for (const stream of [this.localStream, this.screenStream]) {
      stream?.getTracks().forEach((t) => { try { t.stop(); } catch { /* ignore */ } });
    }
    this.localStream = null;
    this.screenStream = null;
    this.peers.clear();
  }
}

export type DeviceRole = 'pc' | 'phone';
export type StreamDirection = 'phone-to-pc' | 'pc-to-phone' | 'both';
export type TransportMode = 'webrtc' | 'ws-pcm';

export interface PeerInfo {
  role: DeviceRole;
  label: string;
  joinedAt: number;
}

export interface RoomSummary {
  roomCode: string;
  createdAt: number;
  expiresAt: number;
  peers: PeerInfo[];
  direction: StreamDirection;
}

export type SignalMessage =
  | {
      type: 'join';
      roomCode: string;
      role: DeviceRole;
      label?: string;
    }
  | {
      type: 'joined';
      roomCode: string;
      role: DeviceRole;
      peers: PeerInfo[];
      direction: StreamDirection;
    }
  | {
      type: 'peer-joined';
      peer: PeerInfo;
      peers: PeerInfo[];
    }
  | {
      type: 'peer-left';
      role: DeviceRole;
      peers: PeerInfo[];
    }
  | {
      type: 'mode-change';
      direction: StreamDirection;
    }
  | {
      type: 'offer';
      sdp: string;
      from: DeviceRole;
    }
  | {
      type: 'answer';
      sdp: string;
      from: DeviceRole;
    }
  | {
      type: 'ice-candidate';
      candidate: unknown;
      from: DeviceRole;
    }
  | {
      type: 'stream-state';
      streaming: boolean;
      codec: string;
      sampleRate: number;
      bitrateKbps: number;
      from: DeviceRole;
    }
  | {
      type: 'ping';
      ts: number;
    }
  | {
      type: 'pong';
      ts: number;
      serverTs: number;
    }
  | {
      type: 'error';
      message: string;
    };

export function normalizeRoomCode(input: string): string {
  return input.replace(/\D/g, '').slice(0, 6);
}

export function isValidRoomCode(code: string): boolean {
  return /^\d{6}$/.test(code);
}

export function formatRoomCode(code: string): string {
  const clean = normalizeRoomCode(code);
  if (clean.length <= 3) return clean;
  return `${clean.slice(0, 3)} ${clean.slice(3)}`;
}

export function generateRoomCode(randomFn: () => number = Math.random): string {
  const num = Math.floor(100000 + randomFn() * 900000);
  return String(Math.min(999999, Math.max(100000, num)));
}

export function parseSignalMessage(raw: string): SignalMessage | null {
  try {
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== 'object' || !('type' in parsed)) {
      return null;
    }
    const candidate = parsed as { type?: unknown };
    if (typeof candidate.type !== 'string') {
      return null;
    }
    return parsed as SignalMessage;
  } catch {
    return null;
  }
}

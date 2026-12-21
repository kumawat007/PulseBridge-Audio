import { useCallback, useEffect, useRef, useState } from 'react';
import { computeRmsDb, detectExternalAudioOutput, type ExternalOutputCheck, tuneOpusSdp } from '../lib/audioEngineMath';
import {
  type DeviceRole,
  type PeerInfo,
  type SignalMessage,
  type StreamDirection,
  isValidRoomCode,
  normalizeRoomCode,
  parseSignalMessage,
} from '../lib/roomProtocol';

export type AudioInputSource = 'mic' | 'system' | 'tone';
export type ConnectionStatus = 'idle' | 'connecting' | 'waiting' | 'paired' | 'streaming' | 'loopback' | 'error';

export interface AudioSettings {
  bitrateKbps: 128 | 256 | 384 | 510;
  ptimeMs: 5 | 10 | 20;
  jitterBufferMs: number;
  stereo: boolean;
  echoCancellation: boolean;
  noiseSuppression: boolean;
  autoGainControl: boolean;
  gainPercent: number;
}

export interface LiveTelemetry {
  rttMs: number | null;
  jitterMs: number | null;
  jitterBufferDelayMs: number | null;
  bitrateKbps: number;
  packetLossPct: number;
  rmsDb: number;
  peakDb: number;
}

export interface AudioDeviceOption {
  deviceId: string;
  label: string;
  kind: 'audioinput' | 'audiooutput';
}

const DEFAULT_SETTINGS: AudioSettings = {
  bitrateKbps: 384,
  ptimeMs: 10,
  jitterBufferMs: 8,
  stereo: true,
  echoCancellation: true,
  noiseSuppression: true,
  autoGainControl: true,
  gainPercent: 100,
};

export function useAudioBridge(initialRole: DeviceRole, initialRoom?: string) {
  const [role, setRole] = useState<DeviceRole>(initialRole);
  const [direction, setDirection] = useState<StreamDirection>('both');
  const [roomCode, setRoomCode] = useState<string>(initialRoom ? normalizeRoomCode(initialRoom) : '');
  const [status, setStatus] = useState<ConnectionStatus>('idle');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [peers, setPeers] = useState<PeerInfo[]>([]);
  const [inputSource, setInputSource] = useState<AudioInputSource>('mic');
  const [settings, setSettings] = useState<AudioSettings>(DEFAULT_SETTINGS);
  const [inputDevices, setInputDevices] = useState<AudioDeviceOption[]>([]);
  const [outputDevices, setOutputDevices] = useState<AudioDeviceOption[]>([]);
  const [selectedInputId, setSelectedInputId] = useState<string>('default');
  const [selectedOutputId, setSelectedOutputId] = useState<string>('default');
  const [isMuted, setIsMuted] = useState(false);
  const [externalOutput, setExternalOutput] = useState<ExternalOutputCheck>({
    state: 'unknown',
    deviceLabel: null,
  });

  const [telemetry, setTelemetry] = useState<LiveTelemetry>({
    rttMs: null,
    jitterMs: null,
    jitterBufferDelayMs: null,
    bitrateKbps: 0,
    packetLossPct: 0,
    rmsDb: -60,
    peakDb: -60,
  });

  const wsRef = useRef<WebSocket | null>(null);
  const pcRef = useRef<RTCPeerConnection | null>(null);
  const loopbackPc2Ref = useRef<RTCPeerConnection | null>(null);
  const localStreamRef = useRef<MediaStream | null>(null);
  const remoteAudioElRef = useRef<HTMLAudioElement | null>(null);
  const audioCtxRef = useRef<AudioContext | null>(null);
  const remoteAudioCtxRef = useRef<AudioContext | null>(null);
  const analyserRef = useRef<AnalyserNode | null>(null);
  const gainNodeRef = useRef<GainNode | null>(null);
  const toneOscillatorsRef = useRef<OscillatorNode[]>([]);
  const prevBytesRef = useRef<{ bytes: number; ts: number }>({ bytes: 0, ts: Date.now() });

  const roleRef = useRef(role);
  roleRef.current = role;
  const directionRef = useRef(direction);
  directionRef.current = direction;
  const settingsRef = useRef(settings);
  settingsRef.current = settings;
  const isMutedRef = useRef(isMuted);
  isMutedRef.current = isMuted;
  const externalOutputStateRef = useRef(externalOutput.state);
  externalOutputStateRef.current = externalOutput.state;

  const safeSendSignal = useCallback((ws: WebSocket | null, msg: SignalMessage) => {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(msg));
    }
  }, []);

  const isSender =
    direction === 'both' ||
    (direction === 'phone-to-pc' && role === 'phone') ||
    (direction === 'pc-to-phone' && role === 'pc');

  const isReceiver =
    direction === 'both' ||
    (direction === 'phone-to-pc' && role === 'pc') ||
    (direction === 'pc-to-phone' && role === 'phone');

  const refreshDevices = useCallback(async () => {
    if (!navigator.mediaDevices?.enumerateDevices) return;
    try {
      const devices = await navigator.mediaDevices.enumerateDevices();
      const inputs = devices
        .filter((d) => d.kind === 'audioinput')
        .map((d, idx) => ({
          deviceId: d.deviceId,
          label: d.label || `Microphone ${idx + 1}`,
          kind: 'audioinput' as const,
        }));
      const outputs = devices
        .filter((d) => d.kind === 'audiooutput')
        .map((d, idx) => ({
          deviceId: d.deviceId,
          label: d.label || `Output Device ${idx + 1}`,
          kind: 'audiooutput' as const,
        }));
      setInputDevices(inputs);
      setOutputDevices(outputs);
      setExternalOutput(detectExternalAudioOutput(devices));
    } catch {
      // Ignore permission-gated enumeration errors
    }
  }, []);

  useEffect(() => {
    refreshDevices();
    const md = navigator.mediaDevices;
    if (!md?.addEventListener) return;
    md.addEventListener('devicechange', refreshDevices);
    return () => {
      md.removeEventListener('devicechange', refreshDevices);
    };
  }, [refreshDevices]);

  useEffect(() => {
    if (!remoteAudioElRef.current) return;
    const blockSpeaker =
      role === 'phone' &&
      (direction === 'pc-to-phone' || direction === 'both') &&
      externalOutput.state === 'speaker-only';
    remoteAudioElRef.current.muted = blockSpeaker || isMuted;
    remoteAudioElRef.current.volume = Math.max(0, Math.min(1, settings.gainPercent / 100));
  }, [direction, externalOutput.state, isMuted, role, settings.gainPercent]);

  const cleanupMedia = useCallback(() => {
    for (const osc of toneOscillatorsRef.current) {
      try {
        osc.stop();
        osc.disconnect();
      } catch {
        // Ignore already stopped oscillators
      }
    }
    toneOscillatorsRef.current = [];

    if (localStreamRef.current) {
      localStreamRef.current.getTracks().forEach((t) => t.stop());
      localStreamRef.current = null;
    }

    if (pcRef.current) {
      pcRef.current.close();
      pcRef.current = null;
    }
    if (loopbackPc2Ref.current) {
      loopbackPc2Ref.current.close();
      loopbackPc2Ref.current = null;
    }

    if (remoteAudioElRef.current) {
      remoteAudioElRef.current.srcObject = null;
    }

    if (audioCtxRef.current && audioCtxRef.current.state !== 'closed') {
      audioCtxRef.current.close().catch(() => {});
      audioCtxRef.current = null;
    }
    if (remoteAudioCtxRef.current && remoteAudioCtxRef.current.state !== 'closed') {
      remoteAudioCtxRef.current.close().catch(() => {});
      remoteAudioCtxRef.current = null;
    }
    analyserRef.current = null;
    gainNodeRef.current = null;
  }, []);

  const disconnectRoom = useCallback(() => {
    cleanupMedia();
    if (wsRef.current) {
      wsRef.current.close();
      wsRef.current = null;
    }
    setPeers([]);
    setStatus('idle');
    setErrorMessage(null);
    setTelemetry({
      rttMs: null,
      jitterMs: null,
      jitterBufferDelayMs: null,
      bitrateKbps: 0,
      packetLossPct: 0,
      rmsDb: -60,
      peakDb: -60,
    });
  }, [cleanupMedia]);

  useEffect(() => {
    return () => {
      disconnectRoom();
    };
  }, [disconnectRoom]);

  const ensureAudioGraph = useCallback((sourceStream: MediaStream): MediaStream => {
    const AudioContextClass =
      window.AudioContext ||
      (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
    const ctx = new AudioContextClass({
      latencyHint: 'interactive',
      sampleRate: 48000,
    });
    audioCtxRef.current = ctx;

    const srcNode = ctx.createMediaStreamSource(sourceStream);
    const gainNode = ctx.createGain();
    gainNode.gain.value = isMuted ? 0 : settingsRef.current.gainPercent / 100;
    gainNodeRef.current = gainNode;

    const analyser = ctx.createAnalyser();
    analyser.fftSize = 2048;
    analyser.smoothingTimeConstant = 0.72;
    analyserRef.current = analyser;

    const dest = ctx.createMediaStreamDestination();
    srcNode.connect(gainNode);
    gainNode.connect(analyser);
    gainNode.connect(dest);

    return dest.stream;
  }, [isMuted]);

  const attachRemoteOutput = useCallback(async (stream: MediaStream) => {
    if (!remoteAudioElRef.current) {
      const el = new Audio();
      el.autoplay = true;
      remoteAudioElRef.current = el;
    }
    const el = remoteAudioElRef.current;
    el.srcObject = stream;
    const blockSpeaker =
      roleRef.current === 'phone' &&
      (directionRef.current === 'pc-to-phone' || directionRef.current === 'both') &&
      externalOutputStateRef.current === 'speaker-only';
    el.muted = blockSpeaker || isMutedRef.current;
    el.volume = Math.max(0, Math.min(1, settingsRef.current.gainPercent / 100));

    const sinkable = el as HTMLAudioElement & { setSinkId?: (id: string) => Promise<void> };
    if (selectedOutputId && selectedOutputId !== 'default' && typeof sinkable.setSinkId === 'function') {
      try {
        await sinkable.setSinkId(selectedOutputId);
      } catch {
        // Fallback to default output
      }
    }

    // Hook remote stream into WebAudio AnalyserNode for live spectrum & VU monitoring
    try {
      if (remoteAudioCtxRef.current && remoteAudioCtxRef.current.state !== 'closed') {
        await remoteAudioCtxRef.current.close().catch(() => {});
      }
      const AudioContextClass =
        window.AudioContext ||
        (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
      const ctx = new AudioContextClass({ latencyHint: 'interactive', sampleRate: 48000 });
      remoteAudioCtxRef.current = ctx;
      await ctx.resume().catch(() => {});
      const src = ctx.createMediaStreamSource(stream);
      const analyser = ctx.createAnalyser();
      analyser.fftSize = 2048;
      analyser.smoothingTimeConstant = 0.72;
      const silentSink = ctx.createGain();
      silentSink.gain.value = 0;
      src.connect(analyser);
      analyser.connect(silentSink);
      silentSink.connect(ctx.destination);
      if (!analyserRef.current) {
        analyserRef.current = analyser;
      }
    } catch {
      // Visualizer optional if AudioContext blocked
    }

    el.play().catch(() => {});
  }, [selectedOutputId]);

  const applyReceiverJitterTarget = useCallback((pc: RTCPeerConnection, targetMs: number) => {
    const receivers = pc.getReceivers();
    for (const receiver of receivers) {
      const ext = receiver as RTCRtpReceiver & {
        playoutDelayHint?: number;
        jitterBufferTarget?: number;
      };
      const seconds = Math.max(0, targetMs / 1000);
      if ('playoutDelayHint' in ext) {
        ext.playoutDelayHint = seconds;
      }
      if ('jitterBufferTarget' in ext) {
        ext.jitterBufferTarget = targetMs;
      }
    }
  }, []);

  const createConfiguredPeerConnection = useCallback(
    (onIceCandidate: (candidate: RTCIceCandidate) => void) => {
      const pc = new RTCPeerConnection({
        iceServers: [
          { urls: 'stun:stun.l.google.com:19302' },
          { urls: 'stun:stun1.l.google.com:19302' },
        ],
        bundlePolicy: 'max-bundle',
      });

      pc.onicecandidate = (event) => {
        if (event.candidate) {
          onIceCandidate(event.candidate);
        }
      };

      pc.ontrack = (event) => {
        const stream = event.streams[0] || new MediaStream([event.track]);
        applyReceiverJitterTarget(pc, settingsRef.current.jitterBufferMs);
        attachRemoteOutput(stream);
        setStatus('streaming');
      };

      return pc;
    },
    [applyReceiverJitterTarget, attachRemoteOutput]
  );

  const captureConfiguredAudioStream = useCallback(
    async (sourceMode: AudioInputSource): Promise<MediaStream> => {
      if (sourceMode === 'tone') {
        const AudioContextClass =
          window.AudioContext ||
          (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
        const ctx = new AudioContextClass({ latencyHint: 'interactive', sampleRate: 48000 });
        await ctx.resume().catch(() => {});
        const osc1 = ctx.createOscillator();
        const osc2 = ctx.createOscillator();
        const osc3 = ctx.createOscillator();
        osc1.type = 'sine';
        osc2.type = 'triangle';
        osc3.type = 'sine';
        osc1.frequency.value = 220;
        osc2.frequency.value = 277.18;
        osc3.frequency.value = 329.63;

        const mixGain = ctx.createGain();
        mixGain.gain.value = 0.18;
        const dest = ctx.createMediaStreamDestination();

        osc1.connect(mixGain);
        osc2.connect(mixGain);
        osc3.connect(mixGain);
        mixGain.connect(dest);

        const analyser = ctx.createAnalyser();
        analyser.fftSize = 2048;
        analyser.smoothingTimeConstant = 0.72;
        const silentSink = ctx.createGain();
        silentSink.gain.value = 0;
        mixGain.connect(analyser);
        analyser.connect(silentSink);
        silentSink.connect(ctx.destination);
        analyserRef.current = analyser;

        osc1.start();
        osc2.start();
        osc3.start();
        toneOscillatorsRef.current = [osc1, osc2, osc3];
        audioCtxRef.current = ctx;
        return dest.stream;
      }

      if (sourceMode === 'system') {
        const displayStream = await navigator.mediaDevices.getDisplayMedia({
          video: true,
          audio: {
            echoCancellation: false,
            noiseSuppression: false,
            autoGainControl: false,
            sampleRate: 48000,
            channelCount: settingsRef.current.stereo ? 2 : 1,
          },
        });
        // Drop video tracks immediately — stream pure HD+ system/tab audio
        displayStream.getVideoTracks().forEach((vt) => vt.stop());
        const audioTracks = displayStream.getAudioTracks();
        if (audioTracks.length === 0) {
          throw new Error('No system or tab audio track shared. Check "Share tab audio" in browser prompt.');
        }
        const audioOnly = new MediaStream(audioTracks);
        localStreamRef.current = audioOnly;
        return ensureAudioGraph(audioOnly);
      }

      const rawStream = await navigator.mediaDevices.getUserMedia({
        audio: {
          deviceId: selectedInputId !== 'default' ? { exact: selectedInputId } : undefined,
          echoCancellation: settingsRef.current.echoCancellation,
          noiseSuppression: settingsRef.current.noiseSuppression,
          autoGainControl: settingsRef.current.autoGainControl,
          sampleRate: 48000,
          channelCount: settingsRef.current.stereo ? 2 : 1,
        },
      });
      localStreamRef.current = rawStream;
      await refreshDevices();
      return ensureAudioGraph(rawStream);
    },
    [ensureAudioGraph, refreshDevices, selectedInputId]
  );

  const startWebRtcStream = useCallback(async () => {
    setErrorMessage(null);
    if (!wsRef.current || wsRef.current.readyState !== WebSocket.OPEN) {
      setErrorMessage('Pair with a device room first before starting the live stream.');
      return;
    }

    try {
      cleanupMedia();
      const shouldSendAudio =
        directionRef.current === 'both' ||
        (directionRef.current === 'phone-to-pc' && roleRef.current === 'phone') ||
        (directionRef.current === 'pc-to-phone' && roleRef.current === 'pc');

      const pc = createConfiguredPeerConnection((candidate) => {
        safeSendSignal(wsRef.current, {
          type: 'ice-candidate',
          candidate,
          from: roleRef.current,
        });
      });
      pcRef.current = pc;

      if (shouldSendAudio) {
        const preferredSource: AudioInputSource =
          roleRef.current === 'pc' &&
          (directionRef.current === 'pc-to-phone' || directionRef.current === 'both') &&
          inputSource === 'system'
            ? 'system'
            : inputSource;
        const processedStream = await captureConfiguredAudioStream(preferredSource);
        for (const track of processedStream.getAudioTracks()) {
          pc.addTrack(track, processedStream);
        }
      } else {
        pc.addTransceiver('audio', { direction: 'recvonly' });
      }

      const offer = await pc.createOffer({
        offerToReceiveAudio: true,
      });

      const tunedSdp = tuneOpusSdp(offer.sdp || '', {
        maxBitrateKbps: settingsRef.current.bitrateKbps,
        stereo: settingsRef.current.stereo,
        ptimeMs: settingsRef.current.ptimeMs,
        inbandFec: true,
        dtx: false,
        cbr: settingsRef.current.bitrateKbps >= 384,
      });

      await pc.setLocalDescription({ type: 'offer', sdp: tunedSdp });
      safeSendSignal(wsRef.current, {
        type: 'offer',
        sdp: tunedSdp,
        from: roleRef.current,
      });
      setStatus('streaming');
    } catch (err) {
      setStatus('error');
      setErrorMessage(err instanceof Error ? err.message : 'Unable to start audio capture.');
    }
  }, [captureConfiguredAudioStream, cleanupMedia, createConfiguredPeerConnection, inputSource, safeSendSignal]);

  const startLoopbackTest = useCallback(async () => {
    setErrorMessage(null);
    try {
      cleanupMedia();
      const stream = await captureConfiguredAudioStream('tone');

      const pc1 = createConfiguredPeerConnection((candidate) => {
        pc2.addIceCandidate(candidate).catch(() => {});
      });
      const pc2 = new RTCPeerConnection({ bundlePolicy: 'max-bundle' });
      pc2.onicecandidate = (e) => {
        if (e.candidate) pc1.addIceCandidate(e.candidate).catch(() => {});
      };
      pc2.ontrack = (event) => {
        const remote = event.streams[0] || new MediaStream([event.track]);
        applyReceiverJitterTarget(pc2, settingsRef.current.jitterBufferMs);
        attachRemoteOutput(remote);
      };

      pcRef.current = pc1;
      loopbackPc2Ref.current = pc2;

      for (const track of stream.getAudioTracks()) {
        pc1.addTrack(track, stream);
      }

      const offer = await pc1.createOffer();
      const tunedSdp = tuneOpusSdp(offer.sdp || '', {
        maxBitrateKbps: settingsRef.current.bitrateKbps,
        stereo: settingsRef.current.stereo,
        ptimeMs: settingsRef.current.ptimeMs,
        inbandFec: true,
        dtx: false,
        cbr: true,
      });
      await pc1.setLocalDescription({ type: 'offer', sdp: tunedSdp });
      await pc2.setRemoteDescription({ type: 'offer', sdp: tunedSdp });
      const answer = await pc2.createAnswer();
      const tunedAnswer = tuneOpusSdp(answer.sdp || '', {
        maxBitrateKbps: settingsRef.current.bitrateKbps,
        stereo: settingsRef.current.stereo,
        ptimeMs: settingsRef.current.ptimeMs,
        inbandFec: true,
        dtx: false,
        cbr: true,
      });
      await pc2.setLocalDescription({ type: 'answer', sdp: tunedAnswer });
      await pc1.setRemoteDescription({ type: 'answer', sdp: tunedAnswer });

      setStatus('loopback');
    } catch (err) {
      setStatus('error');
      setErrorMessage(err instanceof Error ? err.message : 'Loopback WebRTC initialization failed.');
    }
  }, [applyReceiverJitterTarget, attachRemoteOutput, captureConfiguredAudioStream, cleanupMedia, createConfiguredPeerConnection]);

  const stopStream = useCallback(() => {
    cleanupMedia();
    setStatus(peers.length >= 2 ? 'paired' : wsRef.current ? 'waiting' : 'idle');
  }, [cleanupMedia, peers.length]);

  const connectToRoom = useCallback(
    async (explicitCode?: string, explicitRole?: DeviceRole) => {
      setErrorMessage(null);
      const targetRole = explicitRole || roleRef.current;
      let targetCode = normalizeRoomCode(explicitCode ?? roomCode);

      if (!isValidRoomCode(targetCode)) {
        try {
          const res = await fetch('/api/rooms', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ direction: directionRef.current }),
          });
          if (!res.ok) throw new Error('Could not create pairing room');
          const data = (await res.json()) as { roomCode: string };
          targetCode = data.roomCode;
          setRoomCode(targetCode);
        } catch (err) {
          setStatus('error');
          setErrorMessage(err instanceof Error ? err.message : 'Failed to initialize room');
          return null;
        }
      }

      if (wsRef.current) {
        wsRef.current.close();
        wsRef.current = null;
      }

      setStatus('connecting');
      const proto = window.location.protocol === 'https:' ? 'wss' : 'ws';
      const ws = new WebSocket(`${proto}://${window.location.host}/ws`);
      wsRef.current = ws;

      ws.onopen = () => {
        ws.send(
          JSON.stringify({
            type: 'join',
            roomCode: targetCode,
            role: targetRole,
            label: targetRole === 'pc' ? 'PC Audio Host' : 'Mobile Companion',
          } satisfies SignalMessage)
        );
      };

      ws.onmessage = async (event) => {
        if (typeof event.data !== 'string') return;
        const msg = parseSignalMessage(event.data);
        if (!msg) return;

        if (msg.type === 'joined') {
          setPeers(msg.peers);
          setDirection(msg.direction);
          setStatus(msg.peers.length >= 2 ? 'paired' : 'waiting');
        } else if (msg.type === 'peer-joined') {
          setPeers(msg.peers);
          setStatus(msg.peers.length >= 2 ? 'paired' : 'waiting');
        } else if (msg.type === 'peer-left') {
          setPeers(msg.peers);
          cleanupMedia();
          setStatus('waiting');
        } else if (msg.type === 'mode-change') {
          setDirection(msg.direction);
        } else if (msg.type === 'pong') {
          const rtt = Math.max(0, Date.now() - msg.ts);
          setTelemetry((prev) => ({ ...prev, rttMs: rtt }));
        } else if (msg.type === 'offer') {
          try {
            const pc = createConfiguredPeerConnection((candidate) => {
              safeSendSignal(ws, {
                type: 'ice-candidate',
                candidate,
                from: roleRef.current,
              });
            });
            pcRef.current = pc;
            await pc.setRemoteDescription({ type: 'offer', sdp: msg.sdp });

            const answerShouldSend =
              directionRef.current === 'both' ||
              (directionRef.current === 'phone-to-pc' && roleRef.current === 'phone') ||
              (directionRef.current === 'pc-to-phone' && roleRef.current === 'pc');

            if (answerShouldSend) {
              try {
                const localStream = await captureConfiguredAudioStream('mic');
                for (const track of localStream.getAudioTracks()) {
                  pc.addTrack(track, localStream);
                }
              } catch {
                // Continue receiving if sender microphone permission is unavailable
              }
            }

            const answer = await pc.createAnswer();
            const tunedAnswer = tuneOpusSdp(answer.sdp || '', {
              maxBitrateKbps: settingsRef.current.bitrateKbps,
              stereo: settingsRef.current.stereo,
              ptimeMs: settingsRef.current.ptimeMs,
              inbandFec: true,
              dtx: false,
              cbr: settingsRef.current.bitrateKbps >= 384,
            });
            await pc.setLocalDescription({ type: 'answer', sdp: tunedAnswer });
            safeSendSignal(ws, {
              type: 'answer',
              sdp: tunedAnswer,
              from: roleRef.current,
            });
          } catch (err) {
            setErrorMessage(err instanceof Error ? err.message : 'Failed to negotiate WebRTC offer');
          }
        } else if (msg.type === 'answer') {
          if (pcRef.current) {
            await pcRef.current.setRemoteDescription({ type: 'answer', sdp: msg.sdp });
          }
        } else if (msg.type === 'ice-candidate') {
          if (pcRef.current && msg.candidate) {
            await pcRef.current.addIceCandidate(msg.candidate as RTCIceCandidateInit).catch(() => {});
          }
        } else if (msg.type === 'error') {
          setErrorMessage(msg.message);
        }
      };

      ws.onerror = () => {
        setStatus('error');
        setErrorMessage('Signaling WebSocket connection failed.');
      };

      ws.onclose = () => {
        if (wsRef.current === ws) {
          wsRef.current = null;
        }
      };

      return targetCode;
    },
    [cleanupMedia, createConfiguredPeerConnection, roomCode, safeSendSignal]
  );

  const changeDirection = useCallback((next: StreamDirection) => {
    setDirection(next);
    // Automatic zero-config DSP: voice clarity for Mic, full HD+ stereo for Speaker, full-duplex AEC for Both
    setSettings((prev) => ({
      ...prev,
      echoCancellation: next === 'phone-to-pc' || next === 'both',
      noiseSuppression: next === 'phone-to-pc' || next === 'both',
      autoGainControl: next === 'phone-to-pc' || next === 'both',
      stereo: next === 'pc-to-phone' || next === 'both',
      bitrateKbps: next === 'pc-to-phone' ? 510 : next === 'both' ? 384 : 256,
      ptimeMs: 10,
      jitterBufferMs: 8,
    }));
    if (wsRef.current && wsRef.current.readyState === WebSocket.OPEN) {
      wsRef.current.send(JSON.stringify({ type: 'mode-change', direction: next } satisfies SignalMessage));
    }
  }, []);

  const updateSettings = useCallback(
    (patch: Partial<AudioSettings>) => {
      setSettings((prev) => {
        const next = { ...prev, ...patch };
        if (gainNodeRef.current) {
          gainNodeRef.current.gain.value = isMuted ? 0 : next.gainPercent / 100;
        }
        if (remoteAudioElRef.current) {
          remoteAudioElRef.current.volume = Math.max(0, Math.min(1, next.gainPercent / 100));
        }
        if (pcRef.current && patch.jitterBufferMs !== undefined) {
          applyReceiverJitterTarget(pcRef.current, next.jitterBufferMs);
        }
        if (loopbackPc2Ref.current && patch.jitterBufferMs !== undefined) {
          applyReceiverJitterTarget(loopbackPc2Ref.current, next.jitterBufferMs);
        }
        return next;
      });
    },
    [applyReceiverJitterTarget, isMuted]
  );

  const toggleMute = useCallback(() => {
    setIsMuted((prev) => {
      const next = !prev;
      if (gainNodeRef.current) {
        gainNodeRef.current.gain.value = next ? 0 : settingsRef.current.gainPercent / 100;
      }
      if (remoteAudioElRef.current) {
        const blockSpeaker =
          roleRef.current === 'phone' &&
          (directionRef.current === 'pc-to-phone' || directionRef.current === 'both') &&
          externalOutputStateRef.current === 'speaker-only';
        remoteAudioElRef.current.muted = blockSpeaker || next;
      }
      return next;
    });
  }, []);

  const applyOutputDevice = useCallback(async (deviceId: string) => {
    setSelectedOutputId(deviceId);
    if (remoteAudioElRef.current) {
      const sinkable = remoteAudioElRef.current as HTMLAudioElement & {
        setSinkId?: (id: string) => Promise<void>;
      };
      if (typeof sinkable.setSinkId === 'function') {
        await sinkable.setSinkId(deviceId).catch(() => {});
      }
    }
  }, []);

  // Poll WebRTC stats, signaling ping, and audio RMS dBFS every 400ms / 1000ms
  useEffect(() => {
    const pingTimer = window.setInterval(() => {
      if (wsRef.current && wsRef.current.readyState === WebSocket.OPEN) {
        wsRef.current.send(JSON.stringify({ type: 'ping', ts: Date.now() } satisfies SignalMessage));
      }
    }, 2000);

    const statsTimer = window.setInterval(async () => {
      let rmsDb = -60;
      let peakDb = -60;
      if (analyserRef.current) {
        const buf = new Float32Array(analyserRef.current.fftSize);
        analyserRef.current.getFloatTimeDomainData(buf);
        const level = computeRmsDb(buf);
        rmsDb = level.rmsDb;
        peakDb = level.peakDb;
      }

      const activePc = loopbackPc2Ref.current || pcRef.current;
      if (!activePc) {
        setTelemetry((prev) => ({ ...prev, rmsDb, peakDb }));
        return;
      }

      try {
        const stats = await activePc.getStats();
        let nextRtt: number | null = null;
        let nextJitter: number | null = null;
        let nextJbDelay: number | null = null;
        let nextLoss = 0;
        let totalBytes = 0;

        stats.forEach((report) => {
          if (report.type === 'candidate-pair' && report.state === 'succeeded') {
            if (typeof report.currentRoundTripTime === 'number') {
              nextRtt = Math.round(report.currentRoundTripTime * 1000);
            }
          }
          if (report.type === 'inbound-rtp' && report.kind === 'audio') {
            if (typeof report.jitter === 'number') {
              nextJitter = Number((report.jitter * 1000).toFixed(1));
            }
            if (
              typeof report.jitterBufferDelay === 'number' &&
              typeof report.jitterBufferEmittedCount === 'number' &&
              report.jitterBufferEmittedCount > 0
            ) {
              nextJbDelay = Number(
                ((report.jitterBufferDelay / report.jitterBufferEmittedCount) * 1000).toFixed(1)
              );
            }
            const lost = Number(report.packetsLost || 0);
            const recv = Number(report.packetsReceived || 0);
            if (lost + recv > 0) {
              nextLoss = Number(((lost / (lost + recv)) * 100).toFixed(2));
            }
            totalBytes += Number(report.bytesReceived || 0);
          }
          if (report.type === 'outbound-rtp' && report.kind === 'audio') {
            totalBytes += Number(report.bytesSent || 0);
          }
        });

        const now = Date.now();
        const dtSec = Math.max(0.1, (now - prevBytesRef.current.ts) / 1000);
        const deltaBytes = Math.max(0, totalBytes - prevBytesRef.current.bytes);
        const bitrateKbps = totalBytes > 0 ? Math.round((deltaBytes * 8) / 1000 / dtSec) : 0;
        prevBytesRef.current = { bytes: totalBytes, ts: now };

        setTelemetry((prev) => ({
          rttMs: nextRtt ?? prev.rttMs,
          jitterMs: nextJitter ?? prev.jitterMs,
          jitterBufferDelayMs: nextJbDelay ?? prev.jitterBufferDelayMs,
          bitrateKbps,
          packetLossPct: nextLoss,
          rmsDb,
          peakDb,
        }));
      } catch {
        setTelemetry((prev) => ({ ...prev, rmsDb, peakDb }));
      }
    }, 500);

    return () => {
      window.clearInterval(pingTimer);
      window.clearInterval(statsTimer);
    };
  }, []);

  return {
    role,
    setRole,
    direction,
    changeDirection,
    roomCode,
    setRoomCode,
    status,
    errorMessage,
    peers,
    isSender,
    isReceiver,
    inputSource,
    setInputSource,
    settings,
    updateSettings,
    inputDevices,
    outputDevices,
    selectedInputId,
    setSelectedInputId,
    selectedOutputId,
    applyOutputDevice,
    isMuted,
    toggleMute,
    externalOutput,
    telemetry,
    analyserRef,
    connectToRoom,
    disconnectRoom,
    startWebRtcStream,
    startLoopbackTest,
    stopStream,
  };
}

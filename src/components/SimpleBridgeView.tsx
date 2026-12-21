import {
  ArrowLeftRight,
  Check,
  Copy,
  Headphones,
  Laptop,
  Mic,
  MicOff,
  Play,
  QrCode,
  ShieldAlert,
  Smartphone,
  Square,
} from 'lucide-react';
import QRCode from 'qrcode';
import { useEffect, useMemo, useState } from 'react';
import type { ConnectionStatus, useAudioBridge } from '../hooks/useAudioBridge';
import { formatRoomCode, isValidRoomCode, normalizeRoomCode } from '../lib/roomProtocol';

interface SimpleBridgeViewProps {
  bridge: ReturnType<typeof useAudioBridge>;
}

const SIMPLE_STATUS: Record<ConnectionStatus, string> = {
  idle: 'Not connected',
  connecting: 'Connecting...',
  waiting: 'Waiting for your other device',
  paired: 'Devices connected — press Start Audio',
  streaming: 'Connected · Two-Way HD Audio',
  loopback: 'Sound test running',
  error: 'Could not connect — please try again',
};

export function SimpleBridgeView({ bridge }: SimpleBridgeViewProps) {
  const [qrDataUrl, setQrDataUrl] = useState('');
  const [copied, setCopied] = useState(false);
  const [codeInput, setCodeInput] = useState(bridge.roomCode);
  const [lanOrigin, setLanOrigin] = useState<string>('');

  useEffect(() => {
    setCodeInput(bridge.roomCode);
  }, [bridge.roomCode]);

  useEffect(() => {
    if (typeof window === 'undefined') return;
    const host = window.location.hostname;
    if (host === 'localhost' || host === '127.0.0.1') {
      fetch('/api/network-info')
        .then((res) => (res.ok ? res.json() : null))
        .then((info: { preferredOrigin?: string } | null) => {
          if (info?.preferredOrigin) {
            setLanOrigin(info.preferredOrigin);
          }
        })
        .catch(() => {});
    }
  }, []);

  const companionUrl = useMemo(() => {
    if (!isValidRoomCode(bridge.roomCode)) return '';
    const windowOrigin = typeof window !== 'undefined' ? window.location.origin : '';
    const base =
      bridge.role === 'pc' && lanOrigin
        ? lanOrigin
        : windowOrigin;
    const otherRole = bridge.role === 'pc' ? 'phone' : 'pc';
    return `${base}/?room=${bridge.roomCode}&role=${otherRole}`;
  }, [bridge.role, bridge.roomCode, lanOrigin]);

  useEffect(() => {
    if (!companionUrl) {
      setQrDataUrl('');
      return;
    }
    QRCode.toDataURL(companionUrl, {
      width: 200,
      margin: 1,
      color: { dark: '#0F172A', light: '#FFFFFF' },
    })
      .then(setQrDataUrl)
      .catch(() => setQrDataUrl(''));
  }, [companionUrl]);

  const isLive = bridge.status === 'streaming' || bridge.status === 'loopback';
  const isConnected = bridge.status === 'waiting' || bridge.status === 'paired' || isLive;
  const levelPct = Math.max(0, Math.min(100, ((bridge.telemetry.rmsDb + 60) / 60) * 100));

  const isPhone = bridge.role === 'phone';
  const isBlockedOnSpeaker = isPhone && bridge.externalOutput.state === 'speaker-only';

  const handlePairSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const cleaned = normalizeRoomCode(codeInput);
    await bridge.connectToRoom(cleaned || undefined, bridge.role);
  };

  const handleCopy = async () => {
    if (!companionUrl) return;
    try {
      await navigator.clipboard.writeText(companionUrl);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1800);
    } catch {
      // Ignore clipboard failure
    }
  };

  return (
    <div className="mx-auto max-w-4xl space-y-7">
      {/* Friendly Hero */}
      <section className="space-y-2 text-center">
        <h1 className="font-display text-3xl font-bold tracking-tight text-slate-900 sm:text-4xl [text-wrap:balance]">
          Mic + Speaker (Both) with your PC
        </h1>
        <p className="mx-auto max-w-2xl text-sm leading-relaxed text-slate-600">
          Use your phone&apos;s TWS, wired headset, AUX, or Bluetooth mic and speaker with your PC at the same time. PC sound only plays on external earphones or Bluetooth.
        </p>
      </section>

      {/* Single Active Mode Summary */}
      <section
        aria-label="Audio mode"
        className="flex items-center gap-4 rounded-2xl border border-indigo-200 bg-indigo-50/70 p-4 shadow-xs"
      >
        <div className="rounded-xl bg-indigo-600 p-2.5 text-white shrink-0">
          <ArrowLeftRight className="h-5 w-5" aria-hidden="true" />
        </div>
        <div>
          <div className="font-display text-sm font-semibold text-slate-900">
            Mic + Speaker (Both) · Active Mode
          </div>
          <p className="mt-0.5 text-xs leading-relaxed text-slate-600">
            Phone / TWS microphone streams to PC while PC audio plays through your connected AUX, wired headset, or Bluetooth / TWS simultaneously.
          </p>
        </div>
      </section>

      {/* Main 2-Card Simple Workspace */}
      <div className="grid grid-cols-1 gap-6 md:grid-cols-2 items-stretch">
        {/* Connect Card */}
        <section className="flex flex-col justify-between rounded-2xl border border-slate-200 bg-white p-6 space-y-5 shadow-xs">
          <div className="space-y-5">
            <div className="flex items-center justify-between gap-2">
              <h2 className="font-display text-lg font-semibold text-slate-900">1. Connect Devices</h2>
              <div
                className="inline-flex rounded-xl border border-slate-200 bg-[#F6F8FB] p-1"
                role="group"
                aria-label="This device"
              >
                <button
                  type="button"
                  onClick={() => bridge.setRole('pc')}
                  className={`inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-xs font-semibold transition-colors whitespace-nowrap ${
                    bridge.role === 'pc'
                      ? 'bg-white text-slate-900 shadow-xs'
                      : 'text-slate-500 hover:text-slate-800'
                  }`}
                >
                  <Laptop className="h-3.5 w-3.5" aria-hidden="true" />
                  PC
                </button>
                <button
                  type="button"
                  onClick={() => bridge.setRole('phone')}
                  className={`inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-xs font-semibold transition-colors whitespace-nowrap ${
                    bridge.role === 'phone'
                      ? 'bg-white text-slate-900 shadow-xs'
                      : 'text-slate-500 hover:text-slate-800'
                  }`}
                >
                  <Smartphone className="h-3.5 w-3.5" aria-hidden="true" />
                  Phone
                </button>
              </div>
            </div>

            <form onSubmit={handlePairSubmit} className="space-y-3">
              <label htmlFor="simple-code-input" className="block text-xs font-medium text-slate-600">
                {bridge.role === 'pc'
                  ? 'Generate a code or enter an existing 6-digit code'
                  : 'Enter the 6-digit code shown on your PC'}
              </label>
              <div className="flex gap-2">
                <input
                  id="simple-code-input"
                  type="text"
                  inputMode="numeric"
                  maxLength={7}
                  value={codeInput}
                  onChange={(e) => setCodeInput(normalizeRoomCode(e.target.value))}
                  placeholder="6-digit code"
                  className="w-full rounded-xl border border-slate-300 bg-[#F6F8FB] px-3.5 py-2.5 font-mono text-base tracking-widest text-slate-900 placeholder:text-slate-400 focus:border-sky-600 focus:bg-white focus:outline-none tabular-nums"
                />
                {!isConnected ? (
                  <button
                    type="submit"
                    className="rounded-xl bg-sky-600 px-4 py-2.5 text-sm font-semibold text-white hover:bg-sky-700 whitespace-nowrap shrink-0 shadow-xs"
                  >
                    {codeInput.length === 6 ? 'Connect' : 'Get Code'}
                  </button>
                ) : (
                  <button
                    type="button"
                    onClick={bridge.disconnectRoom}
                    className="rounded-xl border border-slate-300 bg-slate-100 px-4 py-2.5 text-sm font-semibold text-slate-700 hover:bg-slate-200 whitespace-nowrap shrink-0"
                  >
                    Disconnect
                  </button>
                )}
              </div>
            </form>

            {bridge.errorMessage && (
              <div
                role="alert"
                className="rounded-xl border border-rose-200 bg-rose-50 px-3.5 py-2.5 text-xs font-medium text-rose-700"
              >
                {bridge.errorMessage}
              </div>
            )}

            {isValidRoomCode(bridge.roomCode) && (
              <div className="flex items-center gap-4 border-t border-slate-200 pt-4">
                <div className="rounded-xl border border-slate-200 bg-white p-2 shadow-xs shrink-0">
                  {qrDataUrl ? (
                    <img
                      src={qrDataUrl}
                      alt={`Scan to connect room ${bridge.roomCode}`}
                      className="h-28 w-28 rounded"
                    />
                  ) : (
                    <div className="flex h-28 w-28 items-center justify-center text-slate-400">
                      <QrCode className="h-8 w-8" aria-hidden="true" />
                    </div>
                  )}
                </div>
                <div className="space-y-2.5">
                  <div>
                    <div className="text-xs font-medium text-slate-500">Your Pairing Code</div>
                    <div className="font-mono text-2xl font-bold tracking-wider text-slate-900 tabular-nums">
                      {formatRoomCode(bridge.roomCode)}
                    </div>
                  </div>
                  <button
                    type="button"
                    onClick={handleCopy}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-slate-300 bg-[#F6F8FB] px-3 py-1.5 text-xs font-semibold text-slate-700 hover:border-slate-400 hover:bg-slate-100"
                  >
                    {copied ? (
                      <>
                        <Check className="h-3.5 w-3.5 text-emerald-600" aria-hidden="true" />
                        Link Copied
                      </>
                    ) : (
                      <>
                        <Copy className="h-3.5 w-3.5" aria-hidden="true" />
                        Copy Phone Link
                      </>
                    )}
                  </button>
                </div>
              </div>
            )}
          </div>

          <div className="border-t border-slate-200 pt-3 text-xs text-slate-500">
            Status:{' '}
            <span className={isLive ? 'font-semibold text-emerald-600' : 'font-medium text-slate-800'}>
              {SIMPLE_STATUS[bridge.status]}
            </span>
          </div>
        </section>

        {/* Simple Audio Control Card */}
        <section className="flex flex-col justify-between rounded-2xl border border-slate-200 bg-white p-6 space-y-6 shadow-xs">
          <div className="space-y-5">
            <h2 className="font-display text-lg font-semibold text-slate-900">2. Audio Controls</h2>

            {/* Phone AUX / Bluetooth / TWS Speaker Protection Banner */}
            {isPhone && (
              <div
                data-testid="external-output-notice"
                className={`flex items-start gap-3 rounded-xl border px-3.5 py-3 text-xs leading-relaxed ${
                  isBlockedOnSpeaker
                    ? 'border-amber-300 bg-amber-50 text-amber-900'
                    : bridge.externalOutput.state === 'connected'
                      ? 'border-emerald-200 bg-emerald-50 text-emerald-900'
                      : 'border-slate-200 bg-[#F6F8FB] text-slate-700'
                }`}
              >
                {isBlockedOnSpeaker ? (
                  <ShieldAlert className="h-4 w-4 text-amber-600 mt-0.5 shrink-0" aria-hidden="true" />
                ) : (
                  <Headphones
                    className={`h-4 w-4 mt-0.5 shrink-0 ${
                      bridge.externalOutput.state === 'connected' ? 'text-emerald-600' : 'text-sky-600'
                    }`}
                    aria-hidden="true"
                  />
                )}
                <div>
                  {isBlockedOnSpeaker ? (
                    <>
                      <div className="font-semibold">Phone speaker muted</div>
                      <div className="mt-0.5 text-amber-800">
                        Your mic works normally, while PC audio waits for AUX, wired earphones, or Bluetooth / TWS.
                      </div>
                    </>
                  ) : bridge.externalOutput.state === 'connected' ? (
                    <>
                      <div className="font-semibold">External Output Ready</div>
                      <div className="mt-0.5 text-emerald-800">
                        {bridge.externalOutput.deviceLabel}
                      </div>
                    </>
                  ) : (
                    <>
                      <div className="font-semibold">AUX / Bluetooth / TWS Required</div>
                      <div className="mt-0.5 text-slate-600">
                        PC audio stays muted on built-in phone speakers and plays once headphones or TWS connect.
                      </div>
                    </>
                  )}
                </div>
              </div>
            )}

            {/* Clean Sound Activity Bar */}
            <div className="space-y-2">
              <div className="flex items-center justify-between text-xs text-slate-600">
                <span className="font-medium">Sound Level</span>
                <span className={isLive ? 'font-semibold text-emerald-600' : 'text-slate-500'}>
                  {isLive ? 'Active' : 'Idle'}
                </span>
              </div>
              <div className="h-3 w-full overflow-hidden rounded-full border border-slate-200 bg-[#F6F8FB]">
                <div
                  data-testid="simple-level-bar"
                  className="h-full bg-emerald-500 transition-[width] duration-100"
                  style={{ width: `${isLive ? Math.max(8, levelPct) : 0}%` }}
                />
              </div>
            </div>

            {/* Simple Volume Slider */}
            <div className="space-y-2">
              <div className="flex items-center justify-between text-xs">
                <label htmlFor="simple-volume" className="font-medium text-slate-700">
                  Volume
                </label>
                <span className="font-mono font-semibold tabular-nums text-slate-800">
                  {bridge.settings.gainPercent}%
                </span>
              </div>
              <input
                id="simple-volume"
                type="range"
                min={0}
                max={150}
                step={5}
                value={bridge.settings.gainPercent}
                onChange={(e) => bridge.updateSettings({ gainPercent: Number(e.target.value) })}
                className="studio-slider w-full"
              />
            </div>

            {bridge.outputDevices.length > 1 && (
              <div>
                <label htmlFor="simple-output" className="block text-xs font-medium text-slate-700 mb-1.5">
                  Play sound through
                </label>
                <select
                  id="simple-output"
                  value={bridge.selectedOutputId}
                  onChange={(e) => bridge.applyOutputDevice(e.target.value)}
                  className="w-full rounded-xl border border-slate-300 bg-[#F6F8FB] px-3 py-2 text-xs text-slate-800 focus:border-sky-600 focus:bg-white focus:outline-none"
                >
                  <option value="default">Default Speakers</option>
                  {bridge.outputDevices.map((dev) => (
                    <option key={dev.deviceId} value={dev.deviceId}>
                      {dev.label}
                    </option>
                  ))}
                </select>
              </div>
            )}
          </div>

          <div className="space-y-3">
            {!isLive ? (
              <div className="flex flex-col gap-2.5 sm:flex-row">
                <button
                  type="button"
                  onClick={bridge.startWebRtcStream}
                  disabled={bridge.peers.length < 2 && bridge.status !== 'paired'}
                  className="flex-1 inline-flex items-center justify-center gap-2 rounded-xl bg-emerald-600 px-5 py-3.5 text-sm font-bold text-white transition-colors hover:bg-emerald-700 disabled:cursor-not-allowed disabled:opacity-45 whitespace-nowrap shadow-xs"
                >
                  <Play className="h-4 w-4" aria-hidden="true" />
                  Start Audio
                </button>
                <button
                  type="button"
                  onClick={bridge.startLoopbackTest}
                  className="inline-flex items-center justify-center gap-2 rounded-xl border border-slate-300 bg-[#F6F8FB] px-4 py-3.5 text-sm font-semibold text-slate-800 hover:border-slate-400 hover:bg-slate-100 whitespace-nowrap"
                >
                  Test Sound
                </button>
              </div>
            ) : (
              <div className="flex gap-2.5">
                <button
                  type="button"
                  onClick={bridge.toggleMute}
                  className="inline-flex items-center justify-center gap-2 rounded-xl border border-slate-300 bg-[#F6F8FB] px-4 py-3.5 text-sm font-semibold text-slate-800 hover:bg-slate-100 whitespace-nowrap"
                >
                  {bridge.isMuted ? (
                    <>
                      <MicOff className="h-4 w-4 text-amber-600" aria-hidden="true" />
                      Unmute
                    </>
                  ) : (
                    <>
                      <Mic className="h-4 w-4 text-emerald-600" aria-hidden="true" />
                      Mute
                    </>
                  )}
                </button>
                <button
                  type="button"
                  onClick={bridge.stopStream}
                  className="flex-1 inline-flex items-center justify-center gap-2 rounded-xl bg-rose-600 px-5 py-3.5 text-sm font-bold text-white hover:bg-rose-700 whitespace-nowrap shadow-xs"
                >
                  <Square className="h-4 w-4" aria-hidden="true" />
                  Stop Audio
                </button>
              </div>
            )}
          </div>
        </section>
      </div>
    </div>
  );
}

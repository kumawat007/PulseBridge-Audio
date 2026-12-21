export type AudioCodecMode = 'opus-hd' | 'opus-voice' | 'pcm-raw';
export type PipelineChannel = 'webrtc-browser' | 'native-wifi5' | 'native-usb-adb';

export interface LatencyConfig {
  channel: PipelineChannel;
  frameSizeMs: 2.5 | 5 | 10 | 20;
  jitterBufferMs: number;
  exclusiveHardwareMode: boolean;
  sampleRateHz: 48000 | 96000;
  codec: AudioCodecMode;
}

export interface LatencyBreakdown {
  captureMs: number;
  encodeMs: number;
  transportMs: number;
  jitterBufferMs: number;
  decodeMs: number;
  renderMs: number;
  totalMs: number;
  bandwidthKbps: number;
  tierLabel: 'Ultra-Low Real-Time' | 'Low-Latency Live' | 'Standard Buffered';
}

export interface OpusSdpOptions {
  maxBitrateKbps: number;
  stereo: boolean;
  ptimeMs: number;
  inbandFec: boolean;
  dtx: boolean;
  cbr: boolean;
}

export function calculateLatencyBudget(config: LatencyConfig): LatencyBreakdown {
  let captureMs = 10;
  let renderMs = 10;
  let transportMs = 6;
  let encodeMs = 1.2;
  let decodeMs = 1.0;

  if (config.channel === 'native-usb-adb') {
    captureMs = config.exclusiveHardwareMode ? 2.1 : 6.5;
    renderMs = config.exclusiveHardwareMode ? 2.4 : 7.5;
    transportMs = 0.8;
  } else if (config.channel === 'native-wifi5') {
    captureMs = config.exclusiveHardwareMode ? 2.1 : 6.5;
    renderMs = config.exclusiveHardwareMode ? 2.4 : 7.5;
    transportMs = 3.2;
  } else {
    captureMs = 8.0;
    renderMs = 9.0;
    transportMs = 4.5;
  }

  if (config.codec === 'pcm-raw') {
    encodeMs = 0.2;
    decodeMs = 0.2;
  } else {
    encodeMs = config.frameSizeMs <= 5 ? 0.9 : 1.5;
    decodeMs = 0.8;
  }

  const jitterBufferMs = Math.max(0, Math.min(60, config.jitterBufferMs));
  const totalMs = Number(
    (
      captureMs +
      encodeMs +
      config.frameSizeMs +
      transportMs +
      jitterBufferMs +
      decodeMs +
      renderMs
    ).toFixed(1)
  );

  let bandwidthKbps = 256;
  if (config.codec === 'pcm-raw') {
    // Stereo 24-bit or 16-bit PCM estimate: 48kHz * 2ch * 16bit = 1536 kbps, 96kHz * 2ch * 24bit = 4608 kbps
    bandwidthKbps = config.sampleRateHz === 96000 ? 4608 : 1536;
  } else if (config.codec === 'opus-hd') {
    bandwidthKbps = config.sampleRateHz === 96000 ? 510 : 384;
  } else {
    bandwidthKbps = 96;
  }

  let tierLabel: LatencyBreakdown['tierLabel'] = 'Standard Buffered';
  if (totalMs <= 16) {
    tierLabel = 'Ultra-Low Real-Time';
  } else if (totalMs <= 38) {
    tierLabel = 'Low-Latency Live';
  }

  return {
    captureMs,
    encodeMs: Number((encodeMs + config.frameSizeMs).toFixed(1)),
    transportMs,
    jitterBufferMs,
    decodeMs,
    renderMs,
    totalMs,
    bandwidthKbps,
    tierLabel,
  };
}

export function tuneOpusSdp(sdp: string, options: OpusSdpOptions): string {
  const lines = sdp.split(/\r?\n/);
  let opusPayloadType: string | null = null;

  for (const line of lines) {
    const match = line.match(/^a=rtpmap:(\d+)\s+opus\/48000\/2/i);
    if (match) {
      opusPayloadType = match[1];
      break;
    }
  }

  if (!opusPayloadType) {
    return sdp;
  }

  const maxAverageBitrate = Math.max(32000, Math.min(510000, Math.round(options.maxBitrateKbps * 1000)));
  const fmtpParams = [
    `minptime=${Math.max(3, Math.min(20, Math.round(options.ptimeMs)))}`,
    `ptime=${Math.max(3, Math.min(20, Math.round(options.ptimeMs)))}`,
    `maxaveragebitrate=${maxAverageBitrate}`,
    `stereo=${options.stereo ? 1 : 0}`,
    `sprop-stereo=${options.stereo ? 1 : 0}`,
    `useinbandfec=${options.inbandFec ? 1 : 0}`,
    `usedtx=${options.dtx ? 1 : 0}`,
    `cbr=${options.cbr ? 1 : 0}`,
  ].join(';');

  let fmtpUpdated = false;
  let audioSectionEndIdx = lines.length;
  let inAudioSection = false;

  const updatedLines = lines.map((line, index) => {
    if (line.startsWith('m=audio')) {
      inAudioSection = true;
    } else if (inAudioSection && line.startsWith('m=')) {
      inAudioSection = false;
      audioSectionEndIdx = index;
    }

    const fmtpRegex = new RegExp(`^a=fmtp:${opusPayloadType}\\s+(.+)$`);
    const match = line.match(fmtpRegex);
    if (match) {
      fmtpUpdated = true;
      return `a=fmtp:${opusPayloadType} ${fmtpParams}`;
    }
    return line;
  });

  if (!fmtpUpdated) {
    updatedLines.splice(audioSectionEndIdx, 0, `a=fmtp:${opusPayloadType} ${fmtpParams}`);
  }

  return updatedLines.join('\r\n');
}

export function computeRmsDb(samples: Float32Array): { rmsDb: number; peakDb: number; normalized: number } {
  if (samples.length === 0) {
    return { rmsDb: -60, peakDb: -60, normalized: 0 };
  }

  let sumSq = 0;
  let peak = 0;

  for (let i = 0; i < samples.length; i++) {
    const abs = Math.abs(samples[i]);
    if (abs > peak) peak = abs;
    sumSq += samples[i] * samples[i];
  }

  const rms = Math.sqrt(sumSq / samples.length);
  const rawRmsDb = rms > 1e-6 ? 20 * Math.log10(rms) : -60;
  const rawPeakDb = peak > 1e-6 ? 20 * Math.log10(peak) : -60;

  const rmsDb = Math.max(-60, Math.min(0, Number(rawRmsDb.toFixed(1))));
  const peakDb = Math.max(-60, Math.min(0, Number(rawPeakDb.toFixed(1))));
  const normalized = Math.max(0, Math.min(1, (rmsDb + 60) / 60));

  return { rmsDb, peakDb, normalized };
}

export function encodePcm16Frame(floatSamples: Float32Array): ArrayBuffer {
  const buffer = new ArrayBuffer(floatSamples.length * 2);
  const view = new DataView(buffer);
  for (let i = 0; i < floatSamples.length; i++) {
    const clamped = Math.max(-1, Math.min(1, floatSamples[i]));
    view.setInt16(i * 2, clamped < 0 ? clamped * 0x8000 : clamped * 0x7fff, true);
  }
  return buffer;
}

export function decodePcm16Frame(buffer: ArrayBuffer): Float32Array {
  const view = new DataView(buffer);
  const length = Math.floor(buffer.byteLength / 2);
  const output = new Float32Array(length);
  for (let i = 0; i < length; i++) {
    const sample = view.getInt16(i * 2, true);
    output[i] = sample < 0 ? sample / 0x8000 : sample / 0x7fff;
  }
  return output;
}

export interface SimpleMediaDevice {
  kind: string;
  label: string;
}

export interface ExternalOutputCheck {
  state: 'connected' | 'speaker-only' | 'unknown';
  deviceLabel: string | null;
}

const EXTERNAL_AUDIO_PATTERN =
  /\b(headphone|headphones|headset|earphone|earphones|earbud|earbuds|bluetooth|a2dp|ble|tws|airpods|buds|aux|wired|usb|dac|line[\s-]?out|external|hands-free|hdmi)\b/i;

const BUILTIN_SPEAKER_PATTERN =
  /\b(speakerphone|built-in|internal|phone speaker|earpiece)\b/i;

export function detectExternalAudioOutput(devices: SimpleMediaDevice[]): ExternalOutputCheck {
  const outputs = devices.filter((d) => d.kind === 'audiooutput' || d.kind === 'audioinput');
  const labeled = outputs.filter((d) => d.label.trim().length > 0);

  if (labeled.length === 0) {
    return { state: 'unknown', deviceLabel: null };
  }

  const external = labeled.find(
    (d) => EXTERNAL_AUDIO_PATTERN.test(d.label) && !BUILTIN_SPEAKER_PATTERN.test(d.label)
  );
  if (external) {
    return { state: 'connected', deviceLabel: external.label };
  }

  return { state: 'speaker-only', deviceLabel: null };
}

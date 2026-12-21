import test from 'node:test';
import assert from 'node:assert/strict';
import {
  calculateLatencyBudget,
  computeRmsDb,
  decodePcm16Frame,
  detectExternalAudioOutput,
  encodePcm16Frame,
  tuneOpusSdp,
} from './audioEngineMath';
import {
  formatRoomCode,
  generateRoomCode,
  isValidRoomCode,
  normalizeRoomCode,
  parseSignalMessage,
} from './roomProtocol';

test('room code normalization, formatting, and validation', () => {
  assert.equal(normalizeRoomCode('482-915a'), '482915');
  assert.equal(formatRoomCode('482915'), '482 915');
  assert.equal(isValidRoomCode('482915'), true);
  assert.equal(isValidRoomCode('48291'), false);
  const generated = generateRoomCode(() => 0.5);
  assert.equal(generated.length, 6);
  assert.equal(isValidRoomCode(generated), true);
});

test('signal message parser rejects malformed inputs safely', () => {
  assert.equal(parseSignalMessage('not-json'), null);
  assert.equal(parseSignalMessage('{}'), null);
  const valid = parseSignalMessage(JSON.stringify({ type: 'ping', ts: 12345 }));
  assert.deepEqual(valid, { type: 'ping', ts: 12345 });
  const bothMode = parseSignalMessage(JSON.stringify({ type: 'mode-change', direction: 'both' }));
  assert.deepEqual(bothMode, { type: 'mode-change', direction: 'both' });
});

test('latency budget classifies USB ADB exclusive mode as Ultra-Low Real-Time', () => {
  const budget = calculateLatencyBudget({
    channel: 'native-usb-adb',
    frameSizeMs: 2.5,
    jitterBufferMs: 2,
    exclusiveHardwareMode: true,
    sampleRateHz: 48000,
    codec: 'opus-hd',
  });
  assert.equal(budget.tierLabel, 'Ultra-Low Real-Time');
  assert.ok(budget.totalMs < 16, `Expected < 16ms, got ${budget.totalMs}`);
  assert.equal(budget.bandwidthKbps, 384);
});

test('latency budget reflects uncompressed 96kHz PCM bandwidth', () => {
  const budget = calculateLatencyBudget({
    channel: 'native-wifi5',
    frameSizeMs: 5,
    jitterBufferMs: 8,
    exclusiveHardwareMode: true,
    sampleRateHz: 96000,
    codec: 'pcm-raw',
  });
  assert.equal(budget.bandwidthKbps, 4608);
});

test('tuneOpusSdp configures HD+ Opus bitrate, stereo, and ptime', () => {
  const sampleSdp = [
    'v=0',
    'm=audio 9 UDP/TLS/RTP/SAVPF 111',
    'a=rtpmap:111 opus/48000/2',
    'a=fmtp:111 minptime=10;useinbandfec=1',
  ].join('\r\n');

  const tuned = tuneOpusSdp(sampleSdp, {
    maxBitrateKbps: 510,
    stereo: true,
    ptimeMs: 5,
    inbandFec: true,
    dtx: false,
    cbr: true,
  });

  assert.match(tuned, /maxaveragebitrate=510000/);
  assert.match(tuned, /stereo=1/);
  assert.match(tuned, /ptime=5/);
  assert.match(tuned, /cbr=1/);
  assert.match(tuned, /usedtx=0/);
});

test('PCM16 frame roundtrip preserves waveform polarity and amplitude within 16-bit precision', () => {
  const source = new Float32Array([0, 0.5, -0.5, 1, -1]);
  const encoded = encodePcm16Frame(source);
  const decoded = decodePcm16Frame(encoded);
  assert.equal(decoded.length, source.length);
  for (let i = 0; i < source.length; i++) {
    assert.ok(Math.abs(decoded[i] - source[i]) < 0.001);
  }
});

test('computeRmsDb calculates silent and full-scale signal bounds accurately', () => {
  const silence = computeRmsDb(new Float32Array(256));
  assert.equal(silence.rmsDb, -60);
  assert.equal(silence.normalized, 0);

  const fullScale = computeRmsDb(new Float32Array([1, -1, 1, -1]));
  assert.equal(fullScale.rmsDb, 0);
  assert.equal(fullScale.peakDb, 0);
  assert.equal(fullScale.normalized, 1);
});

test('detectExternalAudioOutput gates built-in phone speaker and allows Bluetooth/AUX/TWS', () => {
  assert.deepEqual(
    detectExternalAudioOutput([{ kind: 'audiooutput', label: 'Speakerphone' }]),
    { state: 'speaker-only', deviceLabel: null }
  );
  assert.deepEqual(
    detectExternalAudioOutput([
      { kind: 'audiooutput', label: 'Speakerphone' },
      { kind: 'audiooutput', label: 'Galaxy Buds2 Pro (Bluetooth)' },
    ]),
    { state: 'connected', deviceLabel: 'Galaxy Buds2 Pro (Bluetooth)' }
  );
  assert.deepEqual(
    detectExternalAudioOutput([{ kind: 'audiooutput', label: 'Wired Headset AUX' }]),
    { state: 'connected', deviceLabel: 'Wired Headset AUX' }
  );
  assert.deepEqual(
    detectExternalAudioOutput([{ kind: 'audiooutput', label: '' }]),
    { state: 'unknown', deviceLabel: null }
  );
});

import express from 'express';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import JSZip from 'jszip';
import { WebSocketServer, WebSocket } from 'ws';
import {
  type DeviceRole,
  type PeerInfo,
  type SignalMessage,
  type StreamDirection,
  generateRoomCode,
  isValidRoomCode,
  normalizeRoomCode,
  parseSignalMessage,
} from './src/lib/roomProtocol.js';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

interface RoomPeer {
  socket: WebSocket;
  info: PeerInfo;
}

interface RoomState {
  code: string;
  createdAt: number;
  expiresAt: number;
  direction: StreamDirection;
  peers: Map<DeviceRole, RoomPeer>;
}

const ROOM_TTL_MS = 1000 * 60 * 60 * 4;
const rooms = new Map<string, RoomState>();

function getOrCreateRoom(code: string): RoomState {
  const existing = rooms.get(code);
  if (existing) {
    existing.expiresAt = Date.now() + ROOM_TTL_MS;
    return existing;
  }
  const created: RoomState = {
    code,
    createdAt: Date.now(),
    expiresAt: Date.now() + ROOM_TTL_MS,
    direction: 'both',
    peers: new Map(),
  };
  rooms.set(code, created);
  return created;
}

function serializePeers(room: RoomState): PeerInfo[] {
  return Array.from(room.peers.values()).map((p) => p.info);
}

function sendJson(ws: WebSocket, msg: SignalMessage) {
  if (ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(msg));
  }
}

function getLocalLanAddresses(): string[] {
  const interfaces = os.networkInterfaces();
  const wifiPreferred: string[] = [];
  const lanNormal: string[] = [];
  const virtualFallback: string[] = [];

  for (const [ifaceName, entries] of Object.entries(interfaces)) {
    if (!entries) continue;
    const lowerName = ifaceName.toLowerCase();
    const isVirtualIface =
      lowerName.includes('virtual') ||
      lowerName.includes('vbox') ||
      lowerName.includes('vmware') ||
      lowerName.includes('wsl') ||
      lowerName.includes('hyper-v') ||
      lowerName.includes('vethernet') ||
      lowerName.includes('docker') ||
      lowerName.includes('tailscale') ||
      lowerName.includes('zerotier');
    const isWifiIface =
      lowerName.includes('wi-fi') ||
      lowerName.includes('wifi') ||
      lowerName.includes('wlan');

    for (const entry of entries) {
      if (
        entry.family !== 'IPv4' ||
        entry.internal ||
        entry.address.startsWith('169.254.')
      ) {
        continue;
      }
      const isVirtualRange = entry.address.startsWith('192.168.56.');
      if (isVirtualIface || isVirtualRange) {
        virtualFallback.push(entry.address);
      } else if (isWifiIface) {
        wifiPreferred.push(entry.address);
      } else {
        lanNormal.push(entry.address);
      }
    }
  }
  return Array.from(new Set([...wifiPreferred, ...lanNormal, ...virtualFallback]));
}

async function startServer() {
  const app = express();
  app.use(express.json());

  app.get('/api/health', (_req, res) => {
    res.json({
      ok: true,
      activeRooms: rooms.size,
      timestamp: Date.now(),
    });
  });

  app.get('/api/network-info', (req, res) => {
    const protocol = req.headers['x-forwarded-proto'] || req.protocol || 'http';
    const host = req.headers['x-forwarded-host'] || req.get('host') || 'localhost:3000';
    const port = Number(process.env.PORT) || 3000;
    const lanIps = getLocalLanAddresses();
    const preferredOrigin = lanIps.length > 0 ? `${protocol}://${lanIps[0]}:${port}` : `${protocol}://${host}`;
    res.json({
      origin: `${protocol}://${host}`,
      preferredOrigin,
      lanIps,
      port,
    });
  });

  const windowsExePath = path.join(
    __dirname,
    'native',
    'pulsebridge-windows',
    'src-tauri',
    'target',
    'release',
    'bundle',
    'nsis',
    'PulseBridge_1.0.0_x64-setup.exe'
  );
  const releaseApkPath = path.join(
    __dirname,
    'native',
    'pulsebridge-android',
    'app',
    'build',
    'outputs',
    'apk',
    'release',
    'app-release.apk'
  );
  const debugApkPath = path.join(
    __dirname,
    'native',
    'pulsebridge-android',
    'app',
    'build',
    'outputs',
    'apk',
    'debug',
    'app-debug.apk'
  );
  const androidApkPath = fs.existsSync(releaseApkPath) ? releaseApkPath : debugApkPath;
  const bundleZipPath = path.join(__dirname, 'release', 'PulseBridge-EXE-APK-Bundle.zip');

  const statArtifact = (filePath: string, filename: string, downloadUrl: string) => {
    try {
      const st = fs.statSync(filePath);
      if (st.isFile()) {
        return { available: true, filename, sizeBytes: st.size, downloadUrl };
      }
    } catch {
      // Artifact not built yet
    }
    return { available: false, filename, sizeBytes: null, downloadUrl };
  };

  const buildSetupGuideText = (hasExe: boolean, hasApk: boolean) =>
    [
      'PulseBridge HD+ — Quick Setup Guide (.exe + .apk)',
      '===================================================',
      '',
      'Included Files in This Bundle:',
      hasExe ? '  1. PulseBridge-Windows-Setup.exe  (Windows 10/11 64-bit Installer)' : null,
      hasApk ? '  2. PulseBridge-Android.apk        (Android 8.1+ ARM64/ARMv7 App)' : null,
      '  3. SETUP-GUIDE.txt                (This guide)',
      '',
      '1. Windows PC Setup (Monitor Speakers Automatically Silenced)',
      '------------------------------------------------------------',
      '- Run PulseBridge-Windows-Setup.exe (automatically adds Windows Firewall rules).',
      '- Open "PulseBridge HD+".',
      '- Keep Mode = "PC -> Headphones" (keeps Bluetooth TWS in stereo HD A2DP mode).',
      '- Quality = "studio" (510 kbps stereo Opus, 10ms) or "low_latency" (384 kbps, 5ms).',
      '- Keep "Silence PC Monitor Speakers" CHECKED (auto-routes Windows via VB-Audio Virtual Cable',
      '  so your BenQ/monitor speakers go silent while streaming, and auto-restores them on Stop).',
      '- Leave Phone IP blank for auto-detection, confirm PC Wi-Fi IP is shown, and click Start.',
      '',
      '2. Android Setup (3.5mm AUX & Bluetooth / TWS)',
      '------------------------------------------------',
      '- Install PulseBridge-Android.apk on your phone.',
      '- Plug in your 3.5mm AUX / wired headset and/or connect your Bluetooth TWS.',
      '- Open PulseBridge -> Tap "Fix Background Run (Allow Unrestricted Battery)" if shown',
      '  so Infinix XOS / MIUI / Android keeps PC audio running cleanly in the background or screen off.',
      '  (Infinix XOS tip: also allow Auto-start in Phone Master -> Toolbox -> Auto-start Management.)',
      '- Select:',
      '    * Mode: "PC Audio (HD+)" (keeps phone mic off so TWS stays stereo HD, not mono call mode)',
      '    * PC Output Destination: Auto, 3.5mm AUX, BT / TWS, or Dual AUX+BT',
      '      (3.5mm AUX automatically uses universal 48kHz PCM16 & clears conflicting Shizuku locks.)',
      '    * Playback Engine: "HD+ AudioTrack (Shizuku/TWS)"',
      '    * Jitter Buffer: "30ms" (try "15ms" on strong 5GHz Wi-Fi)',
      '    * Lock Output -> Headphones / TWS: ON (forces PulseBridge onto BT TWS/AUX)',
      '    * Auto-Pause Phone Media: OFF (allows YouTube on Speaker + PC in TWS)',
      '',
      '3. PC & Phone Independent Volume Mixer + Shizuku Split Routing',
      '---------------------------------------------------------------',
      '- Use the "PC & Phone Volume Mixer" card inside PulseBridge Android:',
      '    * PC Audio Volume (0%-200% + Mute): Controls PC loudness in your headphones alone.',
      '    * Phone Apps Vol (0%-100% + Mute Apps via Shizuku): Uses Shizuku PlayerProxy to scale/mute',
      '      YouTube, Instagram, Chrome without lowering your PC audio.',
      '    * Windows PC Master Volume (0%-100%): Controls your Windows PC volume remotely over Wi-Fi.',
      '    * Phone System Media (Master) + Vol Buttons Control ("PC Audio" vs "Phone Media").',
      '- Separate PC + Phone Speaker Routing via Shizuku:',
      '    * Works on Bluetooth TWS (BT A2DP & Phone Speaker have separate Android HAL routes).',
      '    * IMPORTANT FOR 3.5mm AUX (Infinix / MediaTek): Wired 3.5mm jack & Phone Speaker share 1 HAL',
      '      path on MediaTek codecs, so OS cannot send YouTube only to Speaker + PC only to AUX together.',
      '      Use Bluetooth TWS for Speaker split, OR tap "Mute Apps" (0%) on AUX so only PC plays in AUX.',
      '- Make sure Shizuku is running, tap "Grant Shizuku Permission", and turn OFF Ziadzero0 SeparateAppSound.',
      '- On Infinix / MediaTek (XOS) BT TWS, tap "Apply & Check" -> "Beep Media Test"; turn ON',
      '  "Infinix / MTK Force Speaker (BT Only)" if YouTube still plays in TWS.',
      '',
      'Troubleshooting',
      '---------------',
      '- Cannot change PC vs Phone volume separately: Use "PC Audio Volume" & "Phone Apps Vol" sliders',
      '  inside PulseBridge Android, or switch "Vol Buttons Control" to "PC Audio".',
      '- App stops in background / screen off: Tap "Fix Background Run" inside PulseBridge Android',
      '  to set Battery = Unrestricted, and enable Auto-start in Infinix Phone Master.',
      '- 3.5mm AUX silent while BT TWS works: Select "3.5mm AUX", tap "Reset Locks", then Connect.',
      '- Make sure PC and phone are on the same Wi-Fi or mobile hotspot.',
      '- Avoid virtual adapter IPs such as VirtualBox 192.168.56.1.',
      '- Re-run PulseBridge-Windows-Setup.exe if Windows Firewall blocked UDP audio.',
    ]
      .filter((line): line is string => line !== null)
      .join('\r\n');

  const ensureAppsBundleZip = async (): Promise<string | null> => {
    const exeExists = fs.existsSync(windowsExePath);
    const apkExists = fs.existsSync(androidApkPath);
    if (!exeExists && !apkExists) {
      return null;
    }

    const exeMtime = exeExists ? fs.statSync(windowsExePath).mtimeMs : 0;
    const apkMtime = apkExists ? fs.statSync(androidApkPath).mtimeMs : 0;
    const latestSourceMtime = Math.max(exeMtime, apkMtime);

    if (fs.existsSync(bundleZipPath)) {
      const zipStat = fs.statSync(bundleZipPath);
      if (zipStat.mtimeMs >= latestSourceMtime && zipStat.size > 0) {
        return bundleZipPath;
      }
    }

    const zip = new JSZip();
    if (exeExists) {
      zip.file('PulseBridge-Windows-Setup.exe', fs.readFileSync(windowsExePath), {
        compression: 'STORE',
      });
    }
    if (apkExists) {
      zip.file('PulseBridge-Android.apk', fs.readFileSync(androidApkPath), {
        compression: 'STORE',
      });
    }
    zip.file('SETUP-GUIDE.txt', buildSetupGuideText(exeExists, apkExists), {
      compression: 'DEFLATE',
    });

    const buffer = await zip.generateAsync({ type: 'nodebuffer' });
    fs.mkdirSync(path.dirname(bundleZipPath), { recursive: true });
    fs.writeFileSync(bundleZipPath, buffer);
    return bundleZipPath;
  };

  const buildSourceKitZipBuffer = async (): Promise<Buffer> => {
    const zip = new JSZip();
    const addDir = (diskDir: string, zipBase: string) => {
      if (!fs.existsSync(diskDir)) return;
      for (const entry of fs.readdirSync(diskDir, { withFileTypes: true })) {
        const full = path.join(diskDir, entry.name);
        const rel = path.posix.join(zipBase, entry.name);
        if (entry.isDirectory()) {
          if (
            entry.name === 'target' ||
            entry.name === 'node_modules' ||
            entry.name === 'build' ||
            entry.name === '.cxx' ||
            entry.name === '.gradle'
          ) {
            continue;
          }
          addDir(full, rel);
        } else {
          zip.file(rel, fs.readFileSync(full));
        }
      }
    };

    addDir(path.join(__dirname, 'native'), 'native');
    const ciPath = path.join(__dirname, '.github', 'workflows', 'build-exe-and-apk.yml');
    if (fs.existsSync(ciPath)) {
      zip.file('.github/workflows/build-exe-and-apk.yml', fs.readFileSync(ciPath));
    }

    zip.file(
      'README.md',
      [
        '# PulseBridge — Windows (.exe) & Android (.apk)',
        '',
        '## 1-Click Cloud Build (No Local SDK Needed)',
        '1. Push this folder to a GitHub repository.',
        '2. Open the **Actions** tab and run **Build PulseBridge Windows EXE and Android APK**.',
        '3. Download the compiled `.exe` installer and `.apk` app from workflow Artifacts.',
        '',
        '## Local Build Commands',
        '- **Windows (.exe)**: `cd native/pulsebridge-windows && npm install && npx tauri icon src-tauri/icon-source.png && npx tauri build --bundles nsis`',
        '- **Android (.apk)**: Open `native/pulsebridge-android` in Android Studio and click **Build APK(s)** (or run `gradle assembleDebug`).',
      ].join('\n')
    );

    return zip.generateAsync({ type: 'nodebuffer' });
  };

  await ensureAppsBundleZip().catch(() => null);

  app.get('/api/native-artifacts', async (_req, res) => {
    await ensureAppsBundleZip().catch(() => null);
    res.json({
      windowsExe: statArtifact(windowsExePath, 'PulseBridge-Windows-Setup.exe', '/api/download/windows-exe'),
      androidApk: statArtifact(androidApkPath, 'PulseBridge-Android.apk', '/api/download/android-apk'),
      bundleZip: statArtifact(bundleZipPath, 'PulseBridge-EXE-APK-Bundle.zip', '/api/download/apps-zip'),
    });
  });

  app.get('/api/download/windows-exe', (_req, res) => {
    if (!fs.existsSync(windowsExePath)) {
      res.status(404).json({ error: 'Windows installer (.exe) has not been compiled yet.' });
      return;
    }
    res.download(windowsExePath, 'PulseBridge-Windows-Setup.exe');
  });

  app.get('/api/download/android-apk', (_req, res) => {
    if (!fs.existsSync(androidApkPath)) {
      res.status(404).json({ error: 'Android app (.apk) has not been compiled yet.' });
      return;
    }
    res.download(androidApkPath, 'PulseBridge-Android.apk');
  });

  app.get('/api/download/apps-zip', async (_req, res) => {
    try {
      const zipFile = await ensureAppsBundleZip();
      if (!zipFile) {
        res.status(404).json({ error: 'Compiled .exe and .apk installers were not found.' });
        return;
      }
      res.download(zipFile, 'PulseBridge-EXE-APK-Bundle.zip');
    } catch {
      res.status(500).json({ error: 'Unable to package .exe and .apk bundle.' });
    }
  });

  app.get('/api/source-kit.zip', async (_req, res) => {
    try {
      const buffer = await buildSourceKitZipBuffer();
      res.setHeader('Content-Type', 'application/zip');
      res.setHeader('Content-Disposition', 'attachment; filename="pulsebridge-source-kit.zip"');
      res.send(buffer);
    } catch {
      res.status(500).json({ error: 'Unable to package native source kit.' });
    }
  });

  app.get('/api/native-kit.zip', async (req, res) => {
    try {
      if (req.query.source !== '1') {
        const zipFile = await ensureAppsBundleZip();
        if (zipFile) {
          res.download(zipFile, 'PulseBridge-EXE-APK-Bundle.zip');
          return;
        }
      }
      const buffer = await buildSourceKitZipBuffer();
      res.setHeader('Content-Type', 'application/zip');
      res.setHeader('Content-Disposition', 'attachment; filename="pulsebridge-source-kit.zip"');
      res.send(buffer);
    } catch {
      res.status(500).json({ error: 'Unable to package native kit.' });
    }
  });

  app.post('/api/rooms', (req, res) => {
    const requestedCode =
      typeof req.body?.roomCode === 'string' ? normalizeRoomCode(req.body.roomCode) : '';
    const requestedDirection = req.body?.direction;

    let code = requestedCode && isValidRoomCode(requestedCode) ? requestedCode : generateRoomCode();
    let attempts = 0;
    while (rooms.has(code) && !requestedCode && attempts < 10) {
      code = generateRoomCode();
      attempts++;
    }

    const room = getOrCreateRoom(code);
    if (
      requestedDirection === 'phone-to-pc' ||
      requestedDirection === 'pc-to-phone' ||
      requestedDirection === 'both'
    ) {
      room.direction = requestedDirection;
    }
    res.status(201).json({
      roomCode: room.code,
      createdAt: room.createdAt,
      expiresAt: room.expiresAt,
      direction: room.direction,
      peers: serializePeers(room),
    });
  });

  app.get('/api/rooms/:code', (req, res) => {
    const code = normalizeRoomCode(req.params.code);
    if (!isValidRoomCode(code)) {
      res.status(400).json({ error: 'Invalid 6-digit room code.' });
      return;
    }
    const room = rooms.get(code);
    if (!room) {
      res.status(404).json({ error: 'Room not found.' });
      return;
    }
    res.json({
      roomCode: room.code,
      createdAt: room.createdAt,
      expiresAt: room.expiresAt,
      direction: room.direction,
      peers: serializePeers(room),
    });
  });

  const server = http.createServer(app);
  const wss = new WebSocketServer({ server, path: '/ws' });

  const clientMeta = new WeakMap<WebSocket, { roomCode: string; role: DeviceRole }>();

  wss.on('connection', (ws) => {
    ws.on('message', (data, isBinary) => {
      if (isBinary) {
        // Ultra-low-latency direct binary PCM relay fallback when P2P WebRTC is firewalled
        const meta = clientMeta.get(ws);
        if (!meta) return;
        const room = rooms.get(meta.roomCode);
        if (!room) return;
        const targetRole: DeviceRole = meta.role === 'pc' ? 'phone' : 'pc';
        const target = room.peers.get(targetRole);
        if (target && target.socket.readyState === WebSocket.OPEN) {
          target.socket.send(data, { binary: true });
        }
        return;
      }

      const raw = data.toString();
      const msg = parseSignalMessage(raw);
      if (!msg) {
        sendJson(ws, { type: 'error', message: 'Malformed signaling message.' });
        return;
      }

      if (msg.type === 'ping') {
        sendJson(ws, { type: 'pong', ts: msg.ts, serverTs: Date.now() });
        return;
      }

      if (msg.type === 'join') {
        const code = normalizeRoomCode(msg.roomCode);
        if (!isValidRoomCode(code)) {
          sendJson(ws, { type: 'error', message: 'Room code must be 6 digits.' });
          return;
        }
        const role: DeviceRole = msg.role === 'phone' ? 'phone' : 'pc';
        const room = getOrCreateRoom(code);

        // Replace stale connection for same role idempotently
        const previous = room.peers.get(role);
        if (previous && previous.socket !== ws && previous.socket.readyState === WebSocket.OPEN) {
          previous.socket.close(4000, 'Replaced by newer session');
        }

        const peerInfo: PeerInfo = {
          role,
          label: msg.label?.trim() || (role === 'pc' ? 'PC Workstation' : 'Mobile Device'),
          joinedAt: Date.now(),
        };

        room.peers.set(role, { socket: ws, info: peerInfo });
        clientMeta.set(ws, { roomCode: code, role });

        const peers = serializePeers(room);
        sendJson(ws, {
          type: 'joined',
          roomCode: code,
          role,
          peers,
          direction: room.direction,
        });

        const otherRole: DeviceRole = role === 'pc' ? 'phone' : 'pc';
        const other = room.peers.get(otherRole);
        if (other) {
          sendJson(other.socket, {
            type: 'peer-joined',
            peer: peerInfo,
            peers,
          });
        }
        return;
      }

      const meta = clientMeta.get(ws);
      if (!meta) {
        sendJson(ws, { type: 'error', message: 'Join a pairing room before sending signals.' });
        return;
      }

      const room = rooms.get(meta.roomCode);
      if (!room) {
        sendJson(ws, { type: 'error', message: 'Room expired or closed.' });
        return;
      }

      if (msg.type === 'mode-change') {
        room.direction = msg.direction;
        for (const peer of room.peers.values()) {
          sendJson(peer.socket, { type: 'mode-change', direction: room.direction });
        }
        return;
      }

      // Forward WebRTC SDP offers, answers, ICE candidates, and stream telemetry to the paired peer
      const targetRole: DeviceRole = meta.role === 'pc' ? 'phone' : 'pc';
      const target = room.peers.get(targetRole);
      if (target) {
        sendJson(target.socket, msg);
      }
    });

    ws.on('close', () => {
      const meta = clientMeta.get(ws);
      if (!meta) return;
      const room = rooms.get(meta.roomCode);
      if (!room) return;

      const current = room.peers.get(meta.role);
      if (current && current.socket === ws) {
        room.peers.delete(meta.role);
        const peers = serializePeers(room);
        const otherRole: DeviceRole = meta.role === 'pc' ? 'phone' : 'pc';
        const other = room.peers.get(otherRole);
        if (other) {
          sendJson(other.socket, {
            type: 'peer-left',
            role: meta.role,
            peers,
          });
        }
      }
    });
  });

  // Periodic expired room cleanup
  setInterval(() => {
    const now = Date.now();
    for (const [code, room] of rooms.entries()) {
      if (room.peers.size === 0 && room.expiresAt < now) {
        rooms.delete(code);
      }
    }
  }, 60_000).unref();

  if (process.env.NODE_ENV !== 'production') {
    const { createServer: createViteServer } = await import('vite');
    const vite = await createViteServer({
      server: { middlewareMode: true },
      appType: 'spa',
    });
    app.use(vite.middlewares);
  } else {
    const distDir = path.resolve(__dirname, 'dist');
    app.use(express.static(distDir));
    app.get('*', (_req, res) => {
      res.sendFile(path.join(distDir, 'index.html'));
    });
  }

  const port = Number(process.env.PORT) || 3000;
  server.listen(port, '0.0.0.0', () => {
    console.log(`PulseBridge Audio server listening on http://0.0.0.0:${port}`);
  });
}

startServer().catch((err) => {
  console.error('Failed to start PulseBridge server:', err);
  process.exit(1);
});

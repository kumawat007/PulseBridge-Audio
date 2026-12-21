import { CheckCircle2, Download, FolderArchive, Laptop, Smartphone } from 'lucide-react';
import { useEffect, useState } from 'react';

interface ArtifactInfo {
  available: boolean;
  filename: string;
  sizeBytes: number | null;
  downloadUrl: string;
}

interface NativeArtifactsResponse {
  windowsExe: ArtifactInfo;
  androidApk: ArtifactInfo;
  bundleZip?: ArtifactInfo;
}

function formatMb(sizeBytes: number | null): string {
  if (!sizeBytes) return '';
  return ` · ${(sizeBytes / (1024 * 1024)).toFixed(2)} MB`;
}

export function SimpleDownloadsView() {
  const [artifacts, setArtifacts] = useState<NativeArtifactsResponse | null>(null);

  useEffect(() => {
    fetch('/api/native-artifacts')
      .then((res) => (res.ok ? res.json() : null))
      .then((data: NativeArtifactsResponse | null) => {
        if (data) setArtifacts(data);
      })
      .catch(() => {});
  }, []);

  const hasExe = Boolean(artifacts?.windowsExe.available);
  const hasApk = Boolean(artifacts?.androidApk.available);
  const hasBundleZip = Boolean(artifacts?.bundleZip?.available);

  return (
    <div className="mx-auto max-w-4xl space-y-8">
      <section className="flex flex-col gap-4 border-b border-slate-200 pb-6 sm:flex-row sm:items-end sm:justify-between">
        <div className="space-y-2 max-w-2xl">
          <h1 className="font-display text-3xl font-bold tracking-tight text-slate-900 [text-wrap:balance]">
            Windows (.exe) &amp; Android (.apk) Apps
          </h1>
          <p className="text-sm leading-relaxed text-slate-600">
            {hasExe || hasApk ? (
              <>
                Compiled installers are ready to download individually below, or grab the bundle (<span className="font-mono font-semibold text-slate-800">.zip</span>) containing only the Windows <span className="font-mono font-semibold text-slate-800">.exe</span>, Android <span className="font-mono font-semibold text-slate-800">.apk</span>, and setup <span className="font-mono font-semibold text-slate-800">.txt</span> guide.
              </>
            ) : (
              <>
                Download the complete native source package with the 1-click GitHub Cloud Builder so GitHub compiles your installable Windows <span className="font-mono font-semibold text-slate-800">.exe</span> and Android <span className="font-mono font-semibold text-slate-800">.apk</span> directly for you.
              </>
            )}
          </p>
        </div>

        <a
          href={hasBundleZip ? artifacts!.bundleZip!.downloadUrl : hasExe || hasApk ? '/api/download/apps-zip' : '/api/source-kit.zip'}
          download={hasBundleZip ? artifacts!.bundleZip!.filename : hasExe || hasApk ? 'PulseBridge-EXE-APK-Bundle.zip' : 'pulsebridge-source-kit.zip'}
          className="inline-flex items-center justify-center gap-2 rounded-xl border border-slate-300 bg-white px-4 py-2.5 text-xs font-semibold text-slate-700 transition-colors hover:bg-slate-50 whitespace-nowrap shrink-0 shadow-xs"
        >
          <FolderArchive className="h-4 w-4 text-slate-600" aria-hidden="true" />
          {hasBundleZip || hasExe || hasApk
            ? `All-in-One Bundle (.zip${formatMb(artifacts?.bundleZip?.sizeBytes ?? null)})`
            : 'Source Kit (.zip)'}
        </a>
      </section>

      <div className="grid grid-cols-1 gap-6 md:grid-cols-2">
        <article className="flex flex-col justify-between rounded-2xl border border-slate-200 bg-white p-6 space-y-5 shadow-xs">
          <div className="space-y-4">
            <div className="flex items-center gap-3">
              <div className="rounded-xl bg-sky-50 p-2 text-sky-600">
                <Laptop className="h-5 w-5" aria-hidden="true" />
              </div>
              <div>
                <h2 className="font-display text-lg font-semibold text-slate-900">Windows App (.exe)</h2>
                <p className="text-xs text-slate-500">NSIS Installer (Windows 10 / 11 x64)</p>
              </div>
            </div>
            <ul className="space-y-2.5 text-sm text-slate-700">
              <li className="flex items-start gap-2">
                <CheckCircle2 className="h-4 w-4 text-emerald-600 mt-0.5 shrink-0" aria-hidden="true" />
                <span>HD+ Studio Opus (up to 510 kbps stereo) WASAPI loopback with selectable PC audio source.</span>
              </li>
              <li className="flex items-start gap-2">
                <CheckCircle2 className="h-4 w-4 text-emerald-600 mt-0.5 shrink-0" aria-hidden="true" />
                <span>Auto-detects your phone on Wi-Fi/hotspot and adds Windows Firewall rules automatically.</span>
              </li>
              <li className="flex items-start gap-2">
                <CheckCircle2 className="h-4 w-4 text-emerald-600 mt-0.5 shrink-0" aria-hidden="true" />
                <span>Supports PC → Headphones (HD+), Two-Way Mic + Speaker, and Phone Mic → PC modes.</span>
              </li>
            </ul>
          </div>

          {hasExe ? (
            <a
              href={artifacts!.windowsExe.downloadUrl}
              download={artifacts!.windowsExe.filename}
              className="inline-flex w-full items-center justify-center gap-2 rounded-xl bg-sky-600 px-5 py-3 text-sm font-semibold text-white transition-colors hover:bg-sky-700 shadow-xs"
            >
              <Download className="h-4 w-4" aria-hidden="true" />
              Download Windows Setup (.exe{formatMb(artifacts!.windowsExe.sizeBytes)})
            </a>
          ) : (
            <div className="rounded-xl border border-slate-200 bg-[#F6F8FB] p-3 font-mono text-xs text-slate-700 overflow-x-auto">
              cd native/pulsebridge-windows &amp;&amp; npm install &amp;&amp; npx tauri icon src-tauri/icon-source.png &amp;&amp; npx tauri build --bundles nsis
            </div>
          )}
        </article>

        <article className="flex flex-col justify-between rounded-2xl border border-slate-200 bg-white p-6 space-y-5 shadow-xs">
          <div className="space-y-4">
            <div className="flex items-center gap-3">
              <div className="rounded-xl bg-emerald-50 p-2 text-emerald-600">
                <Smartphone className="h-5 w-5" aria-hidden="true" />
              </div>
              <div>
                <h2 className="font-display text-lg font-semibold text-slate-900">Android App (.apk)</h2>
                <p className="text-xs text-slate-500">ARM64 &amp; ARMv7 · Android 8.1+ (API 27+)</p>
              </div>
            </div>
            <ul className="space-y-2.5 text-sm text-slate-700">
              <li className="flex items-start gap-2">
                <CheckCircle2 className="h-4 w-4 text-emerald-600 mt-0.5 shrink-0" aria-hidden="true" />
                <span>HD+ AudioTrack engine (100% compatible with Shizuku Separate App Sound &amp; Bluetooth A2DP) plus C++ Oboe Low-Latency mode.</span>
              </li>
              <li className="flex items-start gap-2">
                <CheckCircle2 className="h-4 w-4 text-emerald-600 mt-0.5 shrink-0" aria-hidden="true" />
                <span>PC Audio (HD+) mode preserves full stereo Bluetooth TWS without switching to mono call mic mode.</span>
              </li>
              <li className="flex items-start gap-2">
                <CheckCircle2 className="h-4 w-4 text-emerald-600 mt-0.5 shrink-0" aria-hidden="true" />
                <span>Selectable 15ms / 30ms / 50ms jitter buffer, packet counters, and headset-only speaker guard.</span>
              </li>
            </ul>
          </div>

          {hasApk ? (
            <a
              href={artifacts!.androidApk.downloadUrl}
              download={artifacts!.androidApk.filename}
              className="inline-flex w-full items-center justify-center gap-2 rounded-xl bg-emerald-600 px-5 py-3 text-sm font-semibold text-white transition-colors hover:bg-emerald-700 shadow-xs"
            >
              <Download className="h-4 w-4" aria-hidden="true" />
              Download Android App (.apk{formatMb(artifacts!.androidApk.sizeBytes)})
            </a>
          ) : (
            <div className="rounded-xl border border-slate-200 bg-[#F6F8FB] p-3 font-mono text-xs text-slate-700 overflow-x-auto">
              Open native/pulsebridge-android in Android Studio → Build APK
            </div>
          )}
        </article>
      </div>

      <section className="rounded-2xl border border-slate-200 bg-white p-6 space-y-3 shadow-xs">
        <h2 className="font-display text-base font-semibold text-slate-900">
          Build Installable .exe &amp; .apk in 3 Clicks (GitHub Cloud Builder)
        </h2>
        <ol className="space-y-1.5 text-sm text-slate-700">
          <li>
            1. Download the{' '}
            <a
              href="/api/source-kit.zip"
              download="pulsebridge-source-kit.zip"
              className="font-semibold text-sky-700 underline decoration-sky-300 underline-offset-2 hover:text-sky-800"
            >
              Developer Source Kit (.zip)
            </a>{' '}
            and extract the folder.
          </li>
          <li>2. Upload the extracted files to a GitHub repository (including the <span className="font-mono text-slate-900">.github/workflows/build-exe-and-apk.yml</span> folder).</li>
          <li>3. Open the <strong>Actions</strong> tab on GitHub and click <strong>Run workflow</strong> — download your compiled Windows <span className="font-mono font-semibold text-slate-900">.exe</span> installer and Android <span className="font-mono font-semibold text-slate-900">.apk</span> directly from Artifacts.</li>
        </ol>
      </section>
    </div>
  );
}

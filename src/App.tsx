import { useEffect, useState } from 'react';
import { PWAInstallButton } from './components/PWAInstallButton';
import { SimpleBridgeView } from './components/SimpleBridgeView';
import { SimpleDownloadsView } from './components/SimpleDownloadsView';
import { useAudioBridge } from './hooks/useAudioBridge';
import type { DeviceRole } from './lib/roomProtocol';

type ActiveTab = 'audio' | 'apps';

function readInitialUrlParams(): { role: DeviceRole; room: string; tab: ActiveTab } {
  if (typeof window === 'undefined') {
    return { role: 'pc', room: '', tab: 'audio' };
  }
  const params = new URLSearchParams(window.location.search);
  const role: DeviceRole = params.get('role') === 'phone' ? 'phone' : 'pc';
  const room = params.get('room') || '';
  const tab: ActiveTab = params.get('tab') === 'apps' ? 'apps' : 'audio';
  return { role, room, tab };
}

export default function App() {
  const initial = readInitialUrlParams();
  const [activeTab, setActiveTab] = useState<ActiveTab>(initial.tab);
  const bridge = useAudioBridge(initial.role, initial.room);

  const selectTab = (next: ActiveTab) => {
    setActiveTab(next);
    if (typeof window !== 'undefined') {
      const url = new URL(window.location.href);
      if (next === 'apps') {
        url.searchParams.set('tab', 'apps');
      } else {
        url.searchParams.delete('tab');
      }
      window.history.replaceState({}, '', url.toString());
    }
  };

  useEffect(() => {
    if (initial.room && /^\d{6}$/.test(initial.room)) {
      bridge.connectToRoom(initial.room, initial.role);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  return (
    <div className="min-h-screen bg-[#F6F8FB] text-slate-900 flex flex-col">
      {/* Clean 3-Zone Soft Light Header */}
      <header className="sticky top-0 z-30 border-b border-slate-200/90 bg-white/95 backdrop-blur-md">
        <div className="mx-auto flex max-w-5xl items-center justify-between gap-6 px-4 py-3.5 sm:px-6">
          <a
            href="/"
            onClick={(e) => {
              e.preventDefault();
              selectTab('audio');
            }}
            className="font-display text-lg font-bold tracking-tight text-slate-900 whitespace-nowrap shrink-0"
          >
            PulseBridge
          </a>

          <nav aria-label="Main navigation" className="flex items-center gap-6 text-sm font-medium">
            <button
              type="button"
              onClick={() => selectTab('audio')}
              className={`border-b-2 py-1 transition-colors whitespace-nowrap shrink-0 ${
                activeTab === 'audio'
                  ? 'border-sky-600 text-slate-900 font-semibold'
                  : 'border-transparent text-slate-500 hover:text-slate-800'
              }`}
            >
              Stream Audio
            </button>
            <button
              type="button"
              onClick={() => selectTab('apps')}
              className={`border-b-2 py-1 transition-colors whitespace-nowrap shrink-0 ${
                activeTab === 'apps'
                  ? 'border-sky-600 text-slate-900 font-semibold'
                  : 'border-transparent text-slate-500 hover:text-slate-800'
              }`}
            >
              EXE &amp; APK
            </button>
          </nav>

          <div className="flex items-center gap-3 shrink-0">
            <PWAInstallButton />
            <button
              type="button"
              onClick={() => selectTab('apps')}
              className="hidden sm:inline-flex rounded-xl bg-slate-900 px-4 py-2 text-xs font-semibold text-white transition-colors hover:bg-slate-800 whitespace-nowrap shrink-0 shadow-xs"
            >
              Get EXE &amp; APK
            </button>
          </div>
        </div>
      </header>

      <main className="mx-auto w-full max-w-5xl flex-1 px-4 py-8 sm:px-6">
        {activeTab === 'audio' ? <SimpleBridgeView bridge={bridge} /> : <SimpleDownloadsView />}
      </main>

      <footer className="border-t border-slate-200/90 bg-white/60 py-5 text-center text-xs text-slate-500">
        PulseBridge Audio · Real-Time PC &amp; Phone Sound Bridge
      </footer>
    </div>
  );
}

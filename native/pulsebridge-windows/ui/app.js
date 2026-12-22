(() => {
  'use strict';

  const invoke = window.__TAURI__?.core?.invoke;
  const VALID_QUALITIES = new Set(['studio', 'lossless', 'low_latency', 'stable']);
  const mode = 'speaker';

  let active = false;
  let muted = false;
  let currentPcIp = '';
  let localUiError = '';

  const el = {
    status: document.getElementById('status'),
    pcIpPill: document.getElementById('pc-ip-pill'),
    copyIpBtn: document.getElementById('copy-ip-btn'),
    quality: document.getElementById('quality'),
    playbackDev: document.getElementById('playback-dev'),
    refreshDevBtn: document.getElementById('refresh-dev-btn'),
    silencePc: document.getElementById('silence-pc'),
    silenceSub: document.getElementById('silence-sub'),
    autoStart: document.getElementById('auto-start'),
    routePill: document.getElementById('route-pill'),
    phoneIp: document.getElementById('phone-ip'),
    errBox: document.getElementById('err-box'),
    peerState: document.getElementById('peer-state'),
    level: document.getElementById('level'),
    txStats: document.getElementById('tx-stats'),
    lockStats: document.getElementById('lock-stats'),
    vol: document.getElementById('vol'),
    volPct: document.getElementById('vol-pct'),
    muteBtn: document.getElementById('mute-btn'),
    winVol: document.getElementById('win-vol'),
    winVolPct: document.getElementById('win-vol-pct'),
    goBtn: document.getElementById('go-btn')
  };

  function showError(msg) {
    if (msg) {
      el.errBox.textContent = msg;
      el.errBox.classList.remove('hidden');
    } else {
      el.errBox.textContent = '';
      el.errBox.classList.add('hidden');
    }
  }

  function resetStatusText() {
    el.status.textContent = 'Pure PC Audio → Phone Bluetooth TWS (No Shizuku · No Dev Mode)';
  }

  function setRunningUi(isRunning) {
    active = isRunning;
    if (isRunning) {
      el.goBtn.textContent = 'Stop Audio';
      el.goBtn.classList.add('stop');
    } else {
      el.goBtn.textContent = 'Start Audio';
      el.goBtn.classList.remove('stop');
    }
  }

  function savePrefs() {
    try {
      const q = VALID_QUALITIES.has(el.quality.value) ? el.quality.value : 'studio';
      localStorage.setItem('pb_quality', q);
      localStorage.setItem('pb_silence_pc', el.silencePc.checked ? '1' : '0');
      localStorage.setItem('pb_auto_start', el.autoStart.checked ? '1' : '0');
      localStorage.setItem('pb_phone_ip', el.phoneIp.value || '');
      localStorage.setItem('pb_bridge_vol', el.vol.value || '100');
    } catch {}
  }

  function restorePrefs() {
    try {
      const savedQuality = localStorage.getItem('pb_quality');
      if (savedQuality && VALID_QUALITIES.has(savedQuality)) {
        el.quality.value = savedQuality;
      }
      const savedSilence = localStorage.getItem('pb_silence_pc');
      if (savedSilence !== null) {
        el.silencePc.checked = savedSilence === '1';
      }
      const savedAuto = localStorage.getItem('pb_auto_start');
      if (savedAuto !== null) {
        el.autoStart.checked = savedAuto === '1';
      }
      const savedIp = localStorage.getItem('pb_phone_ip');
      if (savedIp) {
        el.phoneIp.value = savedIp;
      }
      const savedVol = localStorage.getItem('pb_bridge_vol');
      if (savedVol !== null && savedVol !== '' && !Number.isNaN(Number(savedVol))) {
        const clamped = Math.max(0, Math.min(200, Math.round(Number(savedVol))));
        el.vol.value = String(clamped);
        el.volPct.textContent = `${clamped}%`;
        if (invoke) {
          invoke('set_volume', { volume: clamped }).catch(() => {});
        }
      }
    } catch {}
  }

  function copyPcIp() {
    if (!currentPcIp || !navigator.clipboard) return;
    navigator.clipboard.writeText(currentPcIp).then(() => {
      el.copyIpBtn.textContent = 'Copied';
      setTimeout(() => {
        el.copyIpBtn.textContent = 'Copy';
      }, 1200);
    }).catch(() => {});
  }

  async function loadDevices() {
    if (!invoke) {
      showError('Tauri desktop bridge unavailable.');
      return;
    }
    try {
      const devs = await invoke('get_playback_devices');
      el.playbackDev.innerHTML = '';
      if (Array.isArray(devs) && devs.length > 0) {
        for (const d of devs) {
          const opt = document.createElement('option');
          opt.value = d.name;
          opt.textContent = d.is_default ? `${d.name} (Default)` : d.name;
          if (d.is_default) opt.selected = true;
          el.playbackDev.appendChild(opt);
        }
      } else {
        const opt = document.createElement('option');
        opt.value = '';
        opt.textContent = 'Windows Default Playback';
        el.playbackDev.appendChild(opt);
      }
    } catch (err) {
      showError(typeof err === 'string' ? err : (err?.message || 'Failed to load audio devices'));
    }
  }

  async function toggleStart() {
    if (!invoke) {
      showError('Tauri desktop bridge unavailable.');
      return;
    }
    localUiError = '';
    showError('');

    if (!active) {
      try {
        const phoneIp = el.phoneIp.value.trim() || null;
        const playbackDevice = el.playbackDev.value || null;
        const quality = VALID_QUALITIES.has(el.quality.value) ? el.quality.value : 'studio';
        const silencePcSpeakers = el.silencePc.checked;
        await invoke('start_bridge', { mode, phoneIp, playbackDevice, quality, silencePcSpeakers });
        setRunningUi(true);
        el.status.textContent = phoneIp
          ? `Streaming HD+ audio to ${phoneIp}`
          : 'Listening · Tap Connect & Start on your phone';
      } catch (err) {
        const msg = typeof err === 'string' ? err : (err?.message || 'Unable to start audio');
        localUiError = msg;
        showError(msg);
        el.status.textContent = 'Start failed';
      }
    } else {
      try {
        await invoke('stop_bridge');
      } finally {
        setRunningUi(false);
        resetStatusText();
      }
    }
  }

  function onBridgeVol() {
    const val = Math.max(0, Math.min(200, Math.round(Number(el.vol.value) || 0)));
    el.volPct.textContent = `${val}%`;
    if (invoke) {
      invoke('set_volume', { volume: val }).catch(() => {});
    }
    savePrefs();
  }

  function onWinMasterVol() {
    const val = Math.max(0, Math.min(100, Math.round(Number(el.winVol.value) || 0)));
    el.winVolPct.textContent = `${val}%`;
    if (invoke) {
      invoke('set_windows_master_volume', { volume: val }).catch(() => {});
    }
  }

  function toggleMute() {
    muted = !muted;
    if (invoke) {
      invoke('set_muted', { muted }).catch(() => {});
    }
    el.muteBtn.textContent = muted ? 'Unmute' : 'Mute';
  }

  async function pollStatus() {
    if (!invoke) return;
    try {
      const s = await invoke('get_status');
      if (!s) return;

      if (typeof s.connected === 'boolean' && s.connected !== active) {
        setRunningUi(s.connected);
        if (!s.connected && !localUiError) {
          resetStatusText();
        }
      }

      if (s.local_ip) {
        currentPcIp = s.local_ip;
        el.pcIpPill.textContent = `PC Wi-Fi IP: ${s.local_ip}`;
      }

      const lvl = Math.max(0, Math.min(100, Number(s.level) || 0));
      el.level.value = lvl;
      el.txStats.textContent = `Sent to phone: ${s.tx_packets || 0} pkts`;

      const typedIp = el.phoneIp.value.trim();
      if (s.detected_phone_ip) {
        if (!typedIp) {
          el.phoneIp.placeholder = `Auto-detected: ${s.detected_phone_ip}`;
        }
        el.peerState.textContent = `Phone: ${s.detected_phone_ip}`;
        el.lockStats.textContent = `Locked: ${s.detected_phone_ip}`;
        if (active) {
          el.status.textContent = `Connected · Streaming to ${s.detected_phone_ip}`;
        }
      } else if (typedIp) {
        el.peerState.textContent = active ? `Target: ${typedIp}` : 'Idle';
        el.lockStats.textContent = `Pinned: ${typedIp}`;
      } else {
        el.peerState.textContent = active ? 'Waiting for phone...' : 'Idle';
        el.lockStats.textContent = active ? 'Wi-Fi Lock: Waiting' : 'Wi-Fi Lock: Ready';
      }

      if (typeof s.virtual_cable_available === 'boolean') {
        el.silenceSub.textContent = s.virtual_cable_available
          ? 'Uses VB-Audio Virtual Cable while streaming, restores your PC speakers on Stop'
          : 'VB-Audio Virtual Cable not found — install VB-Cable to mute PC monitor speakers';
      }

      if (s.route_note) {
        el.routePill.textContent = s.route_note;
        el.routePill.classList.remove('hidden');
      } else {
        el.routePill.classList.add('hidden');
      }

      if (s.last_error) {
        showError(s.last_error);
      } else if (!localUiError) {
        showError('');
      }

      if (typeof s.volume_pct === 'number') {
        if (document.activeElement !== el.vol) el.vol.value = String(s.volume_pct);
        el.volPct.textContent = `${s.volume_pct}%`;
      }
      if (typeof s.muted === 'boolean') {
        muted = s.muted;
        el.muteBtn.textContent = muted ? 'Unmute' : 'Mute';
      }
      if (typeof s.win_master_volume === 'number') {
        if (document.activeElement !== el.winVol) el.winVol.value = String(s.win_master_volume);
        el.winVolPct.textContent = `${s.win_master_volume}%`;
      }
    } catch {}
  }

  // Bind all handlers cleanly via addEventListener (strict CSP — zero inline handlers)
  el.copyIpBtn.addEventListener('click', copyPcIp);
  el.quality.addEventListener('change', savePrefs);
  el.refreshDevBtn.addEventListener('click', loadDevices);
  el.silencePc.addEventListener('change', savePrefs);
  el.autoStart.addEventListener('change', savePrefs);
  el.phoneIp.addEventListener('input', savePrefs);
  el.vol.addEventListener('input', onBridgeVol);
  el.winVol.addEventListener('input', onWinMasterVol);
  el.muteBtn.addEventListener('click', toggleMute);
  el.goBtn.addEventListener('click', toggleStart);

  restorePrefs();
  loadDevices().then(() => {
    if (el.autoStart.checked && !active) {
      toggleStart();
    }
  });
  pollStatus();
  setInterval(pollStatus, 200);
})();

(() => {
  'use strict';

  const invoke = window.__TAURI__?.core?.invoke;
  const VALID_QUALITIES = new Set(['stable', 'studio', 'lossless', 'low_latency']);
  const mode = 'speaker';

  let active = false;
  let muted = false;
  let currentPcIp = '';
  let localUiError = '';

  const el = {
    status: document.getElementById('status'),
    stateDot: document.getElementById('state-dot'),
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

  function setDot(state) {
    el.stateDot.classList.remove('idle', 'waiting', 'live');
    el.stateDot.classList.add(state);
  }

  function setRunningUi(isRunning) {
    active = isRunning;
    if (isRunning) {
      el.goBtn.textContent = 'Stop';
      el.goBtn.classList.add('stop');
    } else {
      el.goBtn.textContent = 'Start';
      el.goBtn.classList.remove('stop');
      setDot('idle');
      el.peerState.textContent = 'Ready to connect';
      el.status.textContent = "Send PC sound to your phone's earbuds";
    }
  }

  function savePrefs() {
    try {
      const q = VALID_QUALITIES.has(el.quality.value) ? el.quality.value : 'stable';
      localStorage.setItem('pb_quality_v3', q);
      localStorage.setItem('pb_silence_pc', el.silencePc.checked ? '1' : '0');
      localStorage.setItem('pb_auto_start', el.autoStart.checked ? '1' : '0');
      localStorage.setItem('pb_phone_ip', el.phoneIp.value || '');
      localStorage.setItem('pb_bridge_vol', el.vol.value || '100');
    } catch {}
  }

  function restorePrefs() {
    try {
      const savedQuality = localStorage.getItem('pb_quality_v3');
      if (savedQuality && VALID_QUALITIES.has(savedQuality)) {
        el.quality.value = savedQuality;
      } else {
        el.quality.value = 'stable'; // Best smooth default for Bluetooth TWS over Wi-Fi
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
        const clamped = Math.max(0, Math.min(150, Math.round(Number(savedVol))));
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
      el.copyIpBtn.textContent = 'Copied!';
      setTimeout(() => {
        el.copyIpBtn.textContent = 'Copy';
      }, 1200);
    }).catch(() => {});
  }

  async function loadDevices() {
    if (!invoke) {
      showError('Desktop audio bridge unavailable.');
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
        opt.textContent = 'Default PC Sound';
        el.playbackDev.appendChild(opt);
      }
    } catch (err) {
      showError(typeof err === 'string' ? err : (err?.message || 'Could not load PC audio devices'));
    }
  }

  async function toggleStart() {
    if (!invoke) {
      showError('Desktop audio bridge unavailable.');
      return;
    }
    localUiError = '';
    showError('');

    if (!active) {
      try {
        const phoneIp = el.phoneIp.value.trim() || null;
        const playbackDevice = el.playbackDev.value || null;
        const quality = VALID_QUALITIES.has(el.quality.value) ? el.quality.value : 'stable';
        const silencePcSpeakers = el.silencePc.checked;
        await invoke('start_bridge', { mode, phoneIp, playbackDevice, quality, silencePcSpeakers });
        setRunningUi(true);
        setDot('waiting');
        el.peerState.textContent = phoneIp ? `Connecting to ${phoneIp}...` : 'Waiting for phone...';
        el.status.textContent = 'Now tap Start Listening on your phone';
      } catch (err) {
        const msg = typeof err === 'string' ? err : (err?.message || 'Could not start');
        localUiError = msg;
        showError(msg);
        el.peerState.textContent = 'Could not start';
      }
    } else {
      try {
        await invoke('stop_bridge');
      } finally {
        setRunningUi(false);
      }
    }
  }

  function onBridgeVol() {
    const val = Math.max(0, Math.min(150, Math.round(Number(el.vol.value) || 0)));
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
    el.muteBtn.classList.toggle('muted', muted);
  }

  async function pollStatus() {
    if (!invoke) return;
    try {
      const s = await invoke('get_status');
      if (!s) return;

      if (typeof s.connected === 'boolean' && s.connected !== active) {
        setRunningUi(s.connected);
      }

      if (s.local_ip) {
        currentPcIp = s.local_ip;
        el.pcIpPill.textContent = s.local_ip;
      }

      el.level.value = Math.max(0, Math.min(100, Number(s.level) || 0));
      el.txStats.textContent = `Packets sent: ${s.tx_packets || 0}`;

      const typedIp = el.phoneIp.value.trim();
      if (active && s.detected_phone_ip) {
        setDot('live');
        el.peerState.textContent = 'Connected to your phone';
        el.lockStats.textContent = `Paired: ${s.detected_phone_ip}`;
        el.status.textContent = 'Playing PC sound in your earbuds';
      } else if (active && typedIp) {
        setDot('waiting');
        el.peerState.textContent = `Sending to ${typedIp}`;
        el.lockStats.textContent = `Pinned: ${typedIp}`;
      } else if (active) {
        setDot('waiting');
        el.peerState.textContent = 'Waiting for phone...';
        el.lockStats.textContent = 'Waiting';
      } else {
        setDot('idle');
        el.peerState.textContent = 'Ready to connect';
        el.lockStats.textContent = 'Not connected';
      }

      if (typeof s.virtual_cable_available === 'boolean') {
        el.silenceSub.textContent = s.virtual_cable_available
          ? 'Sound plays only in your earbuds (restores speakers on Stop)'
          : 'Install free VB-Cable to mute PC speakers automatically';
      }

      if (active && s.monitor_silenced) {
        el.routePill.textContent = 'PC speakers muted — sound is going to your phone';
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
        if (document.activeElement !== el.vol) el.vol.value = String(Math.min(150, s.volume_pct));
        el.volPct.textContent = `${s.volume_pct}%`;
      }
      if (typeof s.muted === 'boolean') {
        muted = s.muted;
        el.muteBtn.textContent = muted ? 'Unmute' : 'Mute';
        el.muteBtn.classList.toggle('muted', muted);
      }
      if (typeof s.win_master_volume === 'number') {
        if (document.activeElement !== el.winVol) el.winVol.value = String(s.win_master_volume);
        el.winVolPct.textContent = `${s.win_master_volume}%`;
      }
    } catch {}
  }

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

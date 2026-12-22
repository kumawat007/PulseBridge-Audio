mod audio_engine;
mod discovery;
mod windows_audio_policy;

use audio_engine::{
    list_playback_devices, spawn_hello_listener, spawn_pc_speaker_sender,
    spawn_phone_mic_receiver, AudioQualityProfile, BridgeMode, NackQueue, PlaybackDeviceInfo,
};
use std::collections::VecDeque;
use discovery::{get_preferred_lan_ips, MdnsAdvertiser};
use serde::Serialize;
use std::sync::{
    atomic::{AtomicBool, AtomicU32, Ordering},
    Arc, Mutex,
};
use std::thread::JoinHandle;
use std::time::Duration;
use tauri::{Manager, RunEvent, State};
use windows_audio_policy::{
    activate_virtual_cable_route, get_default_render_volume_pct, has_virtual_cable_output,
    set_default_render_volume_pct, VirtualCableRouteGuard,
};

pub const AUDIO_MIC_PORT: u16 = 59150;
pub const AUDIO_SPK_PORT: u16 = 59151;

struct EngineState {
    running: Arc<AtomicBool>,
    volume_pct: Arc<AtomicU32>,
    muted: Arc<AtomicBool>,
    level_x1000: Arc<AtomicU32>,
    tx_packets: Arc<AtomicU32>,
    rx_packets: Arc<AtomicU32>,
    detected_phone_ip: Arc<Mutex<Option<String>>>,
    last_error: Arc<Mutex<Option<String>>>,
    monitor_silenced: AtomicBool,
    route_note: Mutex<Option<String>>,
    virtual_guard: Mutex<Option<VirtualCableRouteGuard>>,
    workers: Mutex<Vec<JoinHandle<()>>>,
    _mdns: Mutex<Option<MdnsAdvertiser>>,
}

#[derive(Serialize)]
struct StatusSnapshot {
    connected: bool,
    level: u32,
    local_ip: String,
    local_ips: Vec<String>,
    detected_phone_ip: Option<String>,
    tx_packets: u32,
    rx_packets: u32,
    last_error: Option<String>,
    port: u16,
    virtual_cable_available: bool,
    monitor_silenced: bool,
    route_note: Option<String>,
    volume_pct: u32,
    muted: bool,
    win_master_volume: Option<u32>,
}

#[tauri::command]
fn get_playback_devices() -> Vec<PlaybackDeviceInfo> {
    list_playback_devices()
}

#[tauri::command]
fn start_bridge(
    mode: String,
    phone_ip: Option<String>,
    playback_device: Option<String>,
    quality: Option<String>,
    silence_pc_speakers: Option<bool>,
    state: State<'_, EngineState>,
) -> Result<(), String> {
    stop_bridge_internal(&state);

    if let Ok(mut err) = state.last_error.lock() {
        *err = None;
    }
    if let Ok(mut det) = state.detected_phone_ip.lock() {
        *det = None;
    }
    if let Ok(mut note) = state.route_note.lock() {
        *note = None;
    }
    state.monitor_silenced.store(false, Ordering::Relaxed);
    state.tx_packets.store(0, Ordering::Relaxed);
    state.rx_packets.store(0, Ordering::Relaxed);
    state.running.store(true, Ordering::SeqCst);

    let parsed_mode = match mode.as_str() {
        "speaker" => BridgeMode::PhoneAsSpeaker,
        "both" => BridgeMode::Both,
        _ => BridgeMode::PhoneAsMic,
    };
    let parsed_quality = AudioQualityProfile::from_name(quality.as_deref());

    let mut effective_playback_device = playback_device;
    if (parsed_mode == BridgeMode::PhoneAsSpeaker || parsed_mode == BridgeMode::Both)
        && silence_pc_speakers.unwrap_or(true)
    {
        match activate_virtual_cable_route() {
            Ok(guard) => {
                let note_text = format!(
                    "PC speakers silenced ({} paused -> streaming {}, auto-restores on Stop)",
                    guard.previous_name, guard.virtual_name
                );
                effective_playback_device = Some(guard.virtual_name.clone());
                if let Ok(mut slot) = state.virtual_guard.lock() {
                    *slot = Some(guard);
                }
                if let Ok(mut note) = state.route_note.lock() {
                    *note = Some(note_text);
                }
                state.monitor_silenced.store(true, Ordering::Relaxed);
                // Allow Windows Core Audio sessions to migrate to VB-Cable cleanly
                std::thread::sleep(Duration::from_millis(120));
            }
            Err(err) => {
                if let Ok(mut note) = state.route_note.lock() {
                    *note = Some(format!("Speaker silence skipped: {err}"));
                }
            }
        }
    }

    let mut handles = Vec::new();
    let nack_queue: NackQueue = Arc::new(Mutex::new(VecDeque::with_capacity(16)));
    let explicit_ip = match phone_ip
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw) => {
            if raw.parse::<std::net::IpAddr>().is_err() {
                state.running.store(false, Ordering::SeqCst);
                return Err(format!("Invalid Phone IP address: '{raw}' (leave blank to auto-detect)"));
            }
            Some(raw.to_string())
        }
        None => None,
    };

    if parsed_mode == BridgeMode::PhoneAsMic || parsed_mode == BridgeMode::Both {
        // Never route incoming Phone Mic back into the exact VB-Cable loop being captured for PC->Phone
        let avoid_mic_out = if parsed_mode == BridgeMode::Both && state.monitor_silenced.load(Ordering::Relaxed) {
            effective_playback_device.clone()
        } else {
            None
        };
        let rx_handle = spawn_phone_mic_receiver(
            AUDIO_MIC_PORT,
            Arc::clone(&state.running),
            Arc::clone(&state.volume_pct),
            Arc::clone(&state.muted),
            Arc::clone(&state.level_x1000),
            parsed_mode == BridgeMode::PhoneAsMic,
            avoid_mic_out,
            Arc::clone(&state.detected_phone_ip),
            Arc::clone(&state.rx_packets),
            Arc::clone(&state.last_error),
        )?;
        handles.push(rx_handle);
    } else if parsed_mode == BridgeMode::PhoneAsSpeaker {
        let hello_handle = spawn_hello_listener(
            AUDIO_MIC_PORT,
            explicit_ip.clone(),
            Arc::clone(&state.running),
            Arc::clone(&state.volume_pct),
            Arc::clone(&state.muted),
            Arc::clone(&state.detected_phone_ip),
            Arc::clone(&nack_queue),
        )?;
        handles.push(hello_handle);
    }

    if parsed_mode == BridgeMode::PhoneAsSpeaker || parsed_mode == BridgeMode::Both {
        let tx_handle = spawn_pc_speaker_sender(
            explicit_ip,
            Arc::clone(&state.detected_phone_ip),
            effective_playback_device,
            parsed_quality,
            AUDIO_SPK_PORT,
            Arc::clone(&state.running),
            Arc::clone(&state.volume_pct),
            Arc::clone(&state.muted),
            Arc::clone(&state.level_x1000),
            Arc::clone(&state.tx_packets),
            Arc::clone(&state.last_error),
            Arc::clone(&nack_queue),
        )?;
        handles.push(tx_handle);
    }

    *state.workers.lock().unwrap() = handles;
    Ok(())
}

fn stop_bridge_internal(state: &EngineState) {
    state.running.store(false, Ordering::SeqCst);
    let handles: Vec<JoinHandle<()>> = state.workers.lock().unwrap().drain(..).collect();
    for handle in handles {
        let _ = handle.join();
    }
    state.level_x1000.store(0, Ordering::Relaxed);
    state.monitor_silenced.store(false, Ordering::Relaxed);
    if let Ok(mut guard_slot) = state.virtual_guard.lock() {
        let _ = guard_slot.take(); // Drop runs restore_default_endpoint automatically
    }
    if let Ok(mut note) = state.route_note.lock() {
        *note = None;
    }
}

#[tauri::command]
fn stop_bridge(state: State<'_, EngineState>) {
    stop_bridge_internal(&state);
}

#[tauri::command]
fn set_volume(volume: u32, state: State<'_, EngineState>) {
    state.volume_pct.store(volume.min(200), Ordering::Relaxed);
}

#[tauri::command]
fn set_windows_master_volume(volume: u32) -> Result<(), String> {
    set_default_render_volume_pct(volume.min(100))
}

#[tauri::command]
fn set_muted(muted: bool, state: State<'_, EngineState>) {
    state.muted.store(muted, Ordering::Relaxed);
}

#[tauri::command]
fn get_status(state: State<'_, EngineState>) -> StatusSnapshot {
    let local_ips = get_preferred_lan_ips();
    let local_ip = local_ips.first().cloned().unwrap_or_else(|| "127.0.0.1".to_string());
    StatusSnapshot {
        connected: state.running.load(Ordering::Relaxed),
        level: state.level_x1000.load(Ordering::Relaxed) / 10,
        local_ip,
        local_ips,
        detected_phone_ip: state.detected_phone_ip.lock().ok().and_then(|g| g.clone()),
        tx_packets: state.tx_packets.load(Ordering::Relaxed),
        rx_packets: state.rx_packets.load(Ordering::Relaxed),
        last_error: state.last_error.lock().ok().and_then(|g| g.clone()),
        port: AUDIO_MIC_PORT,
        virtual_cable_available: has_virtual_cable_output().is_some(),
        monitor_silenced: state.monitor_silenced.load(Ordering::Relaxed),
        route_note: state.route_note.lock().ok().and_then(|g| g.clone()),
        volume_pct: state.volume_pct.load(Ordering::Relaxed),
        muted: state.muted.load(Ordering::Relaxed),
        win_master_volume: get_default_render_volume_pct().ok(),
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let mdns = MdnsAdvertiser::start(AUDIO_MIC_PORT, "4820");
    let state = EngineState {
        running: Arc::new(AtomicBool::new(false)),
        volume_pct: Arc::new(AtomicU32::new(100)),
        muted: Arc::new(AtomicBool::new(false)),
        level_x1000: Arc::new(AtomicU32::new(0)),
        tx_packets: Arc::new(AtomicU32::new(0)),
        rx_packets: Arc::new(AtomicU32::new(0)),
        detected_phone_ip: Arc::new(Mutex::new(None)),
        last_error: Arc::new(Mutex::new(None)),
        monitor_silenced: AtomicBool::new(false),
        route_note: Mutex::new(None),
        virtual_guard: Mutex::new(None),
        workers: Mutex::new(Vec::new()),
        _mdns: Mutex::new(Some(mdns)),
    };

    let app = tauri::Builder::default()
        .manage(state)
        .invoke_handler(tauri::generate_handler![
            get_playback_devices,
            start_bridge,
            stop_bridge,
            set_volume,
            set_windows_master_volume,
            set_muted,
            get_status
        ])
        .build(tauri::generate_context!())
        .expect("error while building PulseBridge desktop");

    app.run(|app_handle, event| {
        if matches!(event, RunEvent::Exit | RunEvent::ExitRequested { .. }) {
            let state = app_handle.state::<EngineState>();
            stop_bridge_internal(&state);
        }
    });
}

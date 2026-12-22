use audiopus::{
    coder::{Decoder as OpusDecoder, Encoder as OpusEncoder},
    packet::Packet,
    Application, Bandwidth, Bitrate, Channels, MutSignals, SampleRate, Signal,
};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use ringbuf::{traits::*, HeapRb};
use serde::Serialize;
use std::net::{IpAddr, UdpSocket};
#[cfg(windows)]
use std::os::windows::io::AsRawSocket;
use std::sync::{
    atomic::{AtomicBool, AtomicU32, Ordering},
    Arc, Mutex,
};
use std::thread;
use std::time::Duration;

pub const SAMPLE_RATE: u32 = 48_000;
pub const CHANNELS: usize = 2;
/// Base 5ms @ 48kHz = 240 frames per channel = 480 interleaved stereo samples
pub const FRAME_FRAMES: usize = 240;
pub const FRAME_SAMPLES: usize = FRAME_FRAMES * CHANNELS;
pub const MAX_FRAME_FRAMES: usize = 960; // 20ms @ 48kHz
pub const MAX_FRAME_SAMPLES: usize = MAX_FRAME_FRAMES * CHANNELS;
pub const MAGIC: u16 = 0x5042; // "PB"
pub const FLAG_HELLO: u8 = 0x01;
pub const FLAG_OPUS: u8 = 0x03;
pub const FLAG_CONTROL: u8 = 0x04;
pub const FLAG_PCM16: u8 = 0x05; // Lossless 48kHz / 16-bit stereo (0.0ms codec delay)

#[cfg(windows)]
#[link(name = "ws2_32")]
extern "system" {
    fn setsockopt(s: usize, level: i32, optname: i32, optval: *const u8, optlen: i32) -> i32;
}

/// Tag outgoing UDP audio packets with DSCP EF (0xB8) for WMM Wi-Fi low-delay priority
fn apply_low_delay_qos(socket: &UdpSocket) {
    #[cfg(windows)]
    unsafe {
        const IPPROTO_IP: i32 = 0;
        const IP_TOS: i32 = 3;
        let tos: i32 = 0xB8;
        let _ = setsockopt(
            socket.as_raw_socket() as usize,
            IPPROTO_IP,
            IP_TOS,
            &tos as *const i32 as *const u8,
            std::mem::size_of::<i32>() as i32,
        );
    }
    #[cfg(not(windows))]
    let _ = socket;
}

pub fn encode_pcm16_packet(seq: u32, frame_frames: usize, frame: &[f32], out: &mut [u8]) -> Option<usize> {
    let payload_bytes = frame.len() * 2;
    if out.len() < 11 + payload_bytes {
        return None;
    }
    out[0..2].copy_from_slice(&MAGIC.to_le_bytes());
    out[2..6].copy_from_slice(&seq.to_le_bytes());
    out[6..8].copy_from_slice(&(frame_frames as u16).to_le_bytes());
    out[8..10].copy_from_slice(&1536u16.to_le_bytes());
    out[10] = FLAG_PCM16;
    for (i, &sample) in frame.iter().enumerate() {
        let s = (sample.clamp(-1.0, 1.0) * 32767.0) as i16;
        let idx = 11 + i * 2;
        out[idx..idx + 2].copy_from_slice(&s.to_le_bytes());
    }
    Some(11 + payload_bytes)
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum BridgeMode {
    PhoneAsMic,
    PhoneAsSpeaker,
    Both,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct AudioQualityProfile {
    pub frame_frames: usize,
    pub bitrate_bps: i32,
    pub is_lossless_pcm: bool,
    pub packet_loss_perc: u8,
}

impl AudioQualityProfile {
    pub fn from_name(name: Option<&str>) -> Self {
        match name.unwrap_or("studio") {
            "lossless" => Self {
                frame_frames: 240, // 5ms (960B payload + 11B header = 971B UDP, zero MTU fragmentation)
                bitrate_bps: 1_536_000,
                is_lossless_pcm: true,
                packet_loss_perc: 0,
            },
            "low_latency" => Self {
                frame_frames: 240, // 5ms
                bitrate_bps: 384_000,
                is_lossless_pcm: false,
                packet_loss_perc: 10,
            },
            "stable" => Self {
                frame_frames: 960, // 20ms
                bitrate_bps: 256_000,
                is_lossless_pcm: false,
                packet_loss_perc: 15,
            },
            _ => Self {
                frame_frames: 480, // 10ms
                bitrate_bps: 510_000,
                is_lossless_pcm: false,
                packet_loss_perc: 10,
            },
        }
    }
}

#[derive(Serialize, Clone)]
pub struct PlaybackDeviceInfo {
    pub name: String,
    pub is_default: bool,
}

pub fn list_playback_devices() -> Vec<PlaybackDeviceInfo> {
    let host = cpal::default_host();
    let default_name = host
        .default_output_device()
        .and_then(|d| d.name().ok())
        .unwrap_or_default();
    let mut out = Vec::new();
    if let Ok(devices) = host.output_devices() {
        for dev in devices {
            if let Ok(name) = dev.name() {
                out.push(PlaybackDeviceInfo {
                    is_default: name == default_name,
                    name,
                });
            }
        }
    }
    out
}

fn is_virtual_cable_name(name: &str) -> bool {
    let lower = name.to_lowercase();
    (lower.contains("vb-audio") || lower.contains("cable input") || lower.contains("virtual cable"))
        && !lower.contains("16 ch")
}

fn find_virtual_or_default_output(host: &cpal::Host, avoid_name: Option<&str>) -> Option<cpal::Device> {
    let avoid_lower = avoid_name.map(|s| s.to_lowercase());
    if let Ok(mut devices) = host.output_devices() {
        if let Some(vbcable) = devices.find(|d| {
            d.name()
                .map(|n| {
                    let lower = n.to_lowercase();
                    let matches_vb = is_virtual_cable_name(&n) || lower.contains("pulsebridge");
                    let avoided = avoid_lower.as_deref().map(|a| a == lower).unwrap_or(false);
                    matches_vb && !avoided
                })
                .unwrap_or(false)
        }) {
            return Some(vbcable);
        }
    }
    if let Ok(mut devices) = host.output_devices() {
        if let Some(non_avoid) = devices.find(|d| {
            d.name()
                .map(|n| {
                    let lower = n.to_lowercase();
                    let avoided = avoid_lower.as_deref().map(|a| a == lower).unwrap_or(false);
                    !avoided && !is_virtual_cable_name(&n) && !lower.contains("droidcam")
                })
                .unwrap_or(false)
        }) {
            return Some(non_avoid);
        }
    }
    host.default_output_device()
}

fn find_playback_device(host: &cpal::Host, requested: Option<&str>) -> Option<cpal::Device> {
    if let Some(name) = requested.map(str::trim).filter(|s| !s.is_empty()) {
        if let Ok(mut devices) = host.output_devices() {
            if let Some(found) = devices.find(|d| d.name().map(|n| n == name).unwrap_or(false)) {
                return Some(found);
            }
        }
        let target_lower = name.to_lowercase();
        if let Ok(mut devices) = host.output_devices() {
            if let Some(found) = devices.find(|d| {
                d.name()
                    .map(|n| n.to_lowercase().contains(&target_lower))
                    .unwrap_or(false)
            }) {
                return Some(found);
            }
        }
    }
    host.default_output_device()
}

fn set_error(last_error: &Arc<Mutex<Option<String>>>, msg: String) {
    if let Ok(mut guard) = last_error.lock() {
        *guard = Some(msg);
    }
}

fn handle_control_packet(packet: &[u8], volume_pct: &Arc<AtomicU32>, muted: &Arc<AtomicBool>) {
    if packet.len() < 13 || packet[10] != FLAG_CONTROL {
        return;
    }
    let cmd = packet[11];
    let val = packet[12];
    match cmd {
        1 => {
            volume_pct.store((val as u32).min(200), Ordering::Relaxed);
        }
        2 => {
            muted.store(val != 0, Ordering::Relaxed);
        }
        3 => {
            let _ = crate::windows_audio_policy::set_default_render_volume_pct((val as u32).min(100));
        }
        _ => {}
    }
}

pub fn is_allowed_lan_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let [a, b, _, _] = v4.octets();
            v4.is_loopback()
                || v4.is_private()
                || (a == 100 && (64..=127).contains(&b)) // Tailscale / CGNAT
        }
        IpAddr::V6(v6) => {
            let seg0 = v6.segments()[0];
            v6.is_loopback() || (seg0 & 0xfe00) == 0xfc00 || (seg0 & 0xffc0) == 0xfe80
        }
    }
}

pub fn accept_peer_ip(
    expected_ip: Option<&str>,
    locked_ip: &mut Option<String>,
    src_ip: IpAddr,
) -> bool {
    let src_str = src_ip.to_string();
    if let Some(target) = expected_ip.map(str::trim).filter(|s| !s.is_empty()) {
        return src_str == target;
    }
    if !is_allowed_lan_ip(src_ip) {
        return false;
    }
    match locked_ip {
        Some(existing) => existing == &src_str,
        None => {
            *locked_ip = Some(src_str);
            true
        }
    }
}

/// Lightweight listener used in Speaker-Only mode so Windows auto-detects the phone IP
/// and handles remote volume/mute control packets while rejecting other Wi-Fi devices.
pub fn spawn_hello_listener(
    bind_port: u16,
    expected_phone_ip: Option<String>,
    running: Arc<AtomicBool>,
    volume_pct: Arc<AtomicU32>,
    muted: Arc<AtomicBool>,
    detected_phone_ip: Arc<Mutex<Option<String>>>,
) -> Result<thread::JoinHandle<()>, String> {
    let socket = UdpSocket::bind(("0.0.0.0", bind_port))
        .map_err(|e| format!("Failed to bind UDP port {bind_port}: {e}"))?;
    let _ = socket.set_read_timeout(Some(Duration::from_millis(80)));

    let handle = thread::spawn(move || {
        let mut packet = [0u8; 64];
        let mut locked_ip: Option<String> = None;
        while running.load(Ordering::Relaxed) {
            if let Ok((len, src_addr)) = socket.recv_from(&mut packet) {
                if len >= 11 && u16::from_le_bytes([packet[0], packet[1]]) == MAGIC {
                    if !accept_peer_ip(expected_phone_ip.as_deref(), &mut locked_ip, src_addr.ip()) {
                        continue;
                    }
                    let src_ip = src_addr.ip().to_string();
                    if let Ok(mut guard) = detected_phone_ip.lock() {
                        if guard.as_deref() != Some(src_ip.as_str()) {
                            *guard = Some(src_ip);
                        }
                    }
                    if packet[10] == FLAG_CONTROL {
                        handle_control_packet(&packet[..len], &volume_pct, &muted);
                    }
                }
            }
        }
    });
    Ok(handle)
}

/// Phone -> PC (Phone Microphone routed into Windows Virtual Mic / Speakers)
pub fn spawn_phone_mic_receiver(
    bind_port: u16,
    running: Arc<AtomicBool>,
    volume_pct: Arc<AtomicU32>,
    muted: Arc<AtomicBool>,
    level_x1000: Arc<AtomicU32>,
    update_level_meter: bool,
    avoid_output_name: Option<String>,
    detected_phone_ip: Arc<Mutex<Option<String>>>,
    rx_packets: Arc<AtomicU32>,
    last_error: Arc<Mutex<Option<String>>>,
) -> Result<thread::JoinHandle<()>, String> {
    let host = cpal::default_host();
    let device = find_virtual_or_default_output(&host, avoid_output_name.as_deref())
        .ok_or_else(|| "No Windows audio output device available".to_string())?;

    let supports_fixed = device
        .supported_output_configs()
        .map(|mut cfgs| {
            cfgs.any(|r| {
                r.channels() == CHANNELS as u16
                    && r.min_sample_rate().0 <= SAMPLE_RATE
                    && r.max_sample_rate().0 >= SAMPLE_RATE
                    && match r.buffer_size() {
                        cpal::SupportedBufferSize::Range { min, max } => {
                            *min <= FRAME_FRAMES as u32 && *max >= FRAME_FRAMES as u32
                        }
                        cpal::SupportedBufferSize::Unknown => false,
                    }
            })
        })
        .unwrap_or(false);

    let config = cpal::StreamConfig {
        channels: CHANNELS as u16,
        sample_rate: cpal::SampleRate(SAMPLE_RATE),
        buffer_size: if supports_fixed {
            cpal::BufferSize::Fixed(FRAME_FRAMES as u32)
        } else {
            cpal::BufferSize::Default
        },
    };

    // Bind socket up front so port binding errors surface immediately to UI
    let socket = UdpSocket::bind(("0.0.0.0", bind_port))
        .map_err(|e| format!("Failed to bind UDP port {bind_port}: {e}"))?;
    let _ = socket.set_read_timeout(Some(Duration::from_millis(50)));

    // 160ms pre-allocated lock-free SPSC ring buffer (zero heap allocations in audio callback)
    let rb = HeapRb::<f32>::new((SAMPLE_RATE as usize * CHANNELS) / 6);
    let (mut producer, mut consumer) = rb.split();

    let target_fill = FRAME_SAMPLES * 2; // ~10ms target buffer
    let vol_pkt = Arc::clone(&volume_pct);
    let mute_pkt = Arc::clone(&muted);
    let vol_cb = Arc::clone(&volume_pct);
    let mute_cb = Arc::clone(&muted);
    let run_cb = Arc::clone(&running);

    let handle = thread::spawn(move || {
        let mut frac_phase: f64 = 0.0;
        let mut prev_l: f32 = 0.0;
        let mut prev_r: f32 = 0.0;
        let mut curr_l: f32 = 0.0;
        let mut curr_r: f32 = 0.0;
        let mut primed = false;

        let err_cb = Arc::clone(&last_error);
        let stream = match device.build_output_stream(
            &config,
            move |out: &mut [f32], _| {
                if !run_cb.load(Ordering::Relaxed) {
                    out.fill(0.0);
                    return;
                }
                let avail = consumer.occupied_len();
                if !primed {
                    if avail < target_fill {
                        out.fill(0.0);
                        return;
                    }
                    primed = true;
                }

                // Smooth micro-resampling clock-drift ratio (+/- 0.15%) without audible clicks
                let error = avail as isize - target_fill as isize;
                let step = if error > (FRAME_SAMPLES as isize * 2) {
                    1.0015
                } else if error < -(FRAME_SAMPLES as isize) {
                    0.9985
                } else {
                    1.0
                };

                let gain = if mute_cb.load(Ordering::Relaxed) {
                    0.0
                } else {
                    (vol_cb.load(Ordering::Relaxed) as f32) / 100.0
                };

                let frames_needed = out.len() / CHANNELS;
                for f in 0..frames_needed {
                    while frac_phase >= 1.0 {
                        let mut frame_buf = [0f32; 2];
                        if consumer.pop_slice(&mut frame_buf) == 2 {
                            prev_l = curr_l;
                            prev_r = curr_r;
                            curr_l = frame_buf[0];
                            curr_r = frame_buf[1];
                        } else {
                            primed = false;
                            break;
                        }
                        frac_phase -= 1.0;
                    }
                    let t = frac_phase as f32;
                    out[f * 2] = (prev_l + (curr_l - prev_l) * t) * gain;
                    out[f * 2 + 1] = (prev_r + (curr_r - prev_r) * t) * gain;
                    frac_phase += step;
                }
            },
            move |err| set_error(&err_cb, format!("WASAPI render error: {err}")),
            None,
        ) {
            Ok(s) => s,
            Err(e) => {
                set_error(&last_error, format!("Failed to open Windows mic output stream: {e}"));
                return;
            }
        };

        if let Err(e) = stream.play() {
            set_error(&last_error, format!("Failed to start Windows mic output stream: {e}"));
            return;
        }

        let Ok(mut decoder) = OpusDecoder::new(SampleRate::Hz48000, Channels::Stereo) else {
            set_error(&last_error, "Failed to initialize Opus decoder".to_string());
            return;
        };

        let mut packet = [0u8; 2048];
        let mut pcm = [0f32; MAX_FRAME_SAMPLES * 2];
        let mut last_seq: Option<u32> = None;

        while running.load(Ordering::Relaxed) {
            if let Ok((len, src_addr)) = socket.recv_from(&mut packet) {
                if len < 11 {
                    continue;
                }
                let magic = u16::from_le_bytes([packet[0], packet[1]]);
                if magic != MAGIC {
                    continue;
                }

                // Auto-learn the phone's Wi-Fi IP from incoming hello or audio packets
                let src_ip = src_addr.ip().to_string();
                if let Ok(mut guard) = detected_phone_ip.lock() {
                    if guard.as_deref() != Some(src_ip.as_str()) {
                        *guard = Some(src_ip);
                    }
                }

                let flags = packet[10];
                if flags == FLAG_CONTROL {
                    handle_control_packet(&packet[..len], &vol_pkt, &mute_pkt);
                    continue;
                }
                if flags == FLAG_HELLO || len == 11 {
                    continue;
                }

                rx_packets.fetch_add(1, Ordering::Relaxed);
                let seq = u32::from_le_bytes([packet[2], packet[3], packet[4], packet[5]]);

                // Packet Loss Concealment (PLC) for up to 3 dropped packets
                if let Some(prev) = last_seq {
                    let gap = seq.wrapping_sub(prev);
                    if gap > 1 && gap <= 4 {
                        for _ in 1..gap {
                            if let Ok(out) = MutSignals::try_from(&mut pcm[..FRAME_SAMPLES]) {
                                if let Ok(frames) = decoder.decode_float(None, out, false) {
                                    let _ = producer.push_slice(&pcm[..frames * CHANNELS]);
                                }
                            }
                        }
                    }
                }
                last_seq = Some(seq);

                if let (Ok(pkt), Ok(out)) = (
                    Packet::try_from(&packet[11..len]),
                    MutSignals::try_from(&mut pcm[..MAX_FRAME_SAMPLES]),
                ) {
                    if let Ok(frames) = decoder.decode_float(Some(pkt), out, false) {
                        let slice = &pcm[..frames * CHANNELS];
                        if update_level_meter {
                            let peak = slice.iter().fold(0.0f32, |acc, s| acc.max(s.abs()));
                            level_x1000.store((peak.min(1.0) * 1000.0) as u32, Ordering::Relaxed);
                        }
                        let _ = producer.push_slice(slice);
                    }
                }
            }
        }
        drop(stream);
    });

    Ok(handle)
}

fn push_interleaved_to_stereo_48k(
    input: &[f32],
    in_channels: usize,
    in_rate: u32,
    producer: &mut ringbuf::HeapProd<f32>,
) {
    if in_channels == 0 || input.is_empty() {
        return;
    }
    let in_frames = input.len() / in_channels;
    if in_frames == 0 {
        return;
    }

    if in_channels == 2 && in_rate == SAMPLE_RATE {
        let _ = producer.push_slice(&input[..in_frames * 2]);
        return;
    }

    let out_frames = if in_rate == SAMPLE_RATE {
        in_frames
    } else {
        ((in_frames as u64 * SAMPLE_RATE as u64) / in_rate.max(1) as u64).max(1) as usize
    };

    let mut scratch = [0f32; 512];
    let mut scratch_len = 0usize;

    for out_f in 0..out_frames {
        let src_pos = if in_rate == SAMPLE_RATE {
            out_f as f64
        } else {
            (out_f as f64 * in_rate as f64) / SAMPLE_RATE as f64
        };
        let i0 = (src_pos.floor() as usize).min(in_frames - 1);
        let i1 = (i0 + 1).min(in_frames - 1);
        let t = (src_pos - i0 as f64) as f32;

        let (l0, r0) = if in_channels == 1 {
            (input[i0], input[i0])
        } else {
            (input[i0 * in_channels], input[i0 * in_channels + 1])
        };
        let (l1, r1) = if in_channels == 1 {
            (input[i1], input[i1])
        } else {
            (input[i1 * in_channels], input[i1 * in_channels + 1])
        };

        scratch[scratch_len] = l0 + (l1 - l0) * t;
        scratch[scratch_len + 1] = r0 + (r1 - r0) * t;
        scratch_len += 2;
        if scratch_len == scratch.len() {
            let _ = producer.push_slice(&scratch);
            scratch_len = 0;
        }
    }
    if scratch_len > 0 {
        let _ = producer.push_slice(&scratch[..scratch_len]);
    }
}

/// PC -> Phone (WASAPI Loopback System Audio streamed to Phone Speaker)
pub fn spawn_pc_speaker_sender(
    explicit_phone_ip: Option<String>,
    detected_phone_ip: Arc<Mutex<Option<String>>>,
    playback_device_name: Option<String>,
    quality: AudioQualityProfile,
    target_port: u16,
    running: Arc<AtomicBool>,
    volume_pct: Arc<AtomicU32>,
    muted: Arc<AtomicBool>,
    level_x1000: Arc<AtomicU32>,
    tx_packets: Arc<AtomicU32>,
    last_error: Arc<Mutex<Option<String>>>,
) -> Result<thread::JoinHandle<()>, String> {
    let host = cpal::default_host();
    let playback = find_playback_device(&host, playback_device_name.as_deref())
        .ok_or_else(|| "No Windows playback audio device found".to_string())?;
    let default_cfg = playback
        .default_output_config()
        .map_err(|e| format!("WASAPI loopback config error: {e}"))?;
    let sample_format = default_cfg.sample_format();
    let cfg = default_cfg.config();
    let in_channels = cfg.channels as usize;
    let in_rate = cfg.sample_rate.0;

    let socket = UdpSocket::bind("0.0.0.0:0")
        .map_err(|e| format!("Failed to open UDP sender socket: {e}"))?;
    apply_low_delay_qos(&socket);

    // Lock-free queue between WASAPI callback and Opus encoder thread (zero callback allocations!)
    let rb = HeapRb::<f32>::new((SAMPLE_RATE as usize * CHANNELS) / 2);
    let (mut producer, mut consumer) = rb.split();
    let run_cb = Arc::clone(&running);

    let handle = thread::spawn(move || {
        let err_cb = Arc::clone(&last_error);
        let stream_res = match sample_format {
            cpal::SampleFormat::F32 => playback.build_input_stream(
                &cfg,
                move |data: &[f32], _| {
                    if run_cb.load(Ordering::Relaxed) {
                        push_interleaved_to_stereo_48k(data, in_channels, in_rate, &mut producer);
                    }
                },
                move |err| set_error(&err_cb, format!("WASAPI loopback error: {err}")),
                None,
            ),
            cpal::SampleFormat::I16 => playback.build_input_stream(
                &cfg,
                move |data: &[i16], _| {
                    if run_cb.load(Ordering::Relaxed) {
                        let mut buf = [0f32; 512];
                        for chunk in data.chunks(512) {
                            for (i, &s) in chunk.iter().enumerate() {
                                buf[i] = s as f32 / 32768.0;
                            }
                            push_interleaved_to_stereo_48k(&buf[..chunk.len()], in_channels, in_rate, &mut producer);
                        }
                    }
                },
                move |err| set_error(&err_cb, format!("WASAPI loopback error: {err}")),
                None,
            ),
            cpal::SampleFormat::U16 => playback.build_input_stream(
                &cfg,
                move |data: &[u16], _| {
                    if run_cb.load(Ordering::Relaxed) {
                        let mut buf = [0f32; 512];
                        for chunk in data.chunks(512) {
                            for (i, &s) in chunk.iter().enumerate() {
                                buf[i] = (s as f32 - 32768.0) / 32768.0;
                            }
                            push_interleaved_to_stereo_48k(&buf[..chunk.len()], in_channels, in_rate, &mut producer);
                        }
                    }
                },
                move |err| set_error(&err_cb, format!("WASAPI loopback error: {err}")),
                None,
            ),
            other => {
                set_error(&last_error, format!("Unsupported Windows playback sample format: {other:?}"));
                return;
            }
        };

        let stream = match stream_res {
            Ok(s) => s,
            Err(e) => {
                set_error(&last_error, format!("Failed to capture PC audio (WASAPI loopback): {e}"));
                return;
            }
        };

        if let Err(e) = stream.play() {
            set_error(&last_error, format!("Failed to start PC audio loopback stream: {e}"));
            return;
        }

        let mut encoder_opt = if quality.is_lossless_pcm {
            None
        } else {
            let Ok(mut enc) = OpusEncoder::new(SampleRate::Hz48000, Channels::Stereo, Application::Audio) else {
                set_error(&last_error, "Failed to initialize Opus encoder".to_string());
                return;
            };
            let _ = enc.set_bitrate(Bitrate::BitsPerSecond(quality.bitrate_bps));
            let _ = enc.set_signal(Signal::Music);
            let _ = enc.set_bandwidth(Bandwidth::Fullband);
            let _ = enc.set_complexity(10);
            let _ = enc.set_inband_fec(true);
            let _ = enc.set_packet_loss_perc(quality.packet_loss_perc);
            let _ = enc.set_vbr(false);
            Some(enc)
        };

        let frame_frames = quality.frame_frames.clamp(240, MAX_FRAME_FRAMES);
        let frame_samples = frame_frames * CHANNELS;
        let mut seq: u32 = 0;
        let mut frame = vec![0f32; frame_samples];
        let mut packet = [0u8; 2048];
        let mut cached_dest: Option<(String, std::net::SocketAddr)> = None;

        while running.load(Ordering::Relaxed) {
            if consumer.occupied_len() >= frame_samples {
                let read = consumer.pop_slice(&mut frame);
                if read == frame_samples {
                    let gain = if muted.load(Ordering::Relaxed) {
                        0.0
                    } else {
                        (volume_pct.load(Ordering::Relaxed) as f32) / 100.0
                    };
                    let mut peak = 0.0f32;
                    for s in &mut frame {
                        *s *= gain;
                        peak = peak.max(s.abs());
                    }
                    level_x1000.store((peak.min(1.0) * 1000.0) as u32, Ordering::Relaxed);

                    let target_ip = explicit_phone_ip
                        .as_deref()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(|s| s.split(':').next().unwrap_or(s).to_string())
                        .or_else(|| detected_phone_ip.lock().ok().and_then(|g| g.clone()));

                    if let Some(ip) = target_ip {
                        let dest_addr = if cached_dest.as_ref().map(|(s, _)| s == &ip).unwrap_or(false) {
                            cached_dest.as_ref().map(|(_, a)| *a)
                        } else if let Ok(parsed_ip) = ip.parse::<std::net::IpAddr>() {
                            let addr = std::net::SocketAddr::new(parsed_ip, target_port);
                            cached_dest = Some((ip, addr));
                            Some(addr)
                        } else {
                            None
                        };

                        if let Some(dest) = dest_addr {
                            let pkt_len = if quality.is_lossless_pcm {
                                encode_pcm16_packet(seq, frame_frames, &frame, &mut packet)
                            } else if let Some(ref mut encoder) = encoder_opt {
                                encoder.encode_float(&frame, &mut packet[11..]).ok().map(|encoded_len| {
                                    packet[0..2].copy_from_slice(&MAGIC.to_le_bytes());
                                    packet[2..6].copy_from_slice(&seq.to_le_bytes());
                                    packet[6..8].copy_from_slice(&(frame_frames as u16).to_le_bytes());
                                    packet[8..10].copy_from_slice(&((quality.bitrate_bps / 1000) as u16).to_le_bytes());
                                    packet[10] = FLAG_OPUS;
                                    11 + encoded_len
                                })
                            } else {
                                None
                            };
                            if let Some(total_len) = pkt_len {
                                if socket.send_to(&packet[..total_len], dest).is_ok() {
                                    tx_packets.fetch_add(1, Ordering::Relaxed);
                                }
                                seq = seq.wrapping_add(1);
                            }
                        }
                    }
                }
            } else {
                thread::sleep(Duration::from_millis(2));
            }
        }
        drop(stream);
    });

    Ok(handle)
}

#[cfg(test)]
mod packet_v2_tests {
    use super::*;

    #[test]
    fn audio_quality_profiles_match_v2_spec() {
        let lossless = AudioQualityProfile::from_name(Some("lossless"));
        assert!(lossless.is_lossless_pcm);
        assert_eq!(lossless.frame_frames, 240);

        let studio = AudioQualityProfile::from_name(Some("studio"));
        assert!(!studio.is_lossless_pcm);
        assert_eq!(studio.bitrate_bps, 510_000);
        assert_eq!(studio.packet_loss_perc, 10);

        let ll = AudioQualityProfile::from_name(Some("low_latency"));
        assert_eq!(ll.frame_frames, 240);
        assert_eq!(ll.bitrate_bps, 384_000);
    }

    #[test]
    fn lossless_pcm16_packet_roundtrip_and_clamping() {
        let samples = [0.0f32, 0.5, -0.5, 1.5, -1.5, 0.25];
        let mut buf = [0u8; 64];
        let total = encode_pcm16_packet(42, 3, &samples, &mut buf).expect("packet fits");
        assert_eq!(total, 11 + samples.len() * 2);
        assert_eq!(u16::from_le_bytes([buf[0], buf[1]]), MAGIC);
        assert_eq!(u32::from_le_bytes([buf[2], buf[3], buf[4], buf[5]]), 42);
        assert_eq!(u16::from_le_bytes([buf[6], buf[7]]), 3);
        assert_eq!(buf[10], FLAG_PCM16);

        let s0 = i16::from_le_bytes([buf[11], buf[12]]);
        let s3 = i16::from_le_bytes([buf[17], buf[18]]);
        let s4 = i16::from_le_bytes([buf[19], buf[20]]);
        assert_eq!(s0, 0);
        assert_eq!(s3, 32767);
        assert_eq!(s4, -32767);
    }

    #[test]
    fn allowed_lan_ip_rejects_public_addresses() {
        assert!(is_allowed_lan_ip("192.168.1.42".parse().unwrap()));
        assert!(is_allowed_lan_ip("10.0.0.5".parse().unwrap()));
        assert!(is_allowed_lan_ip("172.20.10.2".parse().unwrap()));
        assert!(is_allowed_lan_ip("100.64.0.9".parse().unwrap()));
        assert!(is_allowed_lan_ip("127.0.0.1".parse().unwrap()));
        assert!(!is_allowed_lan_ip("8.8.8.8".parse().unwrap()));
        assert!(!is_allowed_lan_ip("1.1.1.1".parse().unwrap()));
    }

    #[test]
    fn accept_peer_ip_locks_session_and_enforces_explicit_target() {
        let mut locked = None;
        let phone1: IpAddr = "192.168.1.10".parse().unwrap();
        let rogue: IpAddr = "192.168.1.99".parse().unwrap();
        let public: IpAddr = "8.8.8.8".parse().unwrap();

        assert!(!accept_peer_ip(None, &mut locked, public));
        assert!(accept_peer_ip(None, &mut locked, phone1));
        assert!(!accept_peer_ip(None, &mut locked, rogue));
        assert!(accept_peer_ip(None, &mut locked, phone1));

        let mut locked2 = None;
        assert!(!accept_peer_ip(Some("192.168.1.10"), &mut locked2, rogue));
        assert!(accept_peer_ip(Some("192.168.1.10"), &mut locked2, phone1));
    }

    #[test]
    fn opus_profiles_encode_and_decode_roundtrip() {
        let mut decoder = OpusDecoder::new(SampleRate::Hz48000, Channels::Stereo)
            .expect("create opus decoder");
        let mut packet = [0u8; 2048];
        let mut decoded = [0f32; MAX_FRAME_SAMPLES];

        for name in ["studio", "low_latency", "stable"] {
            let p = AudioQualityProfile::from_name(Some(name));
            let mut enc = OpusEncoder::new(SampleRate::Hz48000, Channels::Stereo, Application::Audio)
                .expect("create opus encoder");
            enc.set_bitrate(Bitrate::BitsPerSecond(p.bitrate_bps)).expect("set bitrate");
            enc.set_signal(Signal::Music).expect("set signal music");
            enc.set_bandwidth(Bandwidth::Fullband).expect("set fullband");
            enc.set_complexity(10).expect("set complexity 10");
            enc.set_inband_fec(true).expect("set inband fec");
            enc.set_packet_loss_perc(p.packet_loss_perc).expect("set loss perc");
            enc.set_vbr(false).expect("set cbr");

            let frame_samples = p.frame_frames * CHANNELS;
            let input: Vec<f32> = (0..frame_samples)
                .map(|i| ((i as f32) * 0.03).sin() * 0.4)
                .collect();
            let enc_len = enc.encode_float(&input, &mut packet).expect("encode opus frame");
            assert!(enc_len > 0 && enc_len <= 1400, "{name} packet size out of MTU: {enc_len}");

            let pkt = Packet::try_from(&packet[..enc_len]).expect("valid opus packet");
            let out = MutSignals::try_from(&mut decoded[..frame_samples]).expect("valid output slice");
            let frames = decoder.decode_float(Some(pkt), out, false).expect("decode opus frame");
            assert_eq!(frames, p.frame_frames, "{name} decoded frame count mismatch");
        }
    }
}

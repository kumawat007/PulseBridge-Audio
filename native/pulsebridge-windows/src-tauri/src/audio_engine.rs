use audiopus::{
    coder::{Decoder as OpusDecoder, Encoder as OpusEncoder},
    packet::Packet,
    Application, Bandwidth, Bitrate, Channels, MutSignals, SampleRate, Signal,
};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use ringbuf::{traits::*, HeapRb};
use serde::Serialize;
use std::collections::VecDeque;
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
pub const FLAG_NACK: u8 = 0x06;  // Selective UDP ARQ retransmission request

const UDP_SOCKET_BUF_BYTES: i32 = 1_048_576; // 1 MB (matching SonoBus for burst immunity)
const ARQ_CACHE_SLOTS: usize = 64;           // Power of two (~320-640ms history)
const MAX_NACK_QUEUE: usize = 16;

#[cfg(windows)]
#[link(name = "avrt")]
extern "system" {
    fn AvSetMmThreadCharacteristicsW(task_name: *const u16, task_index: *mut u32) -> isize;
    fn AvRevertMmThreadCharacteristics(avrt_handle: isize) -> i32;
}

/// Elevates the Windows audio encoding thread to MMCSS "Pro Audio" priority so browser/game
/// CPU spikes cannot starve real-time UDP packet transmission.
struct MmcssProAudioGuard {
    handle: isize,
}

impl MmcssProAudioGuard {
    fn enable() -> Self {
        #[cfg(windows)]
        unsafe {
            // UTF-16 "Pro Audio\0"
            let task: [u16; 10] = [
                b'P' as u16, b'r' as u16, b'o' as u16, b' ' as u16, b'A' as u16,
                b'u' as u16, b'd' as u16, b'i' as u16, b'o' as u16, 0,
            ];
            let mut idx: u32 = 0;
            let handle = AvSetMmThreadCharacteristicsW(task.as_ptr(), &mut idx);
            return Self { handle };
        }
        #[cfg(not(windows))]
        Self { handle: 0 }
    }
}

impl Drop for MmcssProAudioGuard {
    fn drop(&mut self) {
        #[cfg(windows)]
        if self.handle != 0 {
            unsafe {
                let _ = AvRevertMmThreadCharacteristics(self.handle);
            }
        }
    }
}

/// Fixed 64-slot ring cache storing recently transmitted audio packets for zero-alloc ARQ resend.
pub struct ArqPacketCache {
    occupied: [bool; ARQ_CACHE_SLOTS],
    seqs: [u32; ARQ_CACHE_SLOTS],
    lens: [usize; ARQ_CACHE_SLOTS],
    data: Vec<[u8; 2048]>,
}

impl ArqPacketCache {
    pub fn new() -> Self {
        Self {
            occupied: [false; ARQ_CACHE_SLOTS],
            seqs: [0; ARQ_CACHE_SLOTS],
            lens: [0; ARQ_CACHE_SLOTS],
            data: vec![[0u8; 2048]; ARQ_CACHE_SLOTS],
        }
    }

    pub fn store(&mut self, seq: u32, packet: &[u8]) {
        if packet.len() > 2048 {
            return;
        }
        let slot = (seq as usize) & (ARQ_CACHE_SLOTS - 1);
        self.occupied[slot] = true;
        self.seqs[slot] = seq;
        self.lens[slot] = packet.len();
        self.data[slot][..packet.len()].copy_from_slice(packet);
    }

    pub fn get(&self, seq: u32) -> Option<&[u8]> {
        let slot = (seq as usize) & (ARQ_CACHE_SLOTS - 1);
        if self.occupied[slot] && self.seqs[slot] == seq {
            Some(&self.data[slot][..self.lens[slot]])
        } else {
            None
        }
    }
}

pub fn parse_nack_packet(packet: &[u8]) -> Option<(u32, u8)> {
    if packet.len() < 11 || packet[10] != FLAG_NACK {
        return None;
    }
    let start_seq = u32::from_le_bytes([packet[2], packet[3], packet[4], packet[5]]);
    let raw_count = u16::from_le_bytes([packet[6], packet[7]]);
    let count = raw_count.clamp(1, 4) as u8;
    Some((start_seq, count))
}

pub type NackQueue = Arc<Mutex<VecDeque<(u32, u8)>>>;

#[cfg(windows)]
#[link(name = "winmm")]
extern "system" {
    fn timeBeginPeriod(u_period: u32) -> u32;
    fn timeEndPeriod(u_period: u32) -> u32;
}

/// Requests 1ms Windows scheduler timer resolution while streaming so packet cadence stays smooth
/// instead of clumping on Windows' default 15.6ms timer tick.
struct HighResTimerGuard;

impl HighResTimerGuard {
    fn enable() -> Self {
        #[cfg(windows)]
        unsafe {
            let _ = timeBeginPeriod(1);
        }
        Self
    }
}

impl Drop for HighResTimerGuard {
    fn drop(&mut self) {
        #[cfg(windows)]
        unsafe {
            let _ = timeEndPeriod(1);
        }
    }
}

/// Smooth soft-limiter matching the Android receiver so Bridge Gain > 100% never hard-clips
/// inside Opus or PCM16 encoding. Bit-exact for |x| <= 0.90.
#[inline]
pub fn soft_limit(x: f32) -> f32 {
    let ax = x.abs();
    if ax <= 0.90 {
        return x;
    }
    let excess = ax - 0.90;
    let shaped = 0.90 + 0.095 * (excess / (0.095 + excess));
    if x >= 0.0 { shaped } else { -shaped }
}

/// Continuous-phase 4-point Hermite cubic resampler (48kHz stereo target).
/// Preserves fractional phase across WASAPI callbacks to eliminate 100Hz boundary buzz.
pub struct Stereo48kResampler {
    in_channels: usize,
    in_rate: u32,
    phase: f64,
    hist_l: [f32; 4],
    hist_r: [f32; 4],
    scratch: [f32; 512],
}

impl Stereo48kResampler {
    pub fn new(in_channels: usize, in_rate: u32) -> Self {
        Self {
            in_channels: in_channels.max(1),
            in_rate: in_rate.max(1),
            phase: 0.0,
            hist_l: [0.0; 4],
            hist_r: [0.0; 4],
            scratch: [0.0; 512],
        }
    }

    #[inline]
    fn hermite(y0: f32, y1: f32, y2: f32, y3: f32, t: f32) -> f32 {
        let c0 = y1;
        let c1 = 0.5 * (y2 - y0);
        let c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
        let c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
        ((c3 * t + c2) * t + c1) * t + c0
    }

    pub fn push_interleaved(&mut self, input: &[f32], producer: &mut ringbuf::HeapProd<f32>) {
        if input.is_empty() {
            return;
        }
        let in_frames = input.len() / self.in_channels;
        if in_frames == 0 {
            return;
        }
        if self.in_channels == 2 && self.in_rate == SAMPLE_RATE {
            let _ = producer.push_slice(&input[..in_frames * 2]);
            return;
        }

        let step = self.in_rate as f64 / SAMPLE_RATE as f64;
        let mut out_len = 0usize;

        for f in 0..in_frames {
            let l = input[f * self.in_channels];
            let r = if self.in_channels == 1 {
                l
            } else {
                input[f * self.in_channels + 1]
            };
            self.hist_l[0] = self.hist_l[1];
            self.hist_l[1] = self.hist_l[2];
            self.hist_l[2] = self.hist_l[3];
            self.hist_l[3] = l;
            self.hist_r[0] = self.hist_r[1];
            self.hist_r[1] = self.hist_r[2];
            self.hist_r[2] = self.hist_r[3];
            self.hist_r[3] = r;

            while self.phase < 1.0 {
                let t = self.phase as f32;
                self.scratch[out_len] = Self::hermite(
                    self.hist_l[0],
                    self.hist_l[1],
                    self.hist_l[2],
                    self.hist_l[3],
                    t,
                );
                self.scratch[out_len + 1] = Self::hermite(
                    self.hist_r[0],
                    self.hist_r[1],
                    self.hist_r[2],
                    self.hist_r[3],
                    t,
                );
                out_len += 2;
                if out_len == self.scratch.len() {
                    let _ = producer.push_slice(&self.scratch);
                    out_len = 0;
                }
                self.phase += step;
            }
            self.phase -= 1.0;
        }
        if out_len > 0 {
            let _ = producer.push_slice(&self.scratch[..out_len]);
        }
    }
}

#[cfg(windows)]
#[link(name = "ws2_32")]
extern "system" {
    fn setsockopt(s: usize, level: i32, optname: i32, optval: *const u8, optlen: i32) -> i32;
}

/// Tag outgoing UDP audio packets with best-effort DSCP EF (0xB8) and size socket buffers to 1 MB.
fn apply_low_delay_qos(socket: &UdpSocket) {
    #[cfg(windows)]
    unsafe {
        const IPPROTO_IP: i32 = 0;
        const IP_TOS: i32 = 3;
        const SOL_SOCKET: i32 = 0xFFFF;
        const SO_SNDBUF: i32 = 0x1001;
        const SO_RCVBUF: i32 = 0x1002;
        let tos: i32 = 0xB8;
        let _ = setsockopt(
            socket.as_raw_socket() as usize,
            IPPROTO_IP,
            IP_TOS,
            &tos as *const i32 as *const u8,
            std::mem::size_of::<i32>() as i32,
        );
        let buf_sz: i32 = UDP_SOCKET_BUF_BYTES;
        let _ = setsockopt(
            socket.as_raw_socket() as usize,
            SOL_SOCKET,
            SO_SNDBUF,
            &buf_sz as *const i32 as *const u8,
            std::mem::size_of::<i32>() as i32,
        );
        let _ = setsockopt(
            socket.as_raw_socket() as usize,
            SOL_SOCKET,
            SO_RCVBUF,
            &buf_sz as *const i32 as *const u8,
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
        let s = (soft_limit(sample).clamp(-1.0, 1.0) * 32767.0).round() as i16;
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
                frame_frames: 240, // 5ms (960B payload + 11B header = 971B UDP, safe under VPN/PPPoE MTU)
                bitrate_bps: 1_536_000,
                is_lossless_pcm: true,
                packet_loss_perc: 0,
            },
            "low_latency" => Self {
                frame_frames: 240, // 5ms pure CELT music (zero SILK/LBRR speech downgrade!)
                bitrate_bps: 384_000,
                is_lossless_pcm: false,
                packet_loss_perc: 0,
            },
            "stable" => Self {
                frame_frames: 960, // 20ms pure CELT music
                bitrate_bps: 320_000,
                is_lossless_pcm: false,
                packet_loss_perc: 0,
            },
            _ => Self {
                frame_frames: 480, // 10ms pure CELT music (510 kbps VBR, studio transparent)
                bitrate_bps: 510_000,
                is_lossless_pcm: false,
                packet_loss_perc: 0,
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
    nack_queue: NackQueue,
) -> Result<thread::JoinHandle<()>, String> {
    let socket = UdpSocket::bind(("0.0.0.0", bind_port))
        .map_err(|e| format!("Failed to bind UDP port {bind_port}: {e}"))?;
    apply_low_delay_qos(&socket);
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
                    match packet[10] {
                        FLAG_CONTROL => handle_control_packet(&packet[..len], &volume_pct, &muted),
                        FLAG_NACK => {
                            if let Some(req) = parse_nack_packet(&packet[..len]) {
                                if let Ok(mut q) = nack_queue.lock() {
                                    if q.len() >= MAX_NACK_QUEUE {
                                        q.pop_front();
                                    }
                                    q.push_back(req);
                                }
                            }
                        }
                        _ => {}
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
    nack_queue: NackQueue,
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
        let _timer_guard = HighResTimerGuard::enable();
        let _mmcss_guard = MmcssProAudioGuard::enable();
        let err_cb = Arc::clone(&last_error);
        let mut resampler_f32 = Stereo48kResampler::new(in_channels, in_rate);
        let mut resampler_i16 = Stereo48kResampler::new(in_channels, in_rate);
        let mut resampler_u16 = Stereo48kResampler::new(in_channels, in_rate);
        let stream_res = match sample_format {
            cpal::SampleFormat::F32 => playback.build_input_stream(
                &cfg,
                move |data: &[f32], _| {
                    if run_cb.load(Ordering::Relaxed) {
                        resampler_f32.push_interleaved(data, &mut producer);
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
                            resampler_i16.push_interleaved(&buf[..chunk.len()], &mut producer);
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
                            resampler_u16.push_interleaved(&buf[..chunk.len()], &mut producer);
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

        // Keep Windows WASAPI shared-mode render clock continuously alive during pauses/silence
        // so loopback capture doesn't sleep and cause Android ring underruns on pause/resume.
        let _keepalive_stream: Option<cpal::Stream> = match sample_format {
            cpal::SampleFormat::F32 => playback
                .build_output_stream(&cfg, |out: &mut [f32], _| out.fill(0.0), |_| {}, None)
                .ok()
                .and_then(|s| s.play().ok().map(|_| s)),
            cpal::SampleFormat::I16 => playback
                .build_output_stream(&cfg, |out: &mut [i16], _| out.fill(0), |_| {}, None)
                .ok()
                .and_then(|s| s.play().ok().map(|_| s)),
            cpal::SampleFormat::U16 => playback
                .build_output_stream(&cfg, |out: &mut [u16], _| out.fill(32768), |_| {}, None)
                .ok()
                .and_then(|s| s.play().ok().map(|_| s)),
            _ => None,
        };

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
            // IMPORTANT: Keep in-band FEC OFF in pure Music mode!
            // libopus FEC=1 forces CELT music down into SILK/Hybrid speech mode (LBRR),
            // introducing audible metallic distortion/warble on music.
            let _ = enc.set_inband_fec(false);
            let _ = enc.set_packet_loss_perc(0);
            let _ = enc.set_vbr(true);
            let _ = enc.set_vbr_constraint(false);
            Some(enc)
        };

        let frame_frames = quality.frame_frames.clamp(240, MAX_FRAME_FRAMES);
        let frame_samples = frame_frames * CHANNELS;
        let mut seq: u32 = 0;
        let mut frame = vec![0f32; frame_samples];
        let mut packet = [0u8; 2048];
        let mut arq_cache = ArqPacketCache::new();
        let mut cached_dest: Option<(String, std::net::SocketAddr)> = None;

        while running.load(Ordering::Relaxed) {
            // Service selective UDP ARQ retransmission requests immediately (non-blocking)
            if let Some((_, dest)) = cached_dest.as_ref() {
                if let Ok(mut q) = nack_queue.try_lock() {
                    while let Some((start_seq, count)) = q.pop_front() {
                        for offset in 0..count {
                            let req_seq = start_seq.wrapping_add(offset as u32);
                            if let Some(cached_pkt) = arq_cache.get(req_seq) {
                                let _ = socket.send_to(cached_pkt, *dest);
                            }
                        }
                    }
                }
            }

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
                        let limited = soft_limit(*s * gain);
                        *s = limited;
                        peak = peak.max(limited.abs());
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
                                arq_cache.store(seq, &packet[..total_len]);
                                if socket.send_to(&packet[..total_len], dest).is_ok() {
                                    tx_packets.fetch_add(1, Ordering::Relaxed);
                                }
                                seq = seq.wrapping_add(1);
                            }
                        }
                    }
                }
            } else {
                thread::sleep(Duration::from_millis(1));
            }
        }
        drop(_keepalive_stream);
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
        assert_eq!(studio.packet_loss_perc, 0);

        let ll = AudioQualityProfile::from_name(Some("low_latency"));
        assert_eq!(ll.frame_frames, 240);
        assert_eq!(ll.bitrate_bps, 384_000);
        assert_eq!(ll.packet_loss_perc, 0);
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
        assert!(s3 >= 32000, "expected soft-limited positive peak below full-scale, got {s3}");
        assert!(s3 < 32767, "expected soft-limit headroom under clipping, got {s3}");
        assert!(s4 <= -32000, "expected soft-limited negative peak above full-scale, got {s4}");
        assert!(s4 > -32767, "expected soft-limit headroom under clipping, got {s4}");
    }

    #[test]
    fn soft_limit_is_bit_exact_below_threshold_and_prevents_hard_clip() {
        assert_eq!(soft_limit(0.0), 0.0);
        assert_eq!(soft_limit(0.5), 0.5);
        assert_eq!(soft_limit(-0.89), -0.89);
        assert!(soft_limit(1.5) < 1.0 && soft_limit(1.5) > 0.90);
        assert!(soft_limit(-1.5) > -1.0 && soft_limit(-1.5) < -0.90);
    }

    #[test]
    fn hermite_resampler_keeps_continuous_phase_across_callbacks() {
        let rb = HeapRb::<f32>::new(48_000 * 2);
        let (mut prod, mut cons) = rb.split();
        let mut resampler = Stereo48kResampler::new(2, 44_100);

        let freq = 440.0f32;
        let mut phase = 0usize;
        for _ in 0..8 {
            let mut chunk = Vec::with_capacity(441 * 2);
            for _ in 0..441 {
                let s = (2.0 * std::f32::consts::PI * freq * (phase as f32) / 44_100.0).sin() * 0.5;
                chunk.push(s);
                chunk.push(s);
                phase += 1;
            }
            resampler.push_interleaved(&chunk, &mut prod);
        }

        let mut out = vec![0f32; cons.occupied_len()];
        let read = cons.pop_slice(&mut out);
        assert!(read > 7000, "expected ~80ms @ 48kHz stereo, got {read} samples");
        // Verify smooth waveform with zero callback-boundary clicks after warmup
        let mut max_step = 0.0f32;
        for f in 16..(read / 2) {
            let diff = (out[f * 2] - out[(f - 1) * 2]).abs();
            max_step = max_step.max(diff);
        }
        assert!(max_step < 0.08, "unexpected discontinuity in resampled sine wave: max_step={max_step}");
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
            enc.set_inband_fec(false).expect("disable inband fec for pure CELT music");
            enc.set_packet_loss_perc(p.packet_loss_perc).expect("set loss perc");
            enc.set_vbr(true).expect("set vbr");
            enc.set_vbr_constraint(false).expect("unconstrained vbr");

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

    #[test]
    fn arq_cache_stores_wraps_and_parses_nack() {
        let mut cache = ArqPacketCache::new();
        cache.store(10, &[1, 2, 3]);
        assert_eq!(cache.get(10), Some(&[1u8, 2, 3][..]));
        assert_eq!(cache.get(11), None);

        // Overwrite slot after full 64-packet wrap-around
        cache.store(10 + ARQ_CACHE_SLOTS as u32, &[9, 8, 7, 6]);
        assert_eq!(cache.get(10), None);
        assert_eq!(cache.get(10 + ARQ_CACHE_SLOTS as u32), Some(&[9u8, 8, 7, 6][..]));

        let mut nack = [0u8; 11];
        nack[0..2].copy_from_slice(&MAGIC.to_le_bytes());
        nack[2..6].copy_from_slice(&42u32.to_le_bytes());
        nack[6..8].copy_from_slice(&99u16.to_le_bytes()); // clamps to max 4
        nack[10] = FLAG_NACK;
        assert_eq!(parse_nack_packet(&nack), Some((42, 4)));
        nack[10] = FLAG_HELLO;
        assert_eq!(parse_nack_packet(&nack), None);
    }
}

//! The borrowed phone line itself: SIP registration, calls, and the audio path.
//!
//! `nativeVowifiConnectSip` turns the config vowifi.rs provisioned into a registered
//! [`VoWiFiSipConnection`] (rustpush's ims.rs — TLS straight to the carrier's P-CSCF, or
//! SIP inside an IKEv2/ESP tunnel to the ePDG). Kotlin's `VoWiFiLine` keeps one up for
//! as long as the line is switched on; `ImsBackend` in the launcher drives the calls on
//! it.
//!
//! ## The line's events skip the journal
//!
//! The line raises `Ringing`, `Open` and `Ended` on a channel ([`take_receiver`]). A
//! thread here turns each into a direct call on the Kotlin listener — `onRinging`,
//! `onOpen`, `onEnded`, and `onClosed` when the channel closes. They do NOT go through
//! the inbound queue `nativePollEvents` drains, on purpose: that queue holds events until
//! Kotlin polls, which can be long after the fact (a process that was starting up, a
//! poll loop that wasn't running), and a ring delivered late rings a call that is gone.
//!
//! A repeat `Open` for a call already open is the media path moving (an UPDATE or
//! re-INVITE with new SDP). That is handled here — the audio threads are rebuilt against
//! the new endpoint — and Kotlin is not told: to the person on the call nothing changed.
//!
//! ## Audio
//!
//! AMR-NB or AMR-WB over RTP, the only codecs ims.rs offers outside its tests. The
//! codec itself is NOT here: Kotlin encodes and decodes with the platform's own AMR
//! MediaCodec (`ImsAudio`), and this file moves storage-format frames (the `.amr` file
//! layout: one header byte, then the speech bits) between Kotlin and RTP. Two threads
//! per call do that — one reading RTP and depacketizing RFC 4867 payloads into frames
//! Kotlin reads, one packetizing the frames Kotlin writes. Keeping codecs and audio
//! devices out of the `.so` is deliberate: the last native audio pipeline (FaceTime's)
//! linked NDK media symbols above API 27 and stopped `libsmarttxt_ffi.so` loading on the
//! HIT slider at all (matrix-app 45f4678).
//!
//! Key presses go out as RFC 4733 telephone events. Mute sends AMR NO_DATA frames rather
//! than nothing, so RTP keeps flowing and no network times the call out for silence.
//!
//! ## Panics and drops
//!
//! ims.rs unwraps freely (a receive error, an SRTP packet that won't authenticate, a
//! call id it no longer knows). Every call into it here is either inside
//! [`block_on_timeout`] (which catches panics) or wrapped in `catch_unwind`, so a bad
//! packet costs that packet, not the process.
//!
//! The connection is only ever dropped on a plain thread — a JNI thread in
//! `nativeVowifiDestroySip`, or the event thread — never inside a tokio task: dropping it
//! tears down the ePDG tunnel, and ims.rs is explicit that its tasks must not run that
//! blocking teardown. Nothing here moves an `Arc` of it into `rt().spawn`.

use std::collections::{HashMap, VecDeque};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, Condvar, Mutex, Weak};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use once_cell::sync::OnceCell;
use rustpush::ims::{VoWiFiEvent, VoWiFiReceiver, VoWiFiSender, VoWiFiSipConnection, VoWiFiTelephoneEvent};

use crate::{block_on_timeout, err_json, init_logger, jstr, out};

static VM: OnceCell<JavaVM> = OnceCell::new();

/// Live lines by the handle Kotlin holds. In practice there is one; the map is so a
/// rebuilt line (new config) can come up before the old one is destroyed.
static LINES: Mutex<Option<HashMap<i64, Arc<Line>>>> = Mutex::new(None);
static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn line(handle: i64) -> Option<Arc<Line>> {
    LINES.lock().unwrap_or_else(|p| p.into_inner()).as_ref()?.get(&handle).cloned()
}

struct Line {
    conn: Arc<VoWiFiSipConnection>,
    calls: Mutex<HashMap<String, Arc<CallSlot>>>,
    listener: Arc<GlobalRef>,
}

/// One call's bridge-side state. Exists from the call's first sighting (placed here, or
/// rung in) until it ends, so mute can be set before the media starts — answering mutes
/// first, then accepts.
#[derive(Default)]
struct CallSlot {
    muted: Arc<AtomicBool>,
    opened: AtomicBool,
    media: Mutex<Option<Media>>,
}

impl Line {
    fn slot(&self, call_id: &str) -> Arc<CallSlot> {
        self.calls
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .entry(call_id.to_string())
            .or_default()
            .clone()
    }

    fn existing_slot(&self, call_id: &str) -> Option<Arc<CallSlot>> {
        self.calls.lock().unwrap_or_else(|p| p.into_inner()).get(call_id).cloned()
    }

    fn end_call(&self, call_id: &str) {
        let slot = self.calls.lock().unwrap_or_else(|p| p.into_inner()).remove(call_id);
        if let Some(slot) = slot {
            // Taken out first and closed after the lock is released: closing joins the
            // media threads, and a thread inside a listener callback can be waiting on
            // this very lock.
            let media = slot.media.lock().unwrap_or_else(|p| p.into_inner()).take();
            if let Some(media) = media {
                media.close();
            }
        }
    }

    fn end_all(&self) {
        let ids: Vec<String> = self.calls.lock().unwrap_or_else(|p| p.into_inner()).keys().cloned().collect();
        for id in ids {
            self.end_call(&id);
        }
    }
}

// ---- frame queues ------------------------------------------------------------------------

/// A small bounded hand-off between a media thread and Kotlin. Bounded so a stalled
/// reader costs latency only up to the cap (then the oldest frames go), never memory.
struct FrameQueue {
    frames: Mutex<VecDeque<Vec<u8>>>,
    ready: Condvar,
    closed: AtomicBool,
    cap: usize,
}

impl FrameQueue {
    fn new(cap: usize) -> Arc<Self> {
        Arc::new(Self { frames: Mutex::new(VecDeque::new()), ready: Condvar::new(), closed: AtomicBool::new(false), cap })
    }

    fn push(&self, frame: Vec<u8>) {
        let mut q = self.frames.lock().unwrap_or_else(|p| p.into_inner());
        while q.len() >= self.cap {
            q.pop_front();
        }
        q.push_back(frame);
        self.ready.notify_one();
    }

    fn pop(&self, timeout: Duration) -> Option<Vec<u8>> {
        let q = self.frames.lock().unwrap_or_else(|p| p.into_inner());
        let (mut q, _) = self
            .ready
            .wait_timeout_while(q, timeout, |q| q.is_empty() && !self.closed.load(Ordering::SeqCst))
            .unwrap_or_else(|p| p.into_inner());
        q.pop_front()
    }

    fn close(&self) {
        self.closed.store(true, Ordering::SeqCst);
        self.ready.notify_all();
    }
}

/// 200 ms each way: enough to ride out a GC pause on either side, short enough that a
/// backlog never turns into an audible delay.
const QUEUE_FRAMES: usize = 10;

// ---- AMR (RFC 4867) --------------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Debug)]
enum AmrKind {
    Nb,
    Wb,
}

/// Speech bits per frame type. NB 0–7 are the eight speech modes, 8 SID, 9–11 the EFR
/// SIDs; WB 0–8 speech, 9 SID, 14 speech-lost. 15 is NO_DATA in both. `None` is a frame
/// type the RFC reserves, which no sender should use and we refuse to guess the size of.
fn frame_bits(kind: AmrKind, ft: u8) -> Option<usize> {
    const NB: [i16; 16] = [95, 103, 118, 134, 148, 159, 204, 244, 39, 43, 38, 37, -1, -1, -1, 0];
    const WB: [i16; 16] = [132, 177, 253, 285, 317, 365, 397, 461, 477, 40, -1, -1, -1, -1, 0, 0];
    let bits = match kind {
        AmrKind::Nb => NB[(ft & 0x0f) as usize],
        AmrKind::Wb => WB[(ft & 0x0f) as usize],
    };
    (bits >= 0).then_some(bits as usize)
}

/// The NO_DATA storage frame (FT 15, Q 1): what mute sends.
const NO_DATA_FRAME: [u8; 1] = [(15 << 3) | (1 << 2)];

struct BitReader<'a> {
    data: &'a [u8],
    bit: usize,
}

impl<'a> BitReader<'a> {
    fn read(&mut self, n: usize) -> Option<u32> {
        let mut v = 0u32;
        for _ in 0..n {
            let byte = *self.data.get(self.bit / 8)?;
            let b = (byte >> (7 - (self.bit % 8))) & 1;
            v = (v << 1) | b as u32;
            self.bit += 1;
        }
        Some(v)
    }
}

#[derive(Default)]
struct BitWriter {
    out: Vec<u8>,
    bit: usize,
}

impl BitWriter {
    fn write(&mut self, value: u32, n: usize) {
        for i in (0..n).rev() {
            if self.bit % 8 == 0 {
                self.out.push(0);
            }
            if (value >> i) & 1 == 1 {
                let last = self.out.len() - 1;
                self.out[last] |= 1 << (7 - (self.bit % 8));
            }
            self.bit += 1;
        }
    }
}

/// An RTP payload → storage-format frames (header byte `FT<<3 | Q<<2`, then the speech
/// bits MSB-first, zero-padded to a byte). Malformed payloads yield what parsed before
/// the damage, never a panic.
fn depacketize(payload: &[u8], kind: AmrKind, octet_aligned: bool) -> Vec<Vec<u8>> {
    let mut frames = Vec::new();
    if octet_aligned {
        // CMR byte, then one ToC byte per frame (F bit set on all but the last).
        let mut pos = 1usize;
        let mut toc = Vec::new();
        loop {
            let Some(&t) = payload.get(pos) else { return frames };
            pos += 1;
            toc.push(((t >> 3) & 0x0f, (t >> 2) & 1));
            if t & 0x80 == 0 {
                break;
            }
        }
        for (ft, q) in toc {
            let Some(bits) = frame_bits(kind, ft) else { break };
            let len = bits.div_ceil(8);
            let Some(speech) = payload.get(pos..pos + len) else { break };
            pos += len;
            let mut f = Vec::with_capacity(1 + len);
            f.push((ft << 3) | (q << 2));
            f.extend_from_slice(speech);
            frames.push(f);
        }
    } else {
        // Bandwidth-efficient: 4-bit CMR, 6-bit ToC entries, speech bits back to back.
        let mut r = BitReader { data: payload, bit: 0 };
        if r.read(4).is_none() {
            return frames;
        }
        let mut toc = Vec::new();
        loop {
            let (Some(f), Some(ft), Some(q)) = (r.read(1), r.read(4), r.read(1)) else { return frames };
            toc.push((ft as u8, q as u8));
            if f == 0 {
                break;
            }
        }
        for (ft, q) in toc {
            let Some(bits) = frame_bits(kind, ft) else { break };
            let mut w = BitWriter::default();
            for _ in 0..bits {
                let Some(b) = r.read(1) else { return frames };
                w.write(b, 1);
            }
            let mut f = Vec::with_capacity(1 + w.out.len());
            f.push((ft << 3) | (q << 2));
            f.extend_from_slice(&w.out);
            frames.push(f);
        }
    }
    frames
}

/// One storage-format frame → an RTP payload carrying just that frame, CMR 15 (no mode
/// request: we never ask the far end to change rate).
fn packetize(frame: &[u8], kind: AmrKind, octet_aligned: bool) -> Option<Vec<u8>> {
    let header = *frame.first()?;
    let ft = (header >> 3) & 0x0f;
    let q = (header >> 2) & 1;
    let bits = frame_bits(kind, ft)?;
    let speech = frame.get(1..1 + bits.div_ceil(8))?;
    if octet_aligned {
        let mut p = Vec::with_capacity(2 + speech.len());
        p.push(0xF0);
        p.push((ft << 3) | (q << 2));
        p.extend_from_slice(speech);
        Some(p)
    } else {
        let mut w = BitWriter::default();
        w.write(15, 4);
        w.write(0, 1);
        w.write(ft as u32, 4);
        w.write(q as u32, 1);
        let mut r = BitReader { data: speech, bit: 0 };
        for _ in 0..bits {
            w.write(r.read(1)?, 1);
        }
        Some(w.out)
    }
}

/// What the negotiated codec is, for both the threads here and Kotlin's MediaCodec.
#[derive(Clone, Debug)]
struct MediaInfo {
    kind: AmrKind,
    octet_aligned: bool,
    clock_rate: u32,
    /// The highest mode the far end allows (its `mode-set`), else the codec's highest.
    mode: u8,
}

impl MediaInfo {
    fn from_codec(name: &str, clock_rate: u32, fmtp: &str) -> Result<Self, String> {
        let kind = match name.to_ascii_uppercase().as_str() {
            "AMR" => AmrKind::Nb,
            "AMR-WB" => AmrKind::Wb,
            other => return Err(format!("unsupported codec {other}")),
        };
        let params: HashMap<String, String> = fmtp
            .split(';')
            .filter_map(|p| p.trim().split_once('='))
            .map(|(k, v)| (k.trim().to_ascii_lowercase(), v.trim().to_string()))
            .collect();
        let max_mode = if kind == AmrKind::Nb { 7 } else { 8 };
        let mode = params
            .get("mode-set")
            .and_then(|s| s.split(',').filter_map(|m| m.trim().parse::<u8>().ok()).filter(|m| *m <= max_mode).max())
            .unwrap_or(max_mode);
        Ok(Self {
            kind,
            octet_aligned: params.get("octet-align").is_some_and(|v| v == "1"),
            clock_rate: if clock_rate == 0 { if kind == AmrKind::Nb { 8000 } else { 16000 } } else { clock_rate },
            mode,
        })
    }

    fn json(&self) -> serde_json::Value {
        serde_json::json!({
            "codec": if self.kind == AmrKind::Nb { "AMR" } else { "AMR-WB" },
            "sampleRate": if self.kind == AmrKind::Nb { 8000 } else { 16000 },
            "mode": self.mode,
        })
    }
}

// ---- media threads ----------------------------------------------------------------------

/// A held key, as the send thread reports it.
struct Key {
    code: u8,
    pressed: Instant,
    released: Option<Instant>,
}

/// One call's audio: the queues Kotlin reads and writes (which survive a media-path
/// restart, so Kotlin never notices one), and the two threads currently serving them.
struct Media {
    info: MediaInfo,
    downlink: Arc<FrameQueue>,
    uplink: Arc<FrameQueue>,
    key: Arc<Mutex<Option<Key>>>,
    running: Option<(Arc<AtomicBool>, Vec<JoinHandle<()>>)>,
}

impl Media {
    fn stop_threads(&mut self) {
        if let Some((stop, threads)) = self.running.take() {
            stop.store(true, Ordering::SeqCst);
            for t in threads {
                let _ = t.join();
            }
        }
    }

    fn close(mut self) {
        self.stop_threads();
        self.downlink.close();
        self.uplink.close();
    }
}

/// RTP timestamps for the send thread. They follow the wall clock in 20 ms slots, so a
/// stall on Kotlin's side reaches the far end as the gap it really was rather than as
/// audio squeezed together, and they only ever move forward.
struct RtpClock {
    started: Instant,
    base: u32,
    spf: u32,
    last: Option<u32>,
}

impl RtpClock {
    fn new(clock_rate: u32) -> Self {
        Self { started: Instant::now(), base: rand::random(), spf: (clock_rate / 50).max(1), last: None }
    }

    fn next(&mut self) -> u32 {
        let slot = (self.started.elapsed().as_millis() / 20) as u32;
        let mut ts = self.base.wrapping_add(slot.wrapping_mul(self.spf));
        if let Some(last) = self.last {
            let floor = last.wrapping_add(self.spf);
            if (ts.wrapping_sub(floor) as i32) < 0 {
                ts = floor;
            }
        }
        self.last = Some(ts);
        ts
    }

    /// Voice resumes after a tone, never overlapping it.
    fn skip_past(&mut self, ts: u32) {
        self.last = Some(ts);
    }
}

/// Telephone-event code for a key (RFC 4733 §3.2).
fn dtmf_code(digit: char) -> Option<u8> {
    match digit {
        '0'..='9' => Some(digit as u8 - b'0'),
        '*' => Some(10),
        '#' => Some(11),
        'A'..='D' => Some(12 + (digit as u8 - b'A')),
        _ => None,
    }
}

/// Shortest tone we send, however briefly the key was pressed: far ends commonly ignore
/// events under ~40 ms, and a keypad press can easily be shorter than that.
const MIN_TONE: Duration = Duration::from_millis(100);
/// How often a held tone is refreshed (RFC 4733 suggests 50 ms).
const TONE_REFRESH: Duration = Duration::from_millis(50);

fn start_threads(
    call_id: &str,
    listener: Arc<GlobalRef>,
    media: &mut Media,
    mut receiver: VoWiFiReceiver,
    mut sender: VoWiFiSender,
    muted: Arc<AtomicBool>,
) {
    let stop = Arc::new(AtomicBool::new(false));
    let info = media.info.clone();

    let rx_stop = stop.clone();
    let downlink = media.downlink.clone();
    let rx_info = info.clone();
    let rx_call = call_id.to_string();
    let rx_listener = listener.clone();
    let rx = std::thread::Builder::new().name("vowifi-rtp-rx".into()).spawn(move || {
        let mut failures = 0u32;
        while !rx_stop.load(Ordering::SeqCst) {
            match catch_unwind(AssertUnwindSafe(|| receiver.receive(Duration::from_millis(100)))) {
                Ok(Some(sample)) => {
                    failures = 0;
                    for f in depacketize(&sample.data, rx_info.kind, rx_info.octet_aligned) {
                        downlink.push(f);
                    }
                }
                Ok(None) => {}
                Err(_) => {
                    // A bad SRTP packet or a socket hiccup (logged by the panic hook).
                    // A run of them means the socket is gone for good.
                    failures += 1;
                    if failures >= 50 {
                        log::warn!("VoWiFi media: receive keeps failing — giving up on this call's audio");
                        if !rx_stop.load(Ordering::SeqCst) {
                            notify(&rx_listener, "onMediaFailed", &[&rx_call, "receive failed"]);
                        }
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(20));
                }
            }
        }
    });

    let tx_stop = stop.clone();
    let uplink = media.uplink.clone();
    let key = media.key.clone();
    let tx = std::thread::Builder::new().name("vowifi-rtp-tx".into()).spawn(move || {
        let mut clock = RtpClock::new(info.clock_rate);
        // The tone on the wire: (event code, its RTP timestamp, when it was last sent).
        let mut tone: Option<(u8, u32, Option<Instant>)> = None;
        while !tx_stop.load(Ordering::SeqCst) {
            let frame = uplink.pop(Duration::from_millis(20));

            let held = key.lock().unwrap_or_else(|p| p.into_inner()).as_ref().map(|k| (k.code, k.pressed, k.released));
            if let Some((code, pressed, released)) = held {
                let now = Instant::now();
                let event_ts = match tone {
                    Some((c, ts, _)) if c == code => ts,
                    _ => {
                        let ts = clock.next();
                        tone = Some((code, ts, None));
                        ts
                    }
                };
                let held_for = now.duration_since(pressed);
                let duration = ((held_for.as_millis() as u64 * info.clock_rate as u64) / 1000).clamp(1, u16::MAX as u64) as u16;
                if released.is_some() && held_for >= MIN_TONE {
                    // The end packet goes out three times (RFC 4733 §2.5.1.4): it is the
                    // one that matters, and RTP does not retransmit.
                    for _ in 0..3 {
                        let ev = VoWiFiTelephoneEvent { event: code, end: true, volume: 10, duration, timestamp: event_ts };
                        let _ = catch_unwind(AssertUnwindSafe(|| sender.send_event(&ev)));
                    }
                    key.lock().unwrap_or_else(|p| p.into_inner()).take();
                    tone = None;
                    clock.skip_past(event_ts.wrapping_add(duration as u32));
                } else if let Some((_, _, sent)) = tone.as_mut() {
                    if sent.map_or(true, |at| now.duration_since(at) >= TONE_REFRESH) {
                        *sent = Some(now);
                        let ev = VoWiFiTelephoneEvent { event: code, end: false, volume: 10, duration, timestamp: event_ts };
                        let _ = catch_unwind(AssertUnwindSafe(|| sender.send_event(&ev)));
                    }
                }
                // Voice frames are dropped while a tone plays.
                continue;
            }

            let Some(frame) = frame else { continue };
            let frame: &[u8] = if muted.load(Ordering::SeqCst) { &NO_DATA_FRAME } else { &frame };
            let Some(payload) = packetize(frame, info.kind, info.octet_aligned) else { continue };
            let ts = clock.next();
            let _ = catch_unwind(AssertUnwindSafe(|| sender.send_frame(&payload, ts)));
        }
    });

    let threads = [rx, tx].into_iter().filter_map(|t| t.ok()).collect();
    media.running = Some((stop, threads));
}

/// Create the receiver and sender for a call. They panic in ims.rs when the call is
/// unknown or has no negotiated media; that comes back as an error here.
fn media_endpoints(line: &Line, call_id: &str) -> Result<(VoWiFiReceiver, VoWiFiSender), String> {
    block_on_timeout(10, "starting the call's audio timed out", async {
        let receiver = line.conn.create_receiver(call_id).await;
        let sender = line.conn.create_sender(call_id).await;
        Ok((receiver, sender))
    })
}

fn start_media(line: &Line, call_id: &str) -> Result<MediaInfo, String> {
    let slot = line.existing_slot(call_id).ok_or("that call has ended")?;
    let mut media = slot.media.lock().unwrap_or_else(|p| p.into_inner());
    if let Some(m) = media.as_ref() {
        return Ok(m.info.clone());
    }
    let (receiver, sender) = media_endpoints(line, call_id)?;
    let info = MediaInfo::from_codec(&receiver.media_codec.name, receiver.media_codec.clock_rate, &receiver.media_codec.fmtp)?;
    log::info!("VoWiFi media: {:?}, octet-aligned {}, mode {}", info.kind, info.octet_aligned, info.mode);
    let mut m = Media {
        info: info.clone(),
        downlink: FrameQueue::new(QUEUE_FRAMES),
        uplink: FrameQueue::new(QUEUE_FRAMES),
        key: Arc::new(Mutex::new(None)),
        running: None,
    };
    start_threads(call_id, line.listener.clone(), &mut m, receiver, sender, slot.muted.clone());
    *media = Some(m);
    Ok(info)
}

/// The media path moved (a repeat `Open`): same queues, new endpoints.
fn restart_media(line: &Line, call_id: &str) {
    let Some(slot) = line.existing_slot(call_id) else { return };
    let mut media = slot.media.lock().unwrap_or_else(|p| p.into_inner());
    let Some(m) = media.as_mut() else { return };
    m.stop_threads();
    match media_endpoints(line, call_id) {
        Ok((receiver, sender)) => {
            log::info!("VoWiFi media: path moved — audio restarted");
            start_threads(call_id, line.listener.clone(), m, receiver, sender, slot.muted.clone());
        }
        Err(e) => {
            log::warn!("VoWiFi media: restart after the path moved failed ({e})");
            drop(media);
            notify(&line.listener, "onMediaFailed", &[call_id, &e]);
        }
    }
}

// ---- events -----------------------------------------------------------------------------

/// Call a `(String…)V` method on the Kotlin listener from any thread. Attaches the
/// thread for good (these are long-lived), frees its local refs every call, and never
/// lets a Kotlin exception escape into the next JNI call.
fn notify(listener: &GlobalRef, method: &str, args: &[&str]) {
    let Some(vm) = VM.get() else { return };
    let mut env = match vm.attach_current_thread_permanently() {
        Ok(e) => e,
        Err(e) => {
            log::warn!("VoWiFi: couldn't attach to the JVM for {method}: {e}");
            return;
        }
    };
    let sig = format!("({})V", "Ljava/lang/String;".repeat(args.len()));
    let result = env.with_local_frame(8, |env| -> jni::errors::Result<()> {
        let mut objs: Vec<JObject> = Vec::with_capacity(args.len());
        for a in args {
            objs.push(JObject::from(env.new_string(a)?));
        }
        let vals: Vec<JValue> = objs.iter().map(JValue::Object).collect();
        let _ = env.call_method(listener, method, sig.as_str(), &vals);
        if env.exception_check()? {
            let _ = env.exception_describe();
            env.exception_clear()?;
        }
        Ok(())
    });
    if let Err(e) = result {
        log::warn!("VoWiFi: listener.{method} failed: {e}");
    }
}

fn spawn_events(rx: std::sync::mpsc::Receiver<VoWiFiEvent>, line: Weak<Line>, listener: Arc<GlobalRef>) {
    let spawned = std::thread::Builder::new().name("vowifi-events".into()).spawn(move || {
        while let Ok(event) = rx.recv() {
            match event {
                VoWiFiEvent::Ringing { call_id, incoming_uri } => {
                    if let Some(l) = line.upgrade() {
                        l.slot(&call_id);
                    }
                    log::info!("VoWiFi: ringing");
                    notify(&listener, "onRinging", &[&call_id, &incoming_uri]);
                }
                VoWiFiEvent::Open { call_id } => {
                    let first = match line.upgrade() {
                        Some(l) => !l.slot(&call_id).opened.swap(true, Ordering::SeqCst),
                        None => true,
                    };
                    if first {
                        log::info!("VoWiFi: call open");
                        notify(&listener, "onOpen", &[&call_id]);
                    } else if let Some(l) = line.upgrade() {
                        restart_media(&l, &call_id);
                    }
                }
                VoWiFiEvent::Ended { call_id } => {
                    if let Some(l) = line.upgrade() {
                        l.end_call(&call_id);
                    }
                    log::info!("VoWiFi: call ended");
                    notify(&listener, "onEnded", &[&call_id]);
                }
            }
        }
        // The connection is gone (destroyed, so its sender was dropped). Every call on
        // it went with it.
        if let Some(l) = line.upgrade() {
            l.end_all();
        }
        log::info!("VoWiFi: line closed");
        notify(&listener, "onClosed", &[]);
    });
    if let Err(e) = spawned {
        log::error!("VoWiFi: couldn't start the event thread: {e}");
    }
}

/// End every line: logout.
pub(crate) fn destroy_all() {
    let lines: Vec<Arc<Line>> = LINES
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .take()
        .map(|m| m.into_values().collect())
        .unwrap_or_default();
    for l in lines {
        l.end_all();
    }
}

// ---- JNI --------------------------------------------------------------------------------

/// Register the line. `config` is the sealed config from `nativeVowifiActivate` /
/// `nativeVowifiReactivate`; `listener` is the Kotlin `ImsLineListener`.
/// `{"handle":N}` or `{"error":"…"}`. Blocks for the registration (seconds; longer on an
/// ePDG carrier, which brings up the IKEv2 tunnel first).
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiConnectSip<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    config: JString<'l>,
    listener: JObject<'l>,
) -> jstring {
    init_logger();
    if VM.get().is_none() {
        match env.get_java_vm() {
            Ok(vm) => {
                let _ = VM.set(vm);
            }
            Err(e) => return out(&mut env, err_json(format!("no JVM: {e}"))),
        }
    }
    let sealed = jstr(&mut env, &config);
    let listener = match env.new_global_ref(listener) {
        Ok(l) => Arc::new(l),
        Err(e) => return out(&mut env, err_json(format!("listener: {e}"))),
    };
    // Caught: unsealing goes through the keystore, which panics if nativeInit hasn't
    // set it up yet, and a panic must never unwind across this JNI boundary.
    let config = match catch_unwind(|| crate::vowifi::unseal_config(&sealed)) {
        Ok(Ok(c)) => c,
        Ok(Err(e)) => return out(&mut env, err_json(e)),
        Err(_) => return out(&mut env, err_json("Smart Txt isn't initialised yet")),
    };
    let conn = match block_on_timeout(90, "registering the line timed out", async move {
        VoWiFiSipConnection::new(config).await.map_err(|e| format!("{e}"))
    }) {
        Ok(c) => c,
        Err(e) => {
            log::warn!("VoWiFi: line registration failed: {e}");
            return out(&mut env, err_json(e));
        }
    };
    let rx = match catch_unwind(AssertUnwindSafe(|| conn.take_receiver())) {
        Ok(rx) => rx,
        Err(_) => return out(&mut env, err_json("the line's events were already taken")),
    };
    let line = Arc::new(Line { conn, calls: Mutex::new(HashMap::new()), listener: listener.clone() });
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
    LINES.lock().unwrap_or_else(|p| p.into_inner()).get_or_insert_with(HashMap::new).insert(handle, line.clone());
    spawn_events(rx, Arc::downgrade(&line), listener);
    log::info!("VoWiFi: line registered (handle {handle})");
    out(&mut env, serde_json::json!({ "handle": handle }).to_string())
}

/// Tear the line down. Its event thread reports `onClosed` once the connection is gone.
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiDestroySip<'l>(
    _env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
) {
    let line = LINES.lock().unwrap_or_else(|p| p.into_inner()).as_mut().and_then(|m| m.remove(&handle));
    if let Some(line) = line {
        line.end_all();
        log::info!("VoWiFi: line {handle} destroyed");
        // Dropped here, on this JNI thread (see the module doc), unless the event thread
        // is holding it for a moment, in which case it drops there.
        drop(line);
    }
}

/// Call `number` (digits, optionally a leading `+`). `{"callId":"…"}` or `{"error":"…"}`.
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiPlaceCall<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    number: JString<'l>,
) -> jstring {
    let number = jstr(&mut env, &number);
    let digits: String = number
        .chars()
        .enumerate()
        .filter(|(i, c)| c.is_ascii_digit() || (*i == 0 && *c == '+'))
        .map(|(_, c)| c)
        .collect();
    if digits.trim_start_matches('+').is_empty() {
        return out(&mut env, err_json("no number to call"));
    }
    let Some(line) = line(handle) else {
        return out(&mut env, err_json("the line is down"));
    };
    let callee = format!("tel:{digits}");
    let r = block_on_timeout(30, "placing the call timed out", async {
        line.conn.start_call(&callee).await.map(|d| d.id().call_id.to_string()).map_err(|e| format!("{e}"))
    });
    out(&mut env, match r {
        Ok(call_id) => {
            line.slot(&call_id);
            serde_json::json!({ "callId": call_id }).to_string()
        }
        Err(e) => err_json(e),
    })
}

#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiAccept<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    call_id: JString<'l>,
) -> jboolean {
    let call_id = jstr(&mut env, &call_id);
    let Some(line) = line(handle) else { return JNI_FALSE };
    match block_on_timeout(10, "answering timed out", async {
        line.conn.accept(&call_id).await;
        Ok(())
    }) {
        Ok(()) => JNI_TRUE,
        Err(e) => {
            log::warn!("VoWiFi: accept failed: {e}");
            JNI_FALSE
        }
    }
}

/// End a call, whatever stage it is at. For a call still ringing in, ims.rs has nothing
/// it can send, so the caller hears it ring until they give up; the call is gone here
/// all the same.
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiHangUp<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    call_id: JString<'l>,
) {
    let call_id = jstr(&mut env, &call_id);
    let Some(line) = line(handle) else { return };
    if let Some(slot) = line.existing_slot(&call_id) {
        let media = slot.media.lock().unwrap_or_else(|p| p.into_inner()).take();
        if let Some(media) = media {
            media.close();
        }
    }
    if let Err(e) = block_on_timeout(10, "hanging up timed out", async {
        line.conn.hang_up(&call_id).await;
        Ok(())
    }) {
        log::warn!("VoWiFi: hang up: {e}");
    }
}

/// Start the call's audio once it is open. `{"codec":"AMR"|"AMR-WB","sampleRate":N,
/// "mode":N}` for Kotlin's MediaCodec, or `{"error":"…"}` (which fails the call).
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiStartMedia<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    call_id: JString<'l>,
) -> jstring {
    let call_id = jstr(&mut env, &call_id);
    let Some(line) = line(handle) else {
        return out(&mut env, err_json("the line is down"));
    };
    out(&mut env, match start_media(&line, &call_id) {
        Ok(info) => info.json().to_string(),
        Err(e) => {
            log::warn!("VoWiFi media: couldn't start ({e})");
            err_json(e)
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiSetMuted<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    call_id: JString<'l>,
    muted: jboolean,
) {
    let call_id = jstr(&mut env, &call_id);
    // An existing call only: a late mute must not bring back a call that has ended.
    if let Some(slot) = line(handle).and_then(|l| l.existing_slot(&call_id)) {
        slot.muted.store(muted != JNI_FALSE, Ordering::SeqCst);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiKeyDown<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    call_id: JString<'l>,
    digit: jint,
) {
    let call_id = jstr(&mut env, &call_id);
    let Some(code) = char::from_u32(digit as u32).and_then(dtmf_code) else { return };
    let Some(slot) = line(handle).and_then(|l| l.existing_slot(&call_id)) else { return };
    let media = slot.media.lock().unwrap_or_else(|p| p.into_inner());
    if let Some(m) = media.as_ref() {
        *m.key.lock().unwrap_or_else(|p| p.into_inner()) = Some(Key { code, pressed: Instant::now(), released: None });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiKeyUp<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    call_id: JString<'l>,
) {
    let call_id = jstr(&mut env, &call_id);
    let Some(slot) = line(handle).and_then(|l| l.existing_slot(&call_id)) else { return };
    let media = slot.media.lock().unwrap_or_else(|p| p.into_inner());
    if let Some(m) = media.as_ref() {
        if let Some(k) = m.key.lock().unwrap_or_else(|p| p.into_inner()).as_mut() {
            k.released.get_or_insert_with(Instant::now);
        }
    }
}

/// The next received frame (storage format), or null after `timeout_ms` with nothing —
/// and at once when the call or its audio is gone.
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiReadFrame<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    call_id: JString<'l>,
    timeout_ms: jint,
) -> jbyteArray {
    let call_id = jstr(&mut env, &call_id);
    let queue = line(handle)
        .and_then(|l| l.existing_slot(&call_id))
        .and_then(|s| s.media.lock().unwrap_or_else(|p| p.into_inner()).as_ref().map(|m| m.downlink.clone()));
    let Some(queue) = queue else { return std::ptr::null_mut() };
    match queue.pop(Duration::from_millis(timeout_ms.max(0) as u64)) {
        Some(frame) => env.byte_array_from_slice(&frame).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// One encoded frame (storage format) to send.
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiWriteFrame<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    call_id: JString<'l>,
    frame: JByteArray<'l>,
) {
    let call_id = jstr(&mut env, &call_id);
    let Ok(bytes) = env.convert_byte_array(&frame) else { return };
    let queue = line(handle)
        .and_then(|l| l.existing_slot(&call_id))
        .and_then(|s| s.media.lock().unwrap_or_else(|p| p.into_inner()).as_ref().map(|m| m.uplink.clone()));
    if let Some(q) = queue {
        q.push(bytes);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A WB mode-8 frame: header byte then 477 bits (60 bytes, last one padded).
    fn wb_frame() -> Vec<u8> {
        let mut f = vec![(8 << 3) | (1 << 2)];
        f.extend((0..60u32).map(|i| (i * 37 + 11) as u8));
        f[60] &= 0xF8; // 477 bits = 59 bytes + 5 bits: zero the 3 padding bits
        f
    }

    #[test]
    fn octet_aligned_round_trips() {
        let f = wb_frame();
        let p = packetize(&f, AmrKind::Wb, true).unwrap();
        assert_eq!(p[0], 0xF0);
        assert_eq!(depacketize(&p, AmrKind::Wb, true), vec![f]);
    }

    #[test]
    fn bandwidth_efficient_round_trips() {
        let f = wb_frame();
        let p = packetize(&f, AmrKind::Wb, false).unwrap();
        // 4 + 6 header bits + 477 speech bits = 487 bits = 61 bytes.
        assert_eq!(p.len(), 61);
        assert_eq!(depacketize(&p, AmrKind::Wb, false), vec![f]);
    }

    #[test]
    fn no_data_survives_both_formats() {
        for octet in [true, false] {
            let p = packetize(&NO_DATA_FRAME, AmrKind::Nb, octet).unwrap();
            assert_eq!(depacketize(&p, AmrKind::Nb, octet), vec![NO_DATA_FRAME.to_vec()]);
        }
    }

    #[test]
    fn truncated_payload_yields_nothing_rather_than_panicking() {
        let p = packetize(&wb_frame(), AmrKind::Wb, true).unwrap();
        assert!(depacketize(&p[..10], AmrKind::Wb, true).is_empty());
        assert!(depacketize(&[], AmrKind::Wb, false).is_empty());
    }

    #[test]
    fn mode_set_caps_the_mode() {
        let i = MediaInfo::from_codec("AMR-WB", 16000, "mode-set=0,1,2; octet-align=1").unwrap();
        assert_eq!((i.kind, i.mode, i.octet_aligned), (AmrKind::Wb, 2, true));
        let i = MediaInfo::from_codec("AMR", 8000, "").unwrap();
        assert_eq!((i.kind, i.mode, i.octet_aligned), (AmrKind::Nb, 7, false));
        assert!(MediaInfo::from_codec("EVS", 16000, "").is_err());
    }
}

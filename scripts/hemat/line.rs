//! Added by PlainApp Hemat (scripts/hemat/patch_core.py): the shared screen on a slow line, without lag.
//!
//! What the line cannot carry used to pile up: half a megabyte in the system's own buffer and 32 pictures here,
//! which on a line of 1 Mbit/s are five seconds. Now
//! - only a few kilobytes wait in the system (`keep_short`), the rest waits here, where it can still be left out;
//! - as soon as pictures wait, here or in the network (`Network`), the phone is told what the line carries,
//!   and its encoder follows;
//! - a picture that comes too late is left out, with all that build on it, and a new complete one is asked for;
//! - sound that comes too late is left out as well, so that it stays with the pictures;
//! - the viewer's fingers do not wait for a picture that is being sent.
use super::runtime::{self, Channel};
use crate::server::ServerState;
use futures_util::{SinkExt, StreamExt};
use plain_libs::protocols::websocket::{Message, WebSocket};
use plain_libs::serde_json::json;
use plain_rs::features::access_error::AccessErrorCode;
use plain_rs::features::services::{auth_error::AuthErrorCode, sessions};
use plain_rs::infrastructure::{
    events::WsEvent, graphql_error::GraphqlErrorCode, protocols::websocket as wire,
};
use std::{
    collections::VecDeque,
    net::SocketAddr,
    sync::Mutex,
    time::{Duration, Instant},
};
use tokio::sync::{broadcast, watch};

/// So much may wait in the system for the line: at 1 Mbit/s an eighth of a second.
const WAITING_THERE: u32 = 16 * 1024;
/// Pictures wait this long, here or in the network: the line is full.
const FULL: Duration = Duration::from_millis(120);
/// Older ones are left out.
const LATE: Duration = Duration::from_millis(500);
/// So much of the past counts.
const WINDOW: Duration = Duration::from_millis(1000);
const TELL_EVERY: Duration = Duration::from_millis(400);
const ASK_EVERY: Duration = Duration::from_millis(700);
/// A complete picture may take a while on a slow line.
const SENDING: Duration = Duration::from_secs(20);
/// To the phone: the line was not full, the way there is a longer one now.
const LONGER: u64 = 0;

/// The viewer's connection, as the system knows it.
#[derive(Clone, Copy, Debug)]
struct Socket(i32);

/// What the system knows about the way to the viewer.
#[derive(Clone, Copy, Debug)]
struct Way {
    /// There and back.
    takes: Duration,
    /// Nothing is on its way.
    idle: bool,
    /// The bytes that arrived, ever. Kernels before 4.1 do not count them.
    arrived: Option<u64>,
}

/// Connections that were let in a moment ago, by the viewer's id.
static JOINING: Mutex<Vec<(String, Socket)>> = Mutex::new(vec![]);

/// Finds the viewer's connection among this process's, by its address, and keeps short what waits there.
pub(super) fn keep_short(client: &str, viewer: SocketAddr) {
    let Some(socket) = Socket::of(viewer) else {
        return;
    };
    socket.keep_short();
    let mut joining = JOINING.lock().unwrap();
    joining.retain(|j| j.0 != client);
    if joining.len() > 32 {
        joining.remove(0);
    }
    joining.push((client.to_owned(), socket));
}

fn joined(client: &str) -> Option<Socket> {
    let mut joining = JOINING.lock().unwrap();
    let at = joining.iter().position(|j| j.0 == client)?;
    Some(joining.swap_remove(at).1)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod system {
    //! Asked of the system itself: another package here would be a change of Cargo.lock.
    use super::*;
    use std::net::IpAddr;
    unsafe extern "C" {
        fn getpeername(socket: i32, address: *mut u8, size: *mut u32) -> i32;
        fn setsockopt(socket: i32, level: i32, name: i32, value: *const u32, size: u32) -> i32;
        fn getsockopt(socket: i32, level: i32, name: i32, value: *mut u8, size: *mut u32) -> i32;
    }
    const TCP: i32 = 6;
    const NODELAY: i32 = 1;
    const INFO: i32 = 11;
    const NOTSENT_LOWAT: i32 = 25;

    impl Socket {
        pub(super) fn of(viewer: SocketAddr) -> Option<Self> {
            let viewer = (viewer.ip().to_canonical(), viewer.port());
            std::fs::read_dir("/proc/self/fd")
                .ok()?
                .flatten()
                .filter_map(|e| e.file_name().to_str()?.parse::<i32>().ok())
                .find(|fd| {
                    let mut address = [0u8; 128];
                    let mut size = address.len() as u32;
                    // SAFETY: `address` has room for every kind of address (sockaddr_storage); what is no
                    // socket, or none any more, only gives an error.
                    let known = unsafe { getpeername(*fd, address.as_mut_ptr(), &mut size) };
                    known == 0 && peer(&address) == Some(viewer)
                })
                .map(Socket)
        }

        pub(super) fn keep_short(self) {
            let one: u32 = 1;
            // SAFETY: both options are 32-bit numbers.
            if unsafe { setsockopt(self.0, TCP, NODELAY, &one, 4) } != 0 {
                log::warn!("Screen mirror nodelay: {}", std::io::Error::last_os_error());
            }
            if unsafe { setsockopt(self.0, TCP, NOTSENT_LOWAT, &WAITING_THERE, 4) } != 0 {
                log::warn!("Screen mirror connection: {}", std::io::Error::last_os_error());
            }
        }

        pub(super) fn way(self) -> Option<Way> {
            let mut info = [0u8; 256];
            let mut size = info.len() as u32;
            // SAFETY: the system writes no more than `size` bytes and says how many there were (struct tcp_info,
            // which grew with the kernels: one of 4.4 gives 144).
            if unsafe { getsockopt(self.0, TCP, INFO, info.as_mut_ptr(), &mut size) } != 0 || size < 72 {
                return None;
            }
            let number = |at: usize| u32::from_ne_bytes(info[at..at + 4].try_into().unwrap());
            Some(Way {
                takes: Duration::from_micros(number(68).into()),
                idle: number(24) == 0,
                arrived: (size >= 128).then(|| u64::from_ne_bytes(info[120..128].try_into().unwrap())),
            })
        }
    }

    /// A sockaddr_in or sockaddr_in6.
    fn peer(address: &[u8; 128]) -> Option<(IpAddr, u16)> {
        let port = u16::from_be_bytes([address[2], address[3]]);
        let ip = match u16::from_ne_bytes([address[0], address[1]]) {
            2 => IpAddr::from(<[u8; 4]>::try_from(&address[4..8]).unwrap()),
            10 => IpAddr::from(<[u8; 16]>::try_from(&address[8..24]).unwrap()),
            _ => return None,
        };
        Some((ip.to_canonical(), port))
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
impl Socket {
    fn of(_: SocketAddr) -> Option<Self> {
        None
    }
    fn keep_short(self) {}
    fn way(self) -> Option<Way> {
        None
    }
}

/// The header of a picture (VideoPacket.kt): is it complete by itself, and when was it taken, in microseconds.
fn picture(packet: &[u8]) -> Option<(bool, i64)> {
    (packet.len() >= 14 && packet[0] == 0x56 && packet[1] & 4 == 0).then(|| {
        (
            packet[1] & 1 != 0,
            i64::from_be_bytes(packet[6..14].try_into().unwrap()),
        )
    })
}

/// When a piece of sound was taken, in microseconds of sound since its encoder began.
fn sound(packet: &[u8]) -> Option<i64> {
    (packet.len() >= 14 && packet[0] == 0x56 && packet[1] & 4 != 0)
        .then(|| i64::from_be_bytes(packet[6..14].try_into().unwrap()))
}

/// The sound for a viewer. Its clock counts samples, so it has nothing to do with that of the pictures.
#[derive(Default)]
struct Sound {
    /// The clock of the sound against this one, at its smallest.
    soonest: Option<i64>,
    last: i64,
    /// Since when all of it is late.
    late: Option<Instant>,
}

impl Sound {
    /// Too late to be heard. `here` is the time in microseconds.
    fn late(&mut self, taken: i64, here: i64, now: Instant) -> bool {
        // the encoder began anew
        if taken < self.last {
            *self = Self::default();
        }
        self.last = taken;
        let took = here - taken;
        let soonest = self.soonest.map_or(took, |s| s.min(took));
        self.soonest = Some(soonest);
        if took - soonest <= LATE.as_micros() as i64 {
            self.late = None;
            return false;
        }
        // What waits is gone at once when it is left out. If it is late for longer than that, then samples got
        // lost on the phone and its clock is behind for good.
        if now.duration_since(*self.late.get_or_insert(now)) < WINDOW {
            return true;
        }
        self.soonest = Some(took);
        self.late = None;
        false
    }
}

/// What was sent to a viewer, and what the system knows about it.
struct Network {
    sent: VecDeque<(Instant, usize)>,
    /// How many bytes had arrived, and when.
    arrived: VecDeque<(Instant, u64)>,
    /// The way there and back at its shortest.
    shortest: Duration,
    full: Option<Full>,
}

/// The phone was told that the network is full.
#[derive(Clone, Copy)]
struct Full {
    since: Instant,
    /// When it was told last, the way there and back then, and what it was told.
    told: (Instant, Duration, u64),
    /// The longest that this way was since.
    longest: Duration,
    /// Since when it is about as long as this, though less is sent.
    steady: Option<(Instant, Duration)>,
}

/// One viewer's line.
struct Line {
    start: Instant,
    /// The clock of the pictures against this one, at its smallest: how long one takes that waits for nothing.
    soonest: Option<i64>,
    last: i64,
    broken: bool,
    sound: Sound,
    network: Network,
    told: Option<Instant>,
    asked: Option<Instant>,
}

fn rate(bytes: u64, took: Duration) -> u64 {
    (bytes as f64 * 8.0 / took.as_secs_f64()) as u64
}

/// What has to be done about a picture.
#[derive(Debug, PartialEq)]
enum Verdict {
    Send,
    /// Send it, and tell the phone that the line carries so many bits a second, or LONGER.
    SendAndTell(u64),
    LeaveOut,
    /// Leave it out, and ask for a complete one.
    LeaveOutAndAsk(u64),
}

impl Network {
    fn new() -> Self {
        Self {
            sent: VecDeque::new(),
            arrived: VecDeque::new(),
            shortest: Duration::MAX,
            full: None,
        }
    }

    /// Bits a second that were sent of late.
    fn sends(&self, now: Instant) -> u64 {
        let Some(&(first, _)) = self.sent.front() else {
            return 0;
        };
        rate(self.sent.iter().map(|s| s.1 as u64).sum(), now.duration_since(first).max(Duration::from_millis(100)))
    }

    /// Bits a second that arrived in the best part of the last 600 ms: while something waits, that is what the line
    /// carries, and the rest of the time may have been before it did.
    fn carries(&self, now: Instant) -> u64 {
        let a: Vec<_> = self.arrived.iter().filter(|a| now.duration_since(a.0) <= Duration::from_millis(600)).collect();
        let took = |i: usize, j: usize| a[j].0.duration_since(a[i].0);
        let (mut best, mut j) = (0, 0);
        for i in 0..a.len() {
            while j < a.len() && took(i, j) < Duration::from_millis(250) {
                j += 1;
            }
            if j == a.len() {
                break;
            }
            best = best.max(rate(a[j].1 - a[i].1, took(i, j)));
        }
        if best == 0 && a.len() > 1 && took(0, a.len() - 1) >= Duration::from_millis(90) {
            best = rate(a[a.len() - 1].1 - a[0].1, took(0, a.len() - 1));
        }
        if best == 0 { self.sends(now).max(1) } else { best }
    }

    fn look(&mut self, way: Option<Way>, now: Instant) {
        let old = |t: Instant| now.duration_since(t) > WINDOW;
        while self.sent.front().is_some_and(|s| old(s.0)) {
            self.sent.pop_front();
        }
        while self.arrived.front().is_some_and(|a| old(a.0)) {
            self.arrived.pop_front();
        }
        let Some(way) = way else { return };
        if let Some(bytes) = way.arrived {
            // The time until the first of them arrives says nothing about how many the line carries.
            if way.idle || self.arrived.len() == 1 && self.arrived[0].1 == bytes {
                self.arrived.clear();
            }
            self.arrived.push_back((now, bytes));
        }
        self.shortest = self.shortest.min(way.takes);
    }

    /// Pictures wait in the network when the way there and back takes longer than it could. What to tell the phone?
    fn tell(&mut self, way: Way, now: Instant) -> Option<u64> {
        let more = way.takes - self.shortest;
        let sends = self.sends(now);
        if more <= FULL {
            self.full = None;
            return None;
        }
        let Some(mut full) = self.full else {
            // It is not full of the few bytes of a still screen: then it is a longer way, or others fill it.
            if sends < 200_000 {
                return None;
            }
            let bits = self.carries(now);
            self.full = Some(Full { since: now, told: (now, way.takes, bits), longest: way.takes, steady: None });
            return Some(bits);
        };
        // Longer and longer: that was not enough.
        if way.takes > full.told.1 + FULL / 2 && now.duration_since(full.told.0) >= TELL_EVERY {
            let bits = self.carries(now);
            self.full = Some(Full { told: (now, way.takes, bits), longest: way.takes, steady: None, ..full });
            return Some(bits);
        }
        full.longest = full.longest.max(way.takes);
        let less = sends <= full.told.2 * 8 / 10;
        full.steady = less.then(|| {
            full.steady.filter(|s| s.1.abs_diff(way.takes) <= FULL / 3).unwrap_or((now, way.takes))
        });
        let since = now.duration_since(full.since);
        if since >= WINDOW * 3 / 2 && full.steady.is_some_and(|s| now.duration_since(s.0) >= WINDOW * 6 / 10) {
            // If that were a queue it would get shorter. It is another way, through a relay for example; and if it
            // was longer still, then there was a queue as well.
            let queue = full.longest - way.takes > FULL / 2;
            (self.full, self.shortest) = (None, way.takes);
            return (!queue).then_some(LONGER);
        }
        self.full = (since < WINDOW * 3).then_some(full);
        None
    }
}

impl Line {
    fn new() -> Self {
        Self {
            start: Instant::now(),
            soonest: None,
            last: 0,
            broken: false,
            sound: Sound::default(),
            network: Network::new(),
            told: None,
            asked: None,
        }
    }

    /// How long this picture has waited on its way here.
    fn waited(&mut self, taken: i64, now: Instant) -> Duration {
        let here = now.duration_since(self.start).as_micros() as i64;
        // the encoder began anew, with another clock
        if taken < self.last - 1_000_000 {
            self.soonest = None;
        }
        self.last = taken;
        let took = here - taken;
        let soonest = self.soonest.map_or(took, |s| s.min(took));
        self.soonest = Some(soonest);
        Duration::from_micros((took - soonest) as u64)
    }

    fn verdict(&mut self, packet: &[u8], now: Instant, way: Option<Way>) -> Verdict {
        if let Some(taken) = sound(packet) {
            let here = now.duration_since(self.start).as_micros() as i64;
            return if self.sound.late(taken, here, now) { Verdict::LeaveOut } else { Verdict::Send };
        }
        let Some((whole, taken)) = picture(packet) else {
            return Verdict::Send;
        };
        let waited = self.waited(taken, now);
        self.network.look(way, now);
        let there = way.and_then(|way| self.network.tell(way, now));
        if whole {
            self.broken = false;
        }
        let due = |last: Option<Instant>, every| last.is_none_or(|t| now.duration_since(t) >= every);
        if self.broken || waited > LATE && !whole {
            // The next one that is complete may get lost on its way too: it is asked for again after a while.
            let first = !std::mem::replace(&mut self.broken, true);
            if first || due(self.asked, ASK_EVERY) {
                self.asked = Some(now);
                self.told = Some(now);
                return Verdict::LeaveOutAndAsk(self.network.carries(now));
            }
            return Verdict::LeaveOut;
        }
        let here = waited > FULL && due(self.told, TELL_EVERY);
        let bits = match there {
            Some(LONGER) if waited > FULL => return Verdict::Send,
            Some(bits) => bits,
            None if here => self.network.carries(now),
            None => return Verdict::Send,
        };
        self.told = Some(now);
        Verdict::SendAndTell(bits)
    }

    /// False: this one is left out.
    fn admits(&mut self, event: &WsEvent, state: &ServerState, socket: Option<Socket>) -> bool {
        let Some(packet) = event.binary_payload.as_deref() else {
            return true;
        };
        let (send, tell, ask) = match self.verdict(packet, Instant::now(), socket.and_then(Socket::way)) {
            Verdict::Send => (true, None, false),
            Verdict::SendAndTell(bits) => (true, Some(bits), false),
            Verdict::LeaveOut => (false, None, false),
            Verdict::LeaveOutAndAsk(bits) => (false, Some(bits), true),
        };
        if tell.is_some() || ask {
            let host = state.host.clone();
            tokio::spawn(async move {
                if let Some(bits) = tell {
                    if let Err(error) = host.call("systemScreenMirrorLine", json!({ "bitsPerSecond": bits })).await {
                        log::warn!("Screen mirror line: {error}");
                    }
                }
                if ask {
                    if let Err(error) = host.call("systemRequestScreenMirrorKeyFrame", json!({})).await {
                        log::warn!("Screen mirror key frame: {error}");
                    }
                }
            });
        }
        send
    }
}

/// A viewer that is let in: sends it the screen and hears what it does, both at once, until either ends.
pub(super) async fn serve(
    socket: &mut WebSocket,
    stream: wire::Stream,
    receiver: &mut broadcast::Receiver<WsEvent>,
    closed: &mut watch::Receiver<Option<(u16, &'static str)>>,
    stop: &mut watch::Receiver<bool>,
    state: &ServerState,
    client: &str,
) {
    let stream = Mutex::new(stream);
    let key = || {
        sessions::local_key(state, client).or_else(|| sessions::key(&state.db, client).ok().flatten())
    };
    let reason = {
        let (mut sink, mut source) = (&mut *socket).split();
        let hears = async {
            while let Some(Ok(message)) = source.next().await {
                let frame = match message {
                    Message::Binary(frame) => frame,
                    // a ping is answered by the socket itself, with the next look for a message
                    Message::Ping(_) | Message::Text(_) | Message::Pong(_) => continue,
                    _ => return None,
                };
                if !runtime::enabled(state) {
                    return Some((1008, AuthErrorCode::RemoteAccessDisabled.as_str()));
                }
                let Some(key) = key() else {
                    return Some((1013, GraphqlErrorCode::InvalidRequest.as_str()));
                };
                let plain = stream.lock().unwrap().decode(&frame, &key);
                let Some(plain) = plain else {
                    return Some((1008, GraphqlErrorCode::InvalidRequest.as_str()));
                };
                if let Err(error) = runtime::dispatch_controls(state, &plain).await {
                    log::warn!("Screen mirror controls: {error}");
                    return Some((1008, AccessErrorCode::UnsupportedCapability.as_str()));
                }
            }
            None
        };
        let shows = async {
            let mut line = Line::new();
            let connection = joined(client);
            while let Ok(event) = Channel::Screen.recv(receiver).await {
                let Some(event) = Channel::Screen.public_event(event, client) else {
                    continue;
                };
                if !runtime::enabled(state) {
                    return;
                }
                if !line.admits(&event, state, connection) {
                    continue;
                }
                let kind = event.event_type;
                let payload = event.binary_payload.unwrap_or_else(|| event.payload.into_bytes());
                let bytes = key()
                    .zip(wire::encode_raw(kind, &payload))
                    .and_then(|(key, plain)| stream.lock().unwrap().encode(&plain, &key));
                let Some(bytes) = bytes else { return };
                let size = bytes.len();
                let sending = sink.send(Message::Binary(bytes.into()));
                if !matches!(tokio::time::timeout(SENDING, sending).await, Ok(Ok(()))) {
                    return;
                }
                line.network.sent.push_back((Instant::now(), size));
            }
        };
        tokio::select! {
            _ = stop.changed() => None,
            _ = closed.changed() => Some((*closed.borrow()).unwrap_or((1000, ""))),
            reason = hears => reason,
            _ = shows => None,
        }
    };
    if let Some((code, reason)) = reason {
        let _ = tokio::time::timeout(Duration::from_secs(2), socket.send(runtime::close(code, reason))).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(whole: bool, taken: Duration, size: usize) -> Vec<u8> {
        let mut p = vec![0x56, u8::from(whole), 0, 0, 0, 0];
        p.extend((taken.as_micros() as i64 + 5_000_000).to_be_bytes());
        p.resize(14 + size, 7);
        p
    }

    fn ms(n: u64) -> Duration {
        Duration::from_millis(n)
    }

    /// Pictures of a steady stream over a line that carries `bits` a second; gives the ages at which they were
    /// sent, how often each verdict came, and what the phone was told last.
    fn stream(bits: f64, size: usize, every: u64, count: u64) -> (Vec<u64>, u64, u64, u64) {
        let mut line = Line::new();
        let t0 = line.start;
        let (mut free, mut ages, mut out, mut asks, mut told) = (Duration::ZERO, vec![], 0, 0, 0);
        let mut whole_from = 0;
        for i in 0..count {
            let taken = ms(i * every);
            let at = free.max(taken + ms(20));
            // a complete one comes 60 ms after it was asked for
            let whole = i == 0 || whole_from != 0 && taken >= ms(whole_from);
            if whole {
                whole_from = 0;
            }
            match line.verdict(&packet(whole, taken, size), t0 + at, None) {
                v @ (Verdict::Send | Verdict::SendAndTell(_)) => {
                    if let Verdict::SendAndTell(b) = v {
                        told = b;
                    }
                    ages.push((at - taken).as_millis() as u64);
                    free = at + Duration::from_secs_f64((size + 14) as f64 * 8.0 / bits);
                    line.network.sent.push_back((t0 + free, size + 14));
                }
                v => {
                    out += 1;
                    if let Verdict::LeaveOutAndAsk(b) = v {
                        asks += 1;
                        told = b;
                        whole_from = (at + ms(60)).as_millis() as u64;
                    }
                }
            }
        }
        (ages, out, asks, told)
    }

    #[test]
    fn a_line_with_room_is_left_alone() {
        let (ages, out, asks, told) = stream(2e6, 4000, 33, 300);
        assert_eq!((ages.len(), out, asks, told), (300, 0, 0, 0));
        assert!(ages.iter().all(|a| *a == 20));
    }

    #[test]
    fn pictures_never_come_late() {
        // 2 Mbit/s of pictures over 1 Mbit/s, and an encoder that does not listen
        let (ages, out, asks, told) = stream(1e6, 8300, 33, 900);
        assert!(*ages.iter().max().unwrap() <= 620, "{ages:?}");
        assert!(out > 300 && asks > 5, "{out} {asks}");
        assert!((900_000..1_200_000).contains(&told), "{told}");
    }

    #[test]
    fn what_builds_on_a_lost_picture_is_left_out_until_a_complete_one() {
        let mut line = Line::new();
        let t = line.start;
        assert_eq!(line.verdict(&packet(true, ms(0), 9), t + ms(10), None), Verdict::Send);
        line.network.sent.push_back((t + ms(700), 1000));
        assert!(matches!(line.verdict(&packet(false, ms(33), 9), t + ms(700), None), Verdict::LeaveOutAndAsk(_)));
        assert_eq!(line.verdict(&packet(false, ms(690), 9), t + ms(701), None), Verdict::LeaveOut);
        // asked again when none came
        assert!(matches!(line.verdict(&packet(false, ms(1400), 9), t + ms(1410), None), Verdict::LeaveOutAndAsk(_)));
        assert_eq!(line.verdict(&packet(true, ms(1450), 9), t + ms(1460), None), Verdict::Send);
        assert_eq!(line.verdict(&packet(false, ms(1480), 9), t + ms(1490), None), Verdict::Send);
    }

    /// A stream over a network: `line` bits a second, `far` ms there and back, `makes` bits a second of pictures,
    /// for `count` pictures of 33 ms; gives what the phone was told, and when.
    struct Net {
        line: Line,
        at: u64,
        waits: f64,
        arrived: f64,
        takes: f64,
    }
    impl Net {
        fn new() -> Self {
            Self { line: Line::new(), at: 0, waits: 0.0, arrived: 0.0, takes: 60.0 }
        }
        fn run(&mut self, line: f64, far: f64, makes: impl Fn(u64) -> f64, count: u64) -> Vec<(u64, u64)> {
            let mut told = vec![];
            for i in 0..count {
                let bits = makes(i) * 0.033;
                let gone = (line * 0.033).min(self.waits + bits);
                self.waits += bits - gone;
                self.arrived += gone / 8.0;
                // the system takes the mean of the last few
                self.takes += (far + self.waits / line * 1000.0 - self.takes) * 0.2;
                let way = Way {
                    takes: Duration::from_secs_f64(self.takes / 1000.0),
                    idle: false,
                    arrived: Some(self.arrived as u64),
                };
                let now = self.line.start + ms(self.at + 10);
                match self.line.verdict(&packet(self.at == 0, ms(self.at), 9), now, Some(way)) {
                    Verdict::Send => (),
                    Verdict::SendAndTell(bits) => told.push((i * 33, bits)),
                    v => panic!("{v:?}"),
                }
                self.line.network.sent.push_back((now, (bits / 8.0) as usize));
                self.at += 33;
            }
            told
        }
    }

    #[test]
    fn a_full_network_is_told_before_pictures_wait_here() {
        let mut net = Net::new();
        assert_eq!(net.run(1e6, 60.0, |_| 0.7e6, 90), vec![]);
        let told = net.run(1e6, 60.0, |_| 1.5e6, 20);
        assert_eq!(told.len(), 1, "{told:?}");
        assert!((850_000..1_050_000).contains(&told[0].1), "{told:?}");
        // the phone sends less, and all is well
        let told = net.run(1e6, 60.0, |_| 0.7e6, 200);
        assert!(told.len() < 2 && told.iter().all(|t| t.0 < 200 && t.1 > 950_000), "{told:?}");
    }

    #[test]
    fn a_line_that_gets_worse() {
        let mut net = Net::new();
        net.run(4e6, 60.0, |_| 2.8e6, 90);
        // the phone follows 300 ms after it was told
        let mut makes = vec![2.8e6];
        let mut told = vec![];
        for _ in 0..200 {
            let t = net.run(1e6, 60.0, |_| makes[0], 1);
            told.extend(t.iter().map(|t| (net.at, t.1)));
            let last = *makes.last().unwrap();
            makes.push(t.first().map_or(last, |t| if t.1 == LONGER { 2.8e6 } else { t.1 as f64 * 0.7 }));
            if makes.len() > 9 {
                makes.remove(0);
            }
            assert!(net.waits / 1e6 < 1.2, "{} {told:?}", net.waits);
        }
        assert!(net.waits / 1e6 < 0.05 && told.iter().all(|t| t.1 != LONGER) && told.len() < 6, "{} {told:?}", net.waits);
        assert!((650_000.0..750_000.0).contains(&makes[0]), "{told:?}");
    }

    #[test]
    fn a_longer_way_is_no_full_one() {
        let mut net = Net::new();
        assert_eq!(net.run(2e7, 60.0, |_| 4e6, 90), vec![]);
        // from here through a relay: told, and taken back
        let told = net.run(2e7, 260.0, |i| if i < 15 { 4e6 } else { 2.8e6 }, 200);
        assert!(told[0].1 > 3_800_000 && told.last().unwrap().1 == LONGER && told.len() <= 3, "{told:?}");
        assert!(told.last().unwrap().0 - told[0].0 < 2000, "{told:?}");
        // and once that one is full, it is told again
        let told = net.run(2e6, 260.0, |_| 2.8e6, 40);
        assert!(!told.is_empty() && told[0].1 > 1_900_000, "{told:?}");
        // a still screen fills nothing
        let mut net = Net::new();
        net.run(2e7, 60.0, |_| 4e6, 90);
        net.run(2e7, 60.0, |_| 7e4, 60);
        assert_eq!(net.run(2e7, 260.0, |_| 7e4, 200), vec![]);
    }

    fn heard(taken: u64) -> Vec<u8> {
        let mut p = vec![0x56, 4, 0, 0, 0, 0];
        p.extend((ms(taken).as_micros() as i64).to_be_bytes());
        p.resize(134, 7);
        p
    }

    #[test]
    fn late_sound_is_left_out_and_asks_for_nothing() {
        let mut line = Line::new();
        let t = line.start;
        let mut at = |taken, here| line.verdict(&heard(taken), t + ms(here), None);
        assert_eq!(at(0, 3000), Verdict::Send);
        assert_eq!(at(20, 3020), Verdict::Send);
        // the line stood still for two seconds: what waited meanwhile comes all at once
        for taken in (40..1540).step_by(20) {
            assert_eq!(at(taken, 5040), Verdict::LeaveOut, "{taken}");
        }
        for taken in (1540..2040).step_by(20) {
            assert_eq!(at(taken, 5040), Verdict::Send, "{taken}");
        }
        // the encoder began anew
        assert_eq!(at(0, 9000), Verdict::Send);
        assert_eq!(at(20, 9020), Verdict::Send);
        assert!(!line.broken && line.told.is_none() && line.asked.is_none());
    }

    #[test]
    fn sound_whose_clock_fell_behind_is_heard_again() {
        let mut line = Line::new();
        let t = line.start;
        assert_eq!(line.verdict(&heard(0), t + ms(10), None), Verdict::Send);
        // 700 ms of samples got lost on the phone
        let sent: Vec<_> = (1..200u64)
            .map(|i| line.verdict(&heard(i * 20), t + ms(710 + i * 20), None) == Verdict::Send)
            .collect();
        assert!(!sent[0] && sent[60..].iter().all(|s| *s), "{sent:?}");
    }

    #[test]
    fn sound_and_a_new_clock() {
        let mut line = Line::new();
        let t = line.start;
        let mut sound = packet(false, ms(0), 9);
        sound[1] = 4;
        assert_eq!(line.verdict(&sound, t + ms(9000), None), Verdict::Send);
        assert_eq!(line.verdict(&packet(true, ms(60_000), 9), t + ms(10), None), Verdict::Send);
        // after the encoder began anew its pictures count from zero: that is not late
        assert_eq!(line.verdict(&packet(true, ms(0), 9), t + ms(5000), None), Verdict::Send);
        assert_eq!(line.verdict(&packet(false, ms(33), 9), t + ms(5033), None), Verdict::Send);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn the_viewers_connection_is_found() {
        for here in ["127.0.0.1:0", "[::1]:0"] {
            let Ok(listener) = std::net::TcpListener::bind(here) else {
                continue; // no IPv6 here
            };
            let viewer = std::net::TcpStream::connect(listener.local_addr().unwrap()).unwrap();
            let (here, from) = listener.accept().unwrap();
            keep_short("me", from);
            let found = joined("me").unwrap();
            assert!(joined("me").is_none());
            let way = found.way().unwrap();
            assert!(way.takes < ms(50) && way.idle && way.arrived.is_some(), "{way:?}");
            assert!(here.nodelay().unwrap());
            assert_eq!(socket2::SockRef::from(&here).tcp_notsent_lowat().unwrap(), WAITING_THERE);
            assert_ne!(socket2::SockRef::from(&viewer).tcp_notsent_lowat().unwrap(), WAITING_THERE);
        }
    }
}

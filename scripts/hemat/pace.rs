//! Added by PlainApp Hemat (scripts/hemat/patch_core.py): how often the connections to paired devices are
//! checked. With the app on the screen every 20 seconds, as before; else every 5 minutes, and a device that
//! does not answer is tried less and less often, up to every 15 minutes.
//!
//! A ping is a few bytes, but it wakes the radio, and a VPN such as Tailscale goes on with a packet every 3
//! seconds for as long as something was sent within the last 45: a ping every 20 seconds never lets it rest.
//! What the other device has to tell still comes at once, over the same connection.
use crate::runtime::Runtime as CoreRuntime;
use std::{sync::LazyLock, time::Duration};
use tokio::{
    sync::watch,
    time::{Instant, Interval},
};

const IN_USE: Duration = Duration::from_secs(20);
const RESTING: Duration = Duration::from_secs(300);
/// From here on the waits between two tries grow further while resting.
const LONGEST_IN_USE: Duration = Duration::from_secs(30);
const LONGEST_RESTING: Duration = Duration::from_secs(900);

static ON_SCREEN: LazyLock<watch::Sender<bool>> = LazyLock::new(|| watch::channel(true).0);

/// The app came to the screen, or left it.
pub fn set_on_screen(on: bool) {
    ON_SCREEN.send_if_modified(|now| std::mem::replace(now, on) != on);
}

pub struct Pace {
    on_screen: watch::Receiver<bool>,
    network: watch::Receiver<u64>,
    waited: Duration,
}

impl Pace {
    pub fn new(state: &CoreRuntime) -> Self {
        Self::of(ON_SCREEN.subscribe(), state.network_revision.subscribe())
    }

    fn of(on_screen: watch::Receiver<bool>, network: watch::Receiver<u64>) -> Self {
        Self {
            on_screen,
            network,
            waited: Duration::ZERO,
        }
    }

    fn resting(&self) -> bool {
        !*self.on_screen.borrow()
    }

    fn pings(&self, first: Option<Duration>) -> Interval {
        let every = if self.resting() { RESTING } else { IN_USE };
        tokio::time::interval_at(Instant::now() + first.unwrap_or(every), every)
    }

    /// The pings of a connection just made.
    pub fn heartbeat(&self) -> Interval {
        self.pings(None)
    }

    /// Ends when the app comes to the screen or leaves it, or the phone changes networks: the pings from then
    /// on. The first is at once if the connection may be gone without anyone having noticed.
    pub async fn changed(&mut self) -> Interval {
        let check = tokio::select! {
            changed = self.on_screen.changed() => match changed {
                Ok(()) => *self.on_screen.borrow_and_update(),
                Err(_) => std::future::pending().await,
            },
            changed = self.network.changed() => match changed {
                Ok(()) => { self.network.borrow_and_update(); true }
                Err(_) => std::future::pending().await,
            },
        };
        self.pings(check.then_some(Duration::ZERO))
    }

    /// Between two tries to reach the device: `delay` with the app on the screen; else, once `delay` is at its
    /// longest, twice as long each time. Ends early for the same reasons as [`Self::changed`].
    pub async fn wait(&mut self, delay: Duration) {
        self.waited = if self.resting() && delay >= LONGEST_IN_USE {
            (self.waited * 2).clamp(LONGEST_IN_USE * 2, LONGEST_RESTING)
        } else {
            Duration::ZERO
        };
        let wait = self.waited.max(delay);
        tokio::select! {
            _ = tokio::time::sleep(wait) => {},
            _ = self.changed() => {},
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pace(on: bool) -> (watch::Sender<bool>, watch::Sender<u64>, Pace) {
        let (screen, network) = (watch::channel(on).0, watch::channel(0).0);
        let pace = Pace::of(screen.subscribe(), network.subscribe());
        (screen, network, pace)
    }

    async fn seconds(work: impl Future<Output = ()>) -> u64 {
        let start = Instant::now();
        work.await;
        start.elapsed().as_secs()
    }

    #[tokio::test(start_paused = true)]
    async fn pings_by_use() {
        for (on, every) in [(true, 20), (false, 300)] {
            let (_screen, _network, pace) = pace(on);
            let mut pings = pace.heartbeat();
            for _ in 0..3 {
                assert_eq!(seconds(async { pings.tick().await; }).await, every);
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn coming_back_checks_at_once_and_leaving_does_not() {
        let (screen, network, mut pace) = pace(false);
        screen.send_replace(true);
        let mut pings = pace.changed().await;
        assert_eq!(seconds(async { pings.tick().await; }).await, 0);
        assert_eq!(seconds(async { pings.tick().await; }).await, 20);
        screen.send_replace(false);
        let mut pings = pace.changed().await;
        assert_eq!(seconds(async { pings.tick().await; }).await, 300);
        network.send_modify(|n| *n += 1);
        let mut pings = pace.changed().await;
        assert_eq!(seconds(async { pings.tick().await; }).await, 0);
        assert_eq!(seconds(async { pings.tick().await; }).await, 300);
    }

    #[tokio::test(start_paused = true)]
    async fn tries_get_rarer_only_while_resting() {
        let (screen, _network, mut pace) = pace(false);
        let mut waits = vec![];
        for delay in [1, 2, 4, 8, 16, 30, 30, 30, 30, 30, 30, 30] {
            waits.push(seconds(pace.wait(Duration::from_secs(delay))).await);
        }
        assert_eq!(waits, [1, 2, 4, 8, 16, 60, 120, 240, 480, 900, 900, 900]);
        screen.send_replace(true);
        assert_eq!(seconds(pace.wait(Duration::from_secs(30))).await, 0);
        assert_eq!(seconds(pace.wait(Duration::from_secs(30))).await, 30);
    }

    #[tokio::test(start_paused = true)]
    async fn saying_the_same_again_changes_nothing() {
        let before = ON_SCREEN.subscribe();
        set_on_screen(true);
        assert!(!before.has_changed().unwrap());
        set_on_screen(false);
        assert!(before.has_changed().unwrap());
        set_on_screen(true);
    }
}

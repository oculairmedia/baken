//! Foreground policy for a phone's outgoing log sessions.

use std::time::Duration;

use tokio::sync::watch;

/// A node-local lifecycle signal. It owns no runtime, session or endpoint.
#[derive(Clone)]
pub struct LinkActivity(watch::Sender<bool>);

impl LinkActivity {
    pub(crate) fn new() -> Self {
        Self(watch::channel(true).0)
    }

    /// Keep the latest state even if the platform reports it before any peer is known.
    pub fn set_foreground(&self, active: bool) {
        self.0.send_if_modified(|current| {
            let changed = *current != active;
            *current = active;
            changed
        });
    }

    pub(crate) fn subscribe(&self) -> watch::Receiver<bool> {
        self.0.subscribe()
    }
}

/// A background phone uses the normal maximum backoff and resumes immediately. Active
/// sessions and inbound connections stay live. No lifecycle transition invents a dial failure.
pub(crate) async fn wait(delay: Duration, activity: &mut watch::Receiver<bool>) {
    loop {
        let delay = if *activity.borrow_and_update() {
            delay
        } else {
            Duration::from_secs(30)
        };
        tokio::select! {
            () = tokio::time::sleep(delay) => return,
            changed = activity.changed() => {
                if changed.is_err() || *activity.borrow() {
                    return;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{Duration, LinkActivity, wait};
    use tokio::time::{Instant, sleep};

    #[tokio::test(start_paused = true)]
    async fn a_background_phone_backs_off_and_foreground_wakes_every_peer() {
        let activity = LinkActivity::new();
        activity.set_foreground(false);
        let mut first = activity.subscribe();
        let mut second = activity.subscribe();
        let delay = Duration::from_millis(200);
        let start = Instant::now();
        wait(delay, &mut first).await;
        assert_eq!(start.elapsed(), Duration::from_secs(30));
        let start = Instant::now();
        tokio::join!(wait(delay, &mut first), wait(delay, &mut second), async {
            sleep(Duration::from_secs(1)).await;
            activity.set_foreground(true);
        });
        assert_eq!(start.elapsed(), Duration::from_secs(1));
        let start = Instant::now();
        wait(delay, &mut first).await;
        assert_eq!(start.elapsed(), delay);
    }

    #[tokio::test(start_paused = true)]
    async fn background_during_backoff_defers_retry_without_duplicate_signal_starvation() {
        let activity = LinkActivity::new();
        let mut peer = activity.subscribe();
        let start = Instant::now();
        tokio::join!(wait(Duration::from_secs(2), &mut peer), async {
            sleep(Duration::from_secs(1)).await;
            activity.set_foreground(false);
            sleep(Duration::from_secs(2)).await;
            activity.set_foreground(false);
        });
        assert_eq!(start.elapsed(), Duration::from_secs(31));
    }
}

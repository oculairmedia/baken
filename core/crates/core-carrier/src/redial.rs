//! Foreground policy for a phone's outgoing log sessions.

use std::time::Duration;

use tokio::sync::watch;

/// A node-local lifecycle signal, initially in the foreground. It owns no runtime or endpoint.
#[derive(Clone)]
pub struct LinkActivity(watch::Sender<bool>);

impl Default for LinkActivity {
    fn default() -> Self {
        Self(watch::channel(true).0)
    }
}

impl LinkActivity {
    /// Keep the latest state even if the platform reports it before any peer is known.
    pub fn set_foreground(&self, active: bool) {
        self.0.send_if_modified(|current| {
            let changed = *current != active;
            *current = active;
            changed
        });
    }

    /// Wait for the caller's retry delay or, in the background, the maximum backoff.
    /// Returning to the foreground wakes every waiting peer. Live links are unaffected.
    pub async fn wait_for_redial(&self, delay: Duration) {
        let mut activity = self.0.subscribe();
        loop {
            let delay = if *activity.borrow_and_update() {
                delay
            } else {
                Duration::from_secs(30)
            };
            tokio::select! {
                () = crate::runtime::sleep(delay) => return,
                changed = activity.changed() => {
                    if changed.is_err() || *activity.borrow() {
                        return;
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{Duration, LinkActivity};
    use tokio::time::{Instant, sleep};

    #[tokio::test(start_paused = true)]
    async fn a_background_phone_backs_off_and_foreground_wakes_every_peer() {
        let activity = LinkActivity::default();
        activity.set_foreground(false);
        let delay = Duration::from_millis(200);
        let start = Instant::now();
        activity.wait_for_redial(delay).await;
        assert_eq!(start.elapsed(), Duration::from_secs(30));
        let start = Instant::now();
        tokio::join!(
            activity.wait_for_redial(delay),
            activity.wait_for_redial(delay),
            async {
                sleep(Duration::from_secs(1)).await;
                activity.set_foreground(true);
            }
        );
        assert_eq!(start.elapsed(), Duration::from_secs(1));
        let start = Instant::now();
        activity.wait_for_redial(delay).await;
        assert_eq!(start.elapsed(), delay);
    }

    #[tokio::test(start_paused = true)]
    async fn background_during_backoff_defers_retry_without_duplicate_signal_starvation() {
        let activity = LinkActivity::default();
        let start = Instant::now();
        tokio::join!(activity.wait_for_redial(Duration::from_secs(2)), async {
            sleep(Duration::from_secs(1)).await;
            activity.set_foreground(false);
            sleep(Duration::from_secs(2)).await;
            activity.set_foreground(false);
        });
        assert_eq!(start.elapsed(), Duration::from_secs(31));
    }
}

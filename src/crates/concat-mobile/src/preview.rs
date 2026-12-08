// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The phone app's picture and sound of the project its API has open.
//!
//! [`crate::EditorApi`] edits; a [`Preview`] shows. It reads the session the
//! API holds rather than opening the project again - a second session on
//! the folder would fight the first for its lock and drift from its edits -
//! and the app calls [`Preview::refresh`] after each edit it sends. The
//! drawing is the spike's: a thread of its own owns the GPU device and the
//! Surface, draws the monitor's texture straight to it, and paces playback
//! from the audio device's clock.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use concat_api::Api;
use concat_host::playback::Playback;

use crate::{Clock, MobileError, Stats, audio_specs, render};

/// The picture and sound of one open project.
#[derive(uniffi::Object)]
pub struct Preview {
    api: Arc<Mutex<Api>>,
    path: String,
    playback: Arc<Playback>,
    renderer: render::Handle,
    /// Where the last clip ends, in seconds, as of the last refresh: read
    /// on every frame of the transport, so never by locking the API.
    duration_bits: AtomicU64,
    requested_proxies: Mutex<std::collections::HashSet<std::path::PathBuf>>,
}

impl Preview {
    /// A preview of `path`, which `api` must have open.
    pub(crate) fn open(api: Arc<Mutex<Api>>, path: String) -> Result<Arc<Preview>, MobileError> {
        {
            let api = lock(&api);
            api.open_session(&path)
                .map_err(|error| MobileError::Failed {
                    reason: error.message,
                })?;
        }
        let clock = Arc::new(Clock {
            position_bits: AtomicU64::new(0f64.to_bits()),
        });
        let playback = Playback::start(clock)?;
        let renderer = render::Handle::start(Arc::clone(&playback));
        let preview = Arc::new(Preview {
            api,
            path,
            playback,
            renderer,
            duration_bits: AtomicU64::new(0f64.to_bits()),
            requested_proxies: Mutex::new(Default::default()),
        });
        preview.refresh()?;
        Ok(preview)
    }
}

#[uniffi::export]
impl Preview {
    /// Reads the edit again from the API and hands it to playback and the
    /// picture: call it after every edit sent through the API.
    pub fn refresh(&self) -> Result<(), MobileError> {
        let api = lock(&self.api);
        let session = api
            .open_session(&self.path)
            .map_err(|error| MobileError::Failed {
                reason: error.message,
            })?;
        // The titles, captions and shapes too, which the flattening leaves
        // out: painted once at the timeline's size and held in memory.
        let mut clips = session.flattened_clips();
        // Only active video sources; a duplicate/PIP of one file shares its proxy.
        let mut requested = lock(&self.requested_proxies);
        for (_, item) in session.document().media.iter() {
            if item.kind != concat_doc::model::MediaKind::Video || item.placeholder ||
                !clips.iter().any(|clip| clip.path == item.path) {
                continue;
            }
            // Leave HDR sources on the original until the mobile HDR proxy is validated.
            if matches!(item.color, concat_doc::model::ColorSpace::Hlg | concat_doc::model::ColorSpace::Pq) { continue; }
            let Some(size) = item.size else { continue };
            let range = item.range.as_ref().and_then(concat_export::engine_range);
            let project = std::path::Path::new(session.path());
            if let Some(target) = concat_host::proxy::path_for(project, &item.path, range, false) {
                if requested.insert(target) {
                    concat_host::proxy::ensure(project, &item.path, size.width.get(), size.height.get(), range, false);
                }
            }
        }
        drop(requested);
        clips.extend(
            api.title_pictures(&self.path)
                .map_err(|error| MobileError::Failed {
                    reason: error.message,
                })?,
        );
        let clips = Arc::new(clips);
        let specs = audio_specs(&clips);
        self.playback
            .set_clips(std::path::PathBuf::from(session.path()), specs);
        self.renderer.edit(clips, session.frame());
        let duration = session.document().showing_end().display_seconds();
        self.duration_bits
            .store(duration.to_bits(), Ordering::Relaxed);
        drop(api);
        // The frame at the playhead, as the edit now is.
        self.renderer.seek(self.playback.position_now());
        Ok(())
    }

    /// Where the last clip ends, in seconds, as of the last refresh.
    pub fn duration(&self) -> f64 {
        f64::from_bits(self.duration_bits.load(Ordering::Relaxed))
    }

    /// The playhead, in seconds: the audio device's clock while playing.
    pub fn position(&self) -> f64 {
        self.playback.position_now()
    }

    /// Whether playback is running.
    pub fn is_playing(&self) -> bool {
        self.playback.is_playing()
    }

    /// Starts playback from the playhead (from the start, at the end).
    pub fn play(&self) {
        let duration = self.duration();
        let mut at = self.playback.position_now();
        if at >= duration - 0.01 {
            at = 0.0;
        }
        self.playback.play(at);
        self.renderer.playing(true, duration);
    }

    /// Stops playback where it is.
    pub fn pause(&self) {
        self.playback.pause();
        self.renderer.playing(false, self.duration());
        self.renderer.seek(self.playback.position_now());
    }

    /// Moves the playhead and shows the frame there: a scrub.
    pub fn seek(&self, seconds: f64) {
        let seconds = seconds.clamp(0.0, self.duration().max(0.0));
        self.playback.seek(seconds);
        self.renderer.seek(seconds);
    }

    /// Takes the ANativeWindow of the preview's Surface (from
    /// `ConcatNative.windowFromSurface`, whose reference this now owns) and
    /// draws on it: `mode` "vulkan" (falling back to OpenGL ES), "gl" or
    /// "cpu". Which renderer took it.
    pub fn attach_surface(
        &self,
        window: u64,
        width: u32,
        height: u32,
        mode: String,
    ) -> Result<String, MobileError> {
        let described = self.renderer.attach(window, width, height, &mode)?;
        self.renderer.seek(self.playback.position_now());
        Ok(described)
    }

    /// Lets the Surface go; returns once nothing draws on it, as
    /// `surfaceDestroyed` requires.
    pub fn detach_surface(&self) {
        self.renderer.detach();
    }

    /// Monitor-only sampling rate: 0 = project, 30 or 60 frames per second.
    pub fn set_preview_fps(&self, fps: u32) {
        self.renderer.preview_rate(match fps { 30 | 60 => fps, _ => 0 });
    }

    /// Show a temporary title edit. The committed session and audio stay intact.
    pub fn show_text_draft(&self, command: String) -> Result<(), MobileError> {
        let value = serde_json::from_str(&command).map_err(|error| MobileError::Failed { reason: error.to_string() })?;
        let api = lock(&self.api);
        let (clips, created) = api.draft_pictures(&self.path, value).map_err(|error| MobileError::Failed { reason: error.message })?;
        let session = api.open_session(&self.path).map_err(|error| MobileError::Failed { reason: error.message })?;
        let frame = session.frame();
        let total = clips.iter().map(|c| c.start + c.duration).fold(session.document().showing_end().display_seconds(), f64::max);
        self.duration_bits.store(total.to_bits(), Ordering::Relaxed);
        self.renderer.edit(Arc::new(clips), frame.clone());
        if !self.playback.is_playing() {
            let now = self.playback.position_now();
            let at = created.filter(|(start, end)| now < *start + 0.08 && now < *end)
                .map(|(start, end)| (start + 0.12_f64.max(2.0 / frame.rate.display_per_second())).min((start + end) / 2.0))
                .unwrap_or(now);
            self.renderer.seek(at);
        }
        Ok(())
    }

    /// 0: proxy when available; 1: proxy only during playback; 2: original.
    pub fn set_proxy_policy(&self, policy: u32) {
        self.renderer.proxy_policy(policy.min(2));
    }

    /// What the render thread measured.
    pub fn stats(&self) -> Stats {
        self.renderer.stats()
    }
}

/// The API, whatever an earlier panic left of its lock.
fn lock<T>(api: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    api.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

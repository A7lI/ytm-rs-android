use std::sync::{Arc, LazyLock, Mutex};
use std::time::Duration;

use jni::JNIEnv;
use jni::objects::{JClass, JValue};
use jni::sys::{jboolean, jint, jlong};
use souvlaki::{MediaControlEvent, MediaMetadata, MediaPlayback, MediaPosition, PlatformConfig, SeekDirection};

type OnMedia = Arc<dyn Fn(MediaControlEvent) + Send + Sync>;
use crate::audio::{AudioCmd, AudioHandle, focus::Change};

static FOCUS_AUDIO: Mutex<Option<AudioHandle>> = Mutex::new(None);

pub fn set_focus_audio(audio: AudioHandle) {
    *FOCUS_AUDIO.lock().unwrap() = Some(audio);
}

pub fn cancel_automatic_resume() {
    let _ = super::with_activity(|env, activity| {
        env.call_method(activity, "cancelAutomaticResume", "()V", &[])?;
        Ok(())
    });
}

static CALLBACK: Mutex<Option<OnMedia>> = Mutex::new(None);
static CUSTOM_ACTIONS: LazyLock<Mutex<Vec<i32>>> = LazyLock::new(Default::default);
static LAST_CUSTOM_STATE: Mutex<Option<(bool, u8)>> = Mutex::new(None);

pub fn sync_custom_state(liked: bool, repeat_mode: u8) {
    let changed = {
        let mut last = LAST_CUSTOM_STATE.lock().unwrap();
        if *last == Some((liked, repeat_mode)) {
            false
        } else {
            *last = Some((liked, repeat_mode));
            true
        }
    };
    if changed {
        let _ = super::with_activity(|env, activity| {
            env.call_method(
                activity,
                "mediaCustomState",
                "(ZI)V",
                &[JValue::Bool(jboolean::from(liked)), JValue::Int(repeat_mode as jint)],
            )?;
            Ok(())
        });
    }
}

pub fn take_custom_actions() -> Vec<i32> {
    std::mem::take(&mut *CUSTOM_ACTIONS.lock().unwrap())
}

pub struct MediaControls;

impl MediaControls {
    pub fn new(_: PlatformConfig<'_>) -> anyhow::Result<Self> { Ok(Self) }

    pub fn attach(&mut self, listener: impl Fn(MediaControlEvent) + Send + Sync + 'static) -> anyhow::Result<()> {
        *CALLBACK.lock().unwrap() = Some(Arc::new(listener));
        Ok(())
    }

    pub fn detach(&mut self) -> anyhow::Result<()> {
        *CALLBACK.lock().unwrap() = None;
        Ok(())
    }

    pub fn set_metadata(&mut self, metadata: MediaMetadata<'_>) -> anyhow::Result<()> {
        super::with_activity(|env, activity| {
            let title = env.new_string(metadata.title.unwrap_or_default())?;
            let artist = env.new_string(metadata.artist.unwrap_or_default())?;
            let album = env.new_string(metadata.album.unwrap_or_default())?;
            let cover = env.new_string(metadata.cover_url.unwrap_or_default())?;
            let duration = metadata.duration.map_or(-1, |duration| duration.as_millis() as i64);
            env.call_method(activity, "mediaMetadata",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;J)V",
                &[JValue::Object(&title), JValue::Object(&artist), JValue::Object(&album),
                  JValue::Object(&cover), JValue::Long(duration)])?;
            Ok(())
        })
    }

    pub fn set_playback(&mut self, playback: MediaPlayback) -> anyhow::Result<()> {
        self.set_playback_ext(playback, false, 1.0)
    }

    pub fn set_playback_ext(&mut self, playback: MediaPlayback, buffering: bool, speed: f32) -> anyhow::Result<()> {
        // state: 0=stopped, 1=paused, 2=playing, 3=buffering
        let (state, progress): (i32, Option<MediaPosition>) = match playback {
            MediaPlayback::Playing { progress } => (if buffering { 3 } else { 2 }, progress),
            MediaPlayback::Paused { progress } => (1, progress),
            MediaPlayback::Stopped => (0, None),
        };
        let speed = if speed.is_finite() && speed > 0.0 { speed } else { 1.0 };
        super::with_activity(|env, activity| {
            let position = progress.map_or(0, |position| position.0.as_millis() as i64);
            env.call_method(
                activity,
                "mediaPlayback",
                "(IJF)V",
                &[JValue::Int(state), JValue::Long(position), JValue::Float(speed)],
            )?;
            Ok(())
        })
    }
}

impl Drop for MediaControls {
    fn drop(&mut self) {
        *CALLBACK.lock().unwrap() = None;
        *FOCUS_AUDIO.lock().unwrap() = None;
        *LAST_CUSTOM_STATE.lock().unwrap() = None;
        CUSTOM_ACTIONS.lock().unwrap().clear();
        let _ = super::with_activity(|env, activity| env.call_method(activity, "closeMedia", "()V", &[]).map(|_| ()));
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_ytmrs_android_PlaybackService_mediaAction(
    _: JNIEnv<'_>, _: JClass<'_>, action: jint, position: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if matches!(action, 10 | 11 | 12) {
            CUSTOM_ACTIONS.lock().unwrap().push(action);
            super::wake();
            return;
        }
        let event = match action {
            1 => MediaControlEvent::Play,
            2 => MediaControlEvent::Pause,
            3 => MediaControlEvent::Next,
            4 => MediaControlEvent::Previous,
            5 => MediaControlEvent::SetPosition(MediaPosition(Duration::from_millis(position.max(0) as u64))),
            6 => MediaControlEvent::Stop,
            7 => MediaControlEvent::Seek(SeekDirection::Forward),
            8 => MediaControlEvent::Seek(SeekDirection::Backward),
            _ => return,
        };
        let callback = CALLBACK.lock().unwrap().clone();
        if let Some(callback) = callback { callback(event); }
    }));
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_ytmrs_android_PlaybackService_audioFocus(
    _: JNIEnv<'_>, _: JClass<'_>, change: jint,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let change = match change {
            1 => Change::Gain,
            -1 => Change::PermanentLoss,
            -2 => Change::TemporaryLoss,
            -3 => Change::Duck,
            _ => return,
        };
        if let Some(audio) = FOCUS_AUDIO.lock().unwrap().as_ref() {
            audio.send(AudioCmd::AudioFocus(change));
        }
    }));
}

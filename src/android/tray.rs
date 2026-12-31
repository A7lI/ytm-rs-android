#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cmd {
    Click, Toggle, PlayPause, Next, Prev, Recognize, Quit,
}

#[derive(Debug)]
pub struct Unsupported(pub String);

impl std::fmt::Display for Unsupported {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Unsupported {}

pub fn double_click_time() -> std::time::Duration {
    std::time::Duration::from_millis(500)
}

pub struct Tray;

impl Tray {
    pub fn new(_: &crate::appicon::Variant, _: bool, _: impl Fn() + Send + Sync + Clone + 'static, _: impl Fn(f32) + Send + Sync + 'static) -> anyhow::Result<Self> {
        anyhow::bail!("The Android app uses media notifications")
    }
    pub fn visible(&self) -> bool { false }
    pub fn set_shown(&mut self, _: bool) {}
    pub fn set_now(&mut self, _: Option<(&str, &str)>, _: bool) {}
}

pub fn take() -> Vec<Cmd> { Vec::new() }
pub fn interacting() -> bool { false }
pub fn finish_interaction() {}

//! The on-device lyric models, fetched the first time they are needed instead of
//! shipping inside the APK (together about 155 MB, most of the old APK's size).
//!
//! Files land in the app's internal data directory, are checked against a pinned
//! SHA-256 before use, and are memory-mapped so they cost no heap.
use anyhow::{Context, Result, bail, ensure};
use sha2::{Digest, Sha256};
use std::io::Write;
use std::path::PathBuf;

pub struct Model {
    pub file: &'static str,
    url: &'static str,
    sha256: &'static str,
    size: u64,
}

/// wav2vec2 (quantized), used to time existing lyrics word by word.
pub const TIMING: Model = Model {
    file: "english.onnx",
    url: "https://huggingface.co/Xenova/wav2vec2-base-960h/resolve/a19f851b3d42865797e410752b4c570c871e4825/onnx/model_quantized.onnx",
    sha256: "cd5040c147381580ed73258143dd8e0c28e800a09e74ee42ee2b3e8cb4d760a3",
    size: 95_286_046,
};

/// Whisper base (q5_1), used to transcribe songs that have no lyrics.
pub const TRANSCRIPTION: Model = Model {
    file: "ggml-base-q5_1.bin",
    url: "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin",
    sha256: "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898",
    size: 59_707_625,
};

fn path(model: &Model) -> PathBuf {
    super::data_dir().join("models").join(model.file)
}

/// The model's path once it is on disk. Downloads it first if needed, but only
/// on an unmetered network: a lyric screen must never spend ~100 MB of mobile data.
pub async fn ensure(model: &Model) -> Result<PathBuf> {
    static ONE_AT_A_TIME: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
    let target = path(model);
    if std::fs::metadata(&target).is_ok_and(|m| m.len() == model.size) {
        return Ok(target);
    }
    let _guard = ONE_AT_A_TIME.lock().await;
    if std::fs::metadata(&target).is_ok_and(|m| m.len() == model.size) {
        return Ok(target);
    }
    ensure!(!super::is_network_metered(), "{} not downloaded yet; waiting for Wi-Fi", model.file);
    log::info!("downloading on-device lyric model {}", model.file);
    let dir = target.parent().context("model directory")?;
    std::fs::create_dir_all(dir)?;
    let part = target.with_extension("part");
    let client = crate::proxy::apply(reqwest::Client::builder())
        .user_agent(concat!("ytm-rs/", env!("CARGO_PKG_VERSION")))
        .connect_timeout(std::time::Duration::from_secs(15))
        .read_timeout(std::time::Duration::from_secs(60))
        .build()?;
    let mut response = client.get(model.url).send().await?.error_for_status()?;
    let mut out = std::io::BufWriter::new(std::fs::File::create(&part)?);
    let mut hash = Sha256::new();
    let mut written = 0u64;
    while let Some(chunk) = response.chunk().await? {
        written += chunk.len() as u64;
        ensure!(written <= model.size, "{} is larger than expected", model.file);
        hash.update(&chunk);
        out.write_all(&chunk)?;
    }
    out.into_inner().map_err(|e| e.into_error())?.sync_all()?;
    if written != model.size || format!("{:x}", hash.finalize()) != model.sha256 {
        let _ = std::fs::remove_file(&part);
        bail!("{} failed its integrity check", model.file);
    }
    std::fs::rename(&part, &target)?;
    Ok(target)
}

/// Maps a downloaded model read-only; the pages are shared with the file cache.
pub fn map(path: &std::path::Path) -> Result<memmap2::Mmap> {
    let file = std::fs::File::open(path).with_context(|| format!("open {}", path.display()))?;
    Ok(unsafe { memmap2::Mmap::map(&file)? })
}

#[cfg(test)]
mod tests {
    #[test]
    fn sizes_and_digests_are_pinned() {
        for m in [&super::TIMING, &super::TRANSCRIPTION] {
            assert_eq!(m.sha256.len(), 64);
            assert!(m.size > 10_000_000);
        }
    }
}

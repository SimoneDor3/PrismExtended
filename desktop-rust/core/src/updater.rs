//! Keeping yt-dlp current (D-018, docs/adr/0001): a newer release from GitHub, once its signed checksums hold against
//! yt-dlp's key, goes in a folder of its own in Prism's data folder. It is used only after a quick try, and the one
//! before it stays, as does the one that came with Prism.

use crate::stream::{StreamError, YtDlp, now_ms};
use crate::ytm::client::base_allowed;
use reqwest::Url;
use ring::signature::{RSA_PKCS1_2048_8192_SHA512, RsaPublicKeyComponents};
use sha2::{Digest, Sha256};
use std::fmt;
use std::io::{Cursor, Read};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

const SOURCE: &str = "https://github.com/yt-dlp/yt-dlp";
/// The modulus of yt-dlp's signing key, AC0CBBE6848D6A873464AF4E57CF65933B5A7581 (`public.key` in its repository, the
/// same on keys.openpgp.org). A new key comes with a new Prism; until then nothing is updated.
const KEY: &[u8] = include_bytes!("yt_dlp_key.bin");
/// The unpackaged build (D-021).
const ASSET: &str = "yt-dlp_win.zip";
const SUMS: &str = "SHA2-256SUMS";

/// Far above what they are today: 24 MB, 40 MB unpacked, and under 2 KB.
const ASSET_MAX: usize = 100 << 20;
const UNPACKED_MAX: u64 = 400 << 20;
const SUMS_MAX: usize = 64 << 10;
/// For a connection, and for each piece of an answer.
const ANSWER_LIMIT: Duration = Duration::from_secs(10);
const DOWNLOAD_LIMIT: Duration = Duration::from_secs(10 * 60);
/// GitHub sends a download on once.
const REDIRECTS: usize = 3;

const DAY_MS: u64 = 24 * 60 * 60_000;
/// Songs that can't be had fail one after the other: GitHub is not asked again so soon.
const AGAIN: Duration = Duration::from_secs(10 * 60);
/// Sooner when GitHub could not be reached, or stopped midway.
const AGAIN_CUT: Duration = Duration::from_secs(60);
/// How long a failed song waits for an update, which goes on without it.
const SONG_WAITS: Duration = Duration::from_secs(60);

/// In a version's folder once it passed its try: without it the folder is what a cut update left.
const READY: &str = ".ready";
/// When GitHub was last asked, in ms, by the PC's clock.
const CHECKED: &str = "checked";

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum UpdateError {
    /// GitHub could not be reached, or stopped midway.
    Network,
    /// An answer that isn't what GitHub gives.
    Answer,
    /// The checksums are not signed with yt-dlp's key.
    Signature,
    /// The download is not the one the checksums are of.
    Checksum,
    /// It didn't run, or is another version than it was said to be.
    SelfTest(String),
    Disk(String),
}

impl fmt::Display for UpdateError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            UpdateError::Network => write!(f, "GitHub could not be reached"),
            UpdateError::Answer => write!(f, "GitHub's answer was not understood"),
            UpdateError::Signature => write!(f, "the checksums are not signed by yt-dlp"),
            UpdateError::Checksum => write!(f, "the download is not the signed one"),
            UpdateError::SelfTest(e) => write!(f, "the new version did not run: {e}"),
            UpdateError::Disk(e) => write!(f, "it could not be saved: {e}"),
        }
    }
}

impl std::error::Error for UpdateError {}

impl From<std::io::Error> for UpdateError {
    fn from(e: std::io::Error) -> UpdateError {
        UpdateError::Disk(e.to_string())
    }
}

/// `2026.12.12`, or `2026.12.12.1`: only digits and dots, so that it can name a folder.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
struct Version(Vec<u32>, String);

impl Version {
    fn parse(text: &str) -> Option<Version> {
        let part = |p: &str| {
            let digits = (1..=9).contains(&p.len()) && p.bytes().all(|b| b.is_ascii_digit());
            digits.then(|| p.parse().ok()).flatten()
        };
        let parts = text.split('.').map(part).collect::<Option<Vec<u32>>>()?;
        (3..=4)
            .contains(&parts.len())
            .then(|| Version(parts, text.to_owned()))
    }
}

/// What the last look at GitHub left, while Prism runs.
#[derive(Default)]
struct Looked {
    /// A failed song doesn't look again before this.
    not_before: Option<Instant>,
    /// The version that failed its try, which is not downloaded again.
    refused: Option<Version>,
}

pub struct Updater {
    bundled: YtDlp,
    dir: PathBuf,
    source: Url,
    key: Vec<u8>,
    http: reqwest::Client,
    bundled_version: tokio::sync::OnceCell<Version>,
    /// Held while an update is looked for: one at a time.
    looked: tokio::sync::Mutex<Looked>,
}

impl Updater {
    /// `bundled` came with Prism and is never changed; `dir` is the updates' own.
    pub fn new(bundled: YtDlp, dir: PathBuf) -> Updater {
        Updater::with_source(bundled, dir, SOURCE, KEY)
    }

    /// The releases are `source`'s, signed with the RSA key of modulus `key`: https, or http on this PC (the tests').
    pub fn with_source(bundled: YtDlp, dir: PathBuf, source: &str, key: &[u8]) -> Updater {
        assert!(base_allowed(source), "{source} is not https");
        Updater {
            bundled,
            dir,
            source: Url::parse(source).expect("checked above"),
            key: key.to_vec(),
            http: reqwest::Client::builder()
                .connect_timeout(ANSWER_LIMIT)
                .read_timeout(ANSWER_LIMIT)
                .timeout(DOWNLOAD_LIMIT)
                // [Updater::get] follows them, checking each address.
                .redirect(reqwest::redirect::Policy::none())
                // Asked from two runtimes, and a kept connection ends with the one that made it.
                .pool_max_idle_per_host(0)
                .build()
                .expect("the HTTP client builds"),
            bundled_version: tokio::sync::OnceCell::new(),
            looked: tokio::sync::Mutex::default(),
        }
    }

    /// [Updater::daily], in the background.
    pub fn start(self: Arc<Self>) -> std::io::Result<()> {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        std::thread::Builder::new()
            .name("yt-dlp update".into())
            .spawn(move || rt.block_on(self.daily()))
            .map(drop)
    }

    /// Looks for a newer yt-dlp, unless that was done in the last day.
    pub async fn daily(&self) {
        let last = std::fs::read_to_string(self.dir.join(CHECKED))
            .ok()
            .and_then(|t| t.trim().parse::<u64>().ok());
        let now = now_ms();
        // A time still to come is from a clock that was wrong.
        if last.is_none_or(|l| l > now || now - l >= DAY_MS) {
            self.look().await;
        }
    }

    /// The yt-dlp to use now: the newest that passed its try, or the one that came with Prism.
    pub async fn current(&self) -> YtDlp {
        match self.ready().pop() {
            Some(v) if self.beats_bundled(&v).await => self.at(&v),
            _ => self.bundled.clone(),
        }
    }

    /// `used` could not get a song: another yt-dlp to try it with, if there is one now, and whether it is newer. It is
    /// older when `used` no longer runs. Dropping the future leaves the update going.
    pub async fn after_failure(self: &Arc<Self>, used: &YtDlp) -> Option<(YtDlp, bool)> {
        let me = self.clone();
        let look = tokio::spawn(async move { me.look().await });
        let _ = tokio::time::timeout(SONG_WAITS, look).await;
        let now = self.current().await;
        if now.exe == used.exe {
            return None;
        }
        let newer = self.version_of(&now).await > self.version_of(used).await;
        Some((now, newer))
    }

    async fn version_of(&self, tool: &YtDlp) -> Option<Version> {
        if tool.exe == self.bundled.exe {
            return self.version_of_bundled().await.cloned();
        }
        Version::parse(tool.exe.parent()?.file_name()?.to_str()?)
    }

    async fn look(&self) {
        let mut looked = self.looked.lock().await;
        if looked.not_before.is_some_and(|t| Instant::now() < t) {
            return;
        }
        match self.update(&mut looked).await {
            Ok(Some(v)) => eprintln!("Prism: yt-dlp is now {v}"),
            Ok(None) => {}
            Err(e) => eprintln!("Prism: yt-dlp was not updated: {e}"),
        }
    }

    /// Installs the newest release if it is newer than what is here, and says which it was.
    pub async fn check(&self) -> Result<Option<String>, UpdateError> {
        self.update(&mut *self.looked.lock().await).await
    }

    async fn update(&self, looked: &mut Looked) -> Result<Option<String>, UpdateError> {
        let done = self.newest(looked).await;
        let wait = match done {
            Err(UpdateError::Network) => AGAIN_CUT,
            _ => AGAIN,
        };
        looked.not_before = Some(Instant::now() + wait);
        done
    }

    async fn newest(&self, looked: &mut Looked) -> Result<Option<String>, UpdateError> {
        let have = self.working().await?;
        let latest = self.latest().await?;
        if have.is_some_and(|h| h >= latest) || looked.refused.as_ref() == Some(&latest) {
            self.note_checked();
            return Ok(None);
        }
        if let Err(e) = self.install(&latest).await {
            self.remove(&latest).await;
            if matches!(e, UpdateError::SelfTest(_)) {
                looked.refused = Some(latest);
                self.note_checked();
            }
            return Err(e);
        }
        // The one before stays, to go back to; what cut updates left doesn't.
        let ready = self.ready();
        let kept = &ready[ready.len().saturating_sub(2)..];
        for old in self.folders().iter().filter(|v| !kept.contains(v)) {
            self.remove(old).await;
        }
        self.note_checked();
        Ok(Some(latest.1))
    }

    /// Not being able to write it only means that GitHub is asked again at the next start.
    fn note_checked(&self) {
        let _ = std::fs::create_dir_all(&self.dir);
        let _ = std::fs::write(self.dir.join(CHECKED), now_ms().to_string());
    }

    /// The version in use, after going back past those that no longer run.
    async fn working(&self) -> Result<Option<Version>, UpdateError> {
        while let Some(v) = self.ready().pop() {
            if !self.beats_bundled(&v).await {
                break;
            }
            if self.try_out(&v).await.is_ok() {
                return Ok(Some(v));
            }
            // Not ready any more, or this would try it for ever.
            std::fs::remove_file(self.folder(&v).join(READY))?;
            self.remove(&v).await;
        }
        Ok(self.version_of_bundled().await.cloned())
    }

    /// Asked for once; again if it didn't say.
    async fn version_of_bundled(&self) -> Option<&Version> {
        let ask = || async {
            let says = self.bundled.version().await.map_err(drop)?;
            Version::parse(&says).ok_or(())
        };
        self.bundled_version.get_or_try_init(ask).await.ok()
    }

    async fn beats_bundled(&self, v: &Version) -> bool {
        self.version_of_bundled().await.is_none_or(|b| b < v)
    }

    fn folder(&self, v: &Version) -> PathBuf {
        self.dir.join(&v.1)
    }

    fn at(&self, v: &Version) -> YtDlp {
        let name = self.bundled.exe.file_name().unwrap_or_default();
        YtDlp {
            exe: self.folder(v).join(name),
            qjs: self.bundled.qjs.clone(),
        }
    }

    /// The versions that passed their try and are still there, oldest first.
    fn ready(&self) -> Vec<Version> {
        let mut all = self.folders();
        all.retain(|v| self.folder(v).join(READY).is_file() && self.at(v).exe.is_file());
        all.sort();
        all
    }

    /// Every version's folder, ready or not.
    fn folders(&self) -> Vec<Version> {
        std::fs::read_dir(&self.dir)
            .into_iter()
            .flatten()
            .filter_map(|e| Version::parse(e.ok()?.file_name().to_str()?))
            .collect()
    }

    /// What Windows won't let go of now is left; without [READY] it is not used.
    async fn remove(&self, v: &Version) {
        let folder = self.folder(v);
        // Off the player's thread.
        let gone = tokio::task::spawn_blocking(move || {
            let _ = std::fs::remove_file(folder.join(READY));
            let _ = std::fs::remove_dir_all(folder);
        });
        let _ = gone.await;
    }

    /// The newest stable release, from where GitHub's "latest" page leads: its API allows few asks an hour.
    async fn latest(&self) -> Result<Version, UpdateError> {
        let answer = self.ask(self.address("releases/latest")).await?;
        redirect(&answer)
            .and_then(|to| Version::parse(to.path().rsplit_once("/releases/tag/")?.1))
            .ok_or(UpdateError::Answer)
    }

    async fn install(&self, v: &Version) -> Result<(), UpdateError> {
        let file = |name: &str| self.address(&format!("releases/download/{}/{name}", v.1));
        let sums = self.get(file(SUMS), SUMS_MAX).await?;
        let signature = self.get(file(&format!("{SUMS}.sig")), SUMS_MAX).await?;
        if !is_signed(&sums, &signature, &self.key) {
            return Err(UpdateError::Signature);
        }
        let of_asset = |l: &str| Some(l.strip_suffix(ASSET)?.strip_suffix("  ")?.to_owned());
        let want = String::from_utf8_lossy(&sums)
            .lines()
            .find_map(of_asset)
            .ok_or(UpdateError::Checksum)?;
        let zip = self.get(file(ASSET), ASSET_MAX).await?;
        self.remove(v).await;
        let to = self.folder(v);
        // Off the player's thread.
        tokio::task::spawn_blocking(move || {
            let got = Sha256::digest(&zip);
            let got: String = got.iter().map(|b| format!("{b:02x}")).collect();
            if got != want {
                return Err(UpdateError::Checksum);
            }
            unpack(&zip, &to)
        })
        .await
        .map_err(|e| UpdateError::Disk(e.to_string()))??;
        self.try_out(v).await?;
        Ok(std::fs::write(self.folder(v).join(READY), "")?)
    }

    /// Twice before it counts as broken: a busy PC can make a good one late.
    async fn try_out(&self, v: &Version) -> Result<(), UpdateError> {
        match self.try_once(v).await {
            Ok(()) => Ok(()),
            Err(_) => self.try_once(v).await,
        }
    }

    /// The checksums don't say which release they are of: an old one passed off as new is caught here.
    async fn try_once(&self, v: &Version) -> Result<(), UpdateError> {
        let tool = self.at(v);
        let failed = |e: StreamError| UpdateError::SelfTest(e.to_string());
        let says = tool.version().await.map_err(failed)?;
        if says != v.1 {
            return Err(UpdateError::SelfTest(format!("it says it is {says}")));
        }
        tool.takes_our_options().await.map_err(failed)
    }

    fn address(&self, path: &str) -> Url {
        let mut url = self.source.clone();
        url.set_path(&format!("{}/{path}", url.path().trim_end_matches('/')));
        url
    }

    async fn ask(&self, url: Url) -> Result<reqwest::Response, UpdateError> {
        // GitHub, and where it keeps its files.
        let files = url.scheme() == "https"
            && url
                .host_str()
                .is_some_and(|h| h.ends_with(".githubusercontent.com"));
        if !files && url.origin() != self.source.origin() {
            return Err(UpdateError::Answer);
        }
        let sent = self.http.get(url).send().await;
        sent.map_err(|_| UpdateError::Network)
    }

    /// The whole of `url`, at most `most` bytes.
    async fn get(&self, mut url: Url, most: usize) -> Result<Vec<u8>, UpdateError> {
        for _ in 0..=REDIRECTS {
            let mut answer = self.ask(url).await?;
            if let Some(to) = redirect(&answer) {
                url = to;
                continue;
            }
            if answer.status() != 200 {
                return Err(UpdateError::Answer);
            }
            let mut got = Vec::new();
            while let Some(piece) = answer.chunk().await.map_err(|_| UpdateError::Network)? {
                if got.len() + piece.len() > most {
                    return Err(UpdateError::Answer);
                }
                got.extend_from_slice(&piece);
            }
            return Ok(got);
        }
        Err(UpdateError::Answer)
    }
}

fn redirect(answer: &reqwest::Response) -> Option<Url> {
    if !answer.status().is_redirection() {
        return None;
    }
    let to = answer.headers().get("location")?.to_str().ok()?;
    answer.url().join(to).ok()
}

/// Whether `signature` is one by the RSA key of modulus `key` over `data`: an OpenPGP v4 signature of a file, with
/// SHA-512 (RFC 4880, 5.2), the only kind yt-dlp's releases have. What is read here only goes into what RSA then
/// checks, so a made-up field can't make a signature pass.
fn is_signed(data: &[u8], signature: &[u8], key: &[u8]) -> bool {
    let Some((signed, number)) = signature_parts(signature) else {
        return false;
    };
    let Some(zeros) = key.len().checked_sub(number.len()) else {
        return false;
    };
    let mut message = data.to_vec();
    message.extend_from_slice(signed);
    message.extend_from_slice(&[4, 0xff]);
    message.extend_from_slice(&(signed.len() as u32).to_be_bytes());
    // OpenPGP leaves out the number's leading zeros.
    let mut padded = vec![0; zeros];
    padded.extend_from_slice(number);
    let key = RsaPublicKeyComponents {
        n: key,
        e: &[1, 0, 1],
    };
    key.verify(&RSA_PKCS1_2048_8192_SHA512, &message, &padded)
        .is_ok()
}

/// The part of the packet that is signed with the file, and RSA's number.
fn signature_parts(signature: &[u8]) -> Option<(&[u8], &[u8])> {
    let size = |two: &[u8; 2]| usize::from(u16::from_be_bytes(*two));
    // An old-format signature packet with a two-byte length, and nothing after it.
    let (length, packet) = signature.strip_prefix(&[0x89])?.split_first_chunk()?;
    if size(length) != packet.len() {
        return None;
    }
    // Version 4, over a file, RSA, SHA-512.
    let (fields, _) = packet.strip_prefix(&[4, 0, 1, 10])?.split_first_chunk()?;
    let (signed, rest) = packet.split_at_checked(6 + size(fields))?;
    let (unsigned, rest) = rest.split_first_chunk()?;
    // After the unsigned fields, the hash's first two bytes, which only save a check.
    let (bits, number) = rest.get(size(unsigned) + 2..)?.split_first_chunk()?;
    (size(bits).div_ceil(8) == number.len()).then_some((signed, number))
}

fn unpack(zip: &[u8], to: &Path) -> Result<(), UpdateError> {
    let bad = |e: zip::result::ZipError| UpdateError::Disk(e.to_string());
    let mut zip = zip::ZipArchive::new(Cursor::new(zip)).map_err(bad)?;
    let mut left = UNPACKED_MAX;
    for i in 0..zip.len() {
        let mut entry = zip.by_index(i).map_err(bad)?;
        // `None` for a path that leads out of the folder.
        let path = to.join(entry.enclosed_name().ok_or(UpdateError::Answer)?);
        if entry.is_dir() {
            std::fs::create_dir_all(path)?;
            continue;
        }
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let mut file = std::fs::File::create(path)?;
        left -= std::io::copy(&mut (&mut entry).take(left), &mut file)?;
        if left == 0 {
            return Err(UpdateError::Answer);
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use sha1::Sha1;

    const REAL: &[u8] = include_bytes!("../tests/fixtures/yt-dlp-update/SHA2-256SUMS");
    const REAL_SIG: &[u8] = include_bytes!("../tests/fixtures/yt-dlp-update/SHA2-256SUMS.sig");

    /// The fingerprint names the whole key: its kind, when it was made, and both numbers.
    #[test]
    fn d018_the_pinned_key_is_yt_dlps() {
        let mut key = vec![4];
        key.extend(1_677_455_406u32.to_be_bytes());
        key.extend([1, 0x10, 0x00]);
        key.extend(KEY);
        key.extend([0, 17, 1, 0, 1]);
        let mut whole = vec![0x99];
        whole.extend((key.len() as u16).to_be_bytes());
        whole.extend(key);
        let print = Sha1::digest(&whole);
        let print: String = print.iter().map(|b| format!("{b:02X}")).collect();
        assert_eq!(print, "AC0CBBE6848D6A873464AF4E57CF65933B5A7581");
    }

    /// yt-dlp 2026.12.12's own files, as GitHub gave them on 2026-12-31.
    #[test]
    fn d018_a_real_releases_signature_holds_and_any_change_breaks_it() {
        assert!(is_signed(REAL, REAL_SIG, KEY));
        let mut other = REAL.to_vec();
        other[0] ^= 1;
        assert!(!is_signed(&other, REAL_SIG, KEY));
        assert!(!is_signed(&REAL[1..], REAL_SIG, KEY));
        for end in 0..REAL_SIG.len() {
            assert!(!is_signed(REAL, &REAL_SIG[..end], KEY), "cut at {end}");
        }
        // The unsigned fields' content (the key's id) and the hash's first two bytes may change; nothing else.
        let (signed, _) = signature_parts(REAL_SIG).unwrap();
        let unsigned = 3 + signed.len() + 2..REAL_SIG.len() - 512 - 2;
        assert_eq!(unsigned.len(), 10 + 2);
        for i in (0..REAL_SIG.len()).filter(|i| !unsigned.contains(i)) {
            let mut sig = REAL_SIG.to_vec();
            sig[i] ^= 0x80;
            assert!(!is_signed(REAL, &sig, KEY), "byte {i}");
        }
        let longer = [REAL_SIG, &[0]].concat();
        assert!(!is_signed(REAL, &longer, KEY));
    }

    #[test]
    fn d018_versions_are_only_digits_and_dots_and_in_order() {
        let v = |t| Version::parse(t).unwrap();
        assert!(v("2026.11.23") < v("2026.12.06"));
        assert!(v("2026.12.12") < v("2026.12.12.1"));
        assert!(v("2026.12.31") < v("2027.01.01"));
        for bad in [
            "",
            "2026.12",
            "2026.12.12.1.2",
            "2026.12.+1",
            "2026..12",
            "nightly",
            r"..\..\x",
            "2026.12.12/..",
        ] {
            assert_eq!(Version::parse(bad), None, "{bad}");
        }
    }
}

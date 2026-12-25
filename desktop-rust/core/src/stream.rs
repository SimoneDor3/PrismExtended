//! Finding a song's audio stream. Today the yt-dlp fallback only (D-021); the visionOS request that goes first is
//! ported in S2.1, with the URL cache, pre-resolve and a time limit.

use std::ffi::OsString;
use std::path::PathBuf;
use std::process::Command;

/// A YouTube video id: 11 of `[A-Za-z0-9_-]`. Checked before an id reaches another process.
pub fn is_video_id(id: &str) -> bool {
    id.len() == 11
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// An `https://` URL on YouTube's stream servers (`*.googlevideo.com`), the only place mpv is sent to.
pub fn is_stream_url(url: &str) -> bool {
    url.strip_prefix("https://")
        .and_then(|rest| rest.split(['/', '?', ':']).next())
        .is_some_and(|host| host.ends_with(".googlevideo.com"))
}

#[derive(Debug, Clone)]
pub struct YtDlp {
    pub exe: PathBuf,
    /// QuickJS-NG, which yt-dlp solves YouTube's challenges with (D-018; S0.3 found Deno's answers refused).
    pub qjs: PathBuf,
}

impl YtDlp {
    /// The arguments for `id`'s best audio URL: no user config, no fetched scripts (the release bundles its solver),
    /// only the given runtime, and the id after `--` (an id may start with `-`).
    pub fn args(&self, id: &str) -> Vec<OsString> {
        let mut runtime = OsString::from("quickjs:");
        runtime.push(&self.qjs);
        let mut a: Vec<OsString> = [
            "--ignore-config",
            "--no-playlist",
            "--no-warnings",
            "--no-remote-components",
            "--no-plugin-dirs",
            "--no-js-runtimes",
        ]
        .map(OsString::from)
        .into();
        a.extend([OsString::from("--js-runtimes"), runtime]);
        a.extend(["-f", "bestaudio", "--get-url", "--", id].map(OsString::from));
        a
    }

    /// `id`'s audio stream URL.
    // ponytail: blocking and no time limit; S2.1 runs it off the UI thread with a deadline.
    pub fn audio_url(&self, id: &str) -> Result<String, String> {
        if !is_video_id(id) {
            return Err(format!("not a video id: {id:?}"));
        }
        let mut cmd = Command::new(&self.exe);
        cmd.args(self.args(id));
        #[cfg(windows)]
        std::os::windows::process::CommandExt::creation_flags(&mut cmd, 0x0800_0000); // CREATE_NO_WINDOW
        let out = cmd
            .output()
            .map_err(|e| format!("{}: {e}", self.exe.display()))?;
        let stdout = String::from_utf8_lossy(&out.stdout);
        match stdout.lines().next() {
            Some(url) if out.status.success() && is_stream_url(url) => Ok(url.to_owned()),
            _ => Err(String::from_utf8_lossy(&out.stderr)
                .lines()
                .last()
                .unwrap_or("yt-dlp failed")
                .to_owned()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_ids_are_eleven_safe_characters() {
        for ok in ["dQw4w9WgXcQ", "-abc_DEF123", "___________"] {
            assert!(is_video_id(ok), "{ok}");
        }
        for bad in [
            "",
            "dQw4w9WgXc",
            "dQw4w9WgXcQQ",
            "dQw4w9WgX Q",
            "dQw4w9WgX;Q",
            "../../etc/p",
            "dQw4w9WgXcé",
        ] {
            assert!(!is_video_id(bad), "{bad}");
        }
    }

    #[test]
    fn the_id_comes_last_after_a_double_dash_and_only_the_given_runtime_is_on() {
        let y = YtDlp {
            exe: "yt-dlp.exe".into(),
            qjs: r"C:\v\qjs.exe".into(),
        };
        let a = y.args("-abc_DEF123");
        let s: Vec<&str> = a.iter().map(|a| a.to_str().unwrap()).collect();
        assert_eq!(&s[s.len() - 2..], ["--", "-abc_DEF123"]);
        let no = s.iter().position(|a| *a == "--no-js-runtimes").unwrap();
        assert_eq!(
            &s[no + 1..no + 3],
            ["--js-runtimes", r"quickjs:C:\v\qjs.exe"]
        );
        assert!(s.contains(&"--ignore-config") && s.contains(&"--no-remote-components"));
    }

    #[test]
    fn only_googlevideo_https_urls_are_streams() {
        assert!(is_stream_url(
            "https://rr4---sn-4g5e6nzl.googlevideo.com/videoplayback?expire=1"
        ));
        for bad in [
            "http://rr4.googlevideo.com/videoplayback",
            "https://googlevideo.com.evil.example/x",
            "https://evil.example/?u=.googlevideo.com",
            "https://127.0.0.1/videoplayback",
            "file:///C:/x.googlevideo.com",
        ] {
            assert!(!is_stream_url(bad), "{bad}");
        }
    }

    #[test]
    fn a_bad_id_never_starts_yt_dlp() {
        let y = YtDlp {
            exe: "does-not-exist.exe".into(),
            qjs: "qjs.exe".into(),
        };
        assert_eq!(
            y.audio_url("--exec calc"),
            Err("not a video id: \"--exec calc\"".into())
        );
    }
}

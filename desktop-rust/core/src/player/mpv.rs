//! libmpv (D-003), loaded from `libmpv-2.dll` at run time: no import library to build, and `core` still builds
//! and tests where mpv is absent. Only the client API calls Prism uses are bound (mpv/client.h, API 2.x).

use libloading::Library;
use std::ffi::{CStr, CString, c_char, c_double, c_int, c_void};
use std::path::Path;
use std::ptr;
use std::sync::Arc;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Error(pub String);

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;

#[repr(C)]
struct Handle {
    _private: [u8; 0],
}

#[repr(C)]
struct RawEvent {
    event_id: c_int,
    error: c_int,
    reply_userdata: u64,
    data: *mut c_void,
}

#[repr(C)]
struct RawLog {
    prefix: *const c_char,
    level: *const c_char,
    text: *const c_char,
    log_level: c_int,
}

#[repr(C)]
struct RawEndFile {
    reason: c_int,
    error: c_int,
}

struct Api {
    _lib: Library,
    create: unsafe extern "C" fn() -> *mut Handle,
    initialize: unsafe extern "C" fn(*mut Handle) -> c_int,
    set_option_string: unsafe extern "C" fn(*mut Handle, *const c_char, *const c_char) -> c_int,
    set_property_string: unsafe extern "C" fn(*mut Handle, *const c_char, *const c_char) -> c_int,
    get_property_string: unsafe extern "C" fn(*mut Handle, *const c_char) -> *mut c_char,
    command: unsafe extern "C" fn(*mut Handle, *const *const c_char) -> c_int,
    request_log_messages: unsafe extern "C" fn(*mut Handle, *const c_char) -> c_int,
    wait_event: unsafe extern "C" fn(*mut Handle, c_double) -> *mut RawEvent,
    free: unsafe extern "C" fn(*mut c_void),
    terminate_destroy: unsafe extern "C" fn(*mut Handle),
    error_string: unsafe extern "C" fn(c_int) -> *const c_char,
}

/// Loads libmpv from `dll`, an absolute path. Its own DLLs come from its folder and System32 only, never the
/// current folder or PATH. Windows keeps one copy loaded however many players open it.
fn load(dll: &Path) -> Result<Arc<Api>> {
    if !dll.is_absolute() {
        return Err(Error(format!("{}: not an absolute path", dll.display())));
    }
    const SEARCH: u32 = 0x0000_0100 | 0x0000_1000; // LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | _DEFAULT_DIRS
    unsafe {
        let lib: Library = libloading::os::windows::Library::load_with_flags(dll, SEARCH)
            .map_err(|e| Error(format!("{}: {e}", dll.display())))?
            .into();
        macro_rules! sym {
            ($name:literal) => {
                *lib.get(concat!($name, "\0").as_bytes())
                    .map_err(|e| Error(format!("{}: {e}", $name)))?
            };
        }
        Ok(Arc::new(Api {
            create: sym!("mpv_create"),
            initialize: sym!("mpv_initialize"),
            set_option_string: sym!("mpv_set_option_string"),
            set_property_string: sym!("mpv_set_property_string"),
            get_property_string: sym!("mpv_get_property_string"),
            command: sym!("mpv_command"),
            request_log_messages: sym!("mpv_request_log_messages"),
            wait_event: sym!("mpv_wait_event"),
            free: sym!("mpv_free"),
            terminate_destroy: sym!("mpv_terminate_destroy"),
            error_string: sym!("mpv_error_string"),
            _lib: lib,
        }))
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EndReason {
    Eof,
    Stop,
    Quit,
    Error,
    Redirect,
    Other(i32),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Event {
    StartFile,
    FileLoaded,
    /// Playback (re)started after a load or seek: the first audio is on its way out.
    PlaybackRestart,
    EndFile {
        reason: EndReason,
        error: String,
    },
    Log {
        level: String,
        prefix: String,
        text: String,
    },
    Shutdown,
    Other(i32),
}

/// One mpv player. A crossfade runs two of these side by side (mpv has no cross-file fade).
pub struct Mpv {
    api: Arc<Api>,
    h: *mut Handle,
}

// A handle may move to another thread (client.h, "Thread safety"). Not Sync: only one thread may wait for
// events, since each wait frees the event before.
unsafe impl Send for Mpv {}

fn c(s: &str) -> Result<CString> {
    CString::new(s).map_err(|_| Error(format!("NUL in {s:?}")))
}

fn text(p: *const c_char) -> String {
    if p.is_null() {
        String::new()
    } else {
        unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
    }
}

impl Mpv {
    /// A new player from `dll` with `options` set before start. Always: no yt-dlp (Prism resolves streams itself,
    /// D-021), no config files, scripts or key bindings. A stream that turns out to be a playlist can't point mpv to
    /// a file, a Windows share or plain HTTP: only ffmpeg reads what is loaded, and it opens nothing but HTTPS itself.
    /// A server's redirect is still followed.
    pub fn new(dll: &Path, options: &[(&str, &str)]) -> Result<Mpv> {
        let api = load(dll)?;
        let h = unsafe { (api.create)() };
        if h.is_null() {
            return Err(Error("mpv_create failed".into()));
        }
        let mpv = Mpv { api, h };
        let locked = [
            ("ytdl", "no"),
            ("config", "no"),
            ("load-scripts", "no"),
            ("input-default-bindings", "no"),
            ("tls-verify", "yes"),
            // Not mpv's own playlists and EDL, which open other links.
            ("demuxer", "lavf"),
            (
                "demuxer-lavf-o",
                "protocol_whitelist=[https,tls,tcp,crypto]",
            ),
        ];
        for (k, v) in locked.iter().chain(options) {
            let (k, v) = (c(k)?, c(v)?);
            mpv.check(
                unsafe { (mpv.api.set_option_string)(h, k.as_ptr(), v.as_ptr()) },
                "option",
            )?;
        }
        mpv.check(unsafe { (mpv.api.initialize)(h) }, "initialize")?;
        Ok(mpv)
    }

    fn check(&self, code: c_int, what: &str) -> Result<()> {
        if code >= 0 {
            Ok(())
        } else {
            Err(Error(format!(
                "{what}: {}",
                text(unsafe { (self.api.error_string)(code) })
            )))
        }
    }

    /// Runs an mpv command, e.g. `["loadfile", path]`. Arguments go to mpv as they are: no shell, no parsing.
    pub fn command(&self, args: &[&str]) -> Result<()> {
        let owned = args.iter().map(|a| c(a)).collect::<Result<Vec<_>>>()?;
        let mut ptrs: Vec<*const c_char> = owned.iter().map(|a| a.as_ptr()).collect();
        ptrs.push(ptr::null());
        self.check(
            unsafe { (self.api.command)(self.h, ptrs.as_ptr()) },
            args.first().copied().unwrap_or("command"),
        )
    }

    pub fn set(&self, name: &str, value: &str) -> Result<()> {
        let (k, v) = (c(name)?, c(value)?);
        self.check(
            unsafe { (self.api.set_property_string)(self.h, k.as_ptr(), v.as_ptr()) },
            name,
        )
    }

    pub fn get(&self, name: &str) -> Option<String> {
        let k = c(name).ok()?;
        let p = unsafe { (self.api.get_property_string)(self.h, k.as_ptr()) };
        if p.is_null() {
            return None;
        }
        let s = text(p);
        unsafe { (self.api.free)(p.cast()) };
        Some(s)
    }

    /// Sends mpv's log at `level` and above (`"warn"`, `"error"`, ...) as [`Event::Log`].
    pub fn log_from(&self, level: &str) -> Result<()> {
        let l = c(level)?;
        self.check(
            unsafe { (self.api.request_log_messages)(self.h, l.as_ptr()) },
            "log",
        )
    }

    /// The next event, or `None` after `timeout` seconds with nothing.
    pub fn wait(&self, timeout: f64) -> Option<Event> {
        // The event stays valid until the next wait on this handle; it is copied out before that.
        let e = unsafe { &*(self.api.wait_event)(self.h, timeout) };
        Some(match e.event_id {
            0 => return None,
            1 => Event::Shutdown,
            2 => {
                let l = unsafe { &*(e.data as *const RawLog) };
                Event::Log {
                    level: text(l.level),
                    prefix: text(l.prefix),
                    text: text(l.text).trim_end().to_owned(),
                }
            }
            6 => Event::StartFile,
            7 => {
                let f = unsafe { &*(e.data as *const RawEndFile) };
                let reason = match f.reason {
                    0 => EndReason::Eof,
                    2 => EndReason::Stop,
                    3 => EndReason::Quit,
                    4 => EndReason::Error,
                    5 => EndReason::Redirect,
                    r => EndReason::Other(r),
                };
                let error = if f.error < 0 {
                    text(unsafe { (self.api.error_string)(f.error) })
                } else {
                    String::new()
                };
                Event::EndFile { reason, error }
            }
            8 => Event::FileLoaded,
            21 => Event::PlaybackRestart,
            id => Event::Other(id),
        })
    }
}

impl Drop for Mpv {
    fn drop(&mut self) {
        unsafe { (self.api.terminate_destroy)(self.h) }
    }
}

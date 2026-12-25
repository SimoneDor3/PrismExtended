//! One Prism per data folder: two would fight over the link's port and the database. The first holds `prism.lock`
//! open for as long as it runs, so Windows frees it even after a crash; the next one shows the first's window.

use std::fs::{File, OpenOptions};
use std::io::{self, Write};
use std::path::Path;

pub const LOCK_FILE: &str = "prism.lock";

/// This process is the folder's one Prism until it drops this.
#[derive(Debug)]
pub struct Only(#[expect(dead_code, reason = "held, never read")] File);

#[derive(Debug)]
pub enum Taken {
    /// Another Prism runs, with this process id (`None` when it has not written it yet).
    By(Option<u32>),
    Io(io::Error),
}

#[cfg(windows)]
pub fn claim(dir: &Path) -> Result<Only, Taken> {
    use std::os::windows::fs::OpenOptionsExt;
    use windows_sys::Win32::Foundation::ERROR_SHARING_VIOLATION;
    use windows_sys::Win32::Storage::FileSystem::FILE_SHARE_READ;

    std::fs::create_dir_all(dir).map_err(Taken::Io)?;
    let path = dir.join(LOCK_FILE);
    // Others may read it, and nobody else may open it to write. Emptied only once it is ours.
    let opened = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(false)
        .share_mode(FILE_SHARE_READ)
        .open(&path);
    match opened {
        Ok(mut f) => {
            f.set_len(0).map_err(Taken::Io)?;
            write!(f, "{}", std::process::id()).map_err(Taken::Io)?;
            Ok(Only(f))
        }
        Err(e) if e.raw_os_error() == Some(ERROR_SHARING_VIOLATION as i32) => Err(Taken::By(
            std::fs::read_to_string(&path)
                .ok()
                .and_then(|s| s.parse().ok()),
        )),
        Err(e) => Err(Taken::Io(e)),
    }
}

/// Brings the visible window of process `pid` to the front, restored if minimised. False when it has none.
#[cfg(windows)]
pub fn show(pid: u32) -> bool {
    use windows_sys::Win32::Foundation::{HWND, LPARAM};
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        EnumWindows, GetWindowTextLengthW, GetWindowThreadProcessId, IsIconic, IsWindowVisible,
        SW_RESTORE, SetForegroundWindow, ShowWindow,
    };
    use windows_sys::core::BOOL;

    struct Search {
        pid: u32,
        found: HWND,
    }
    unsafe extern "system" fn each(w: HWND, search: LPARAM) -> BOOL {
        // SAFETY: `search` is the `Search` below, which outlives the enumeration that calls this.
        let s = unsafe { &mut *(search as *mut Search) };
        let mut pid = 0;
        // SAFETY: `w` comes from the enumeration, and `pid` outlives the call.
        let ours = unsafe {
            GetWindowThreadProcessId(w, &mut pid);
            pid == s.pid && IsWindowVisible(w) != 0 && GetWindowTextLengthW(w) > 0
        };
        if ours {
            s.found = w;
        }
        (!ours).into()
    }
    let mut s = Search {
        pid,
        found: std::ptr::null_mut(),
    };
    // SAFETY: `each` has the signature asked for and `s` outlives the call.
    unsafe { EnumWindows(Some(each), (&raw mut s) as LPARAM) };
    if s.found.is_null() {
        return false;
    }
    // SAFETY: a window handle; one closed meanwhile makes these calls fail, nothing more.
    unsafe {
        if IsIconic(s.found) != 0 {
            ShowWindow(s.found, SW_RESTORE);
        }
        SetForegroundWindow(s.found) != 0
    }
}

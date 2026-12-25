//! One Prism per data folder (found missing at CP1).

use prism_desktop::single::{LOCK_FILE, Taken, claim, show};
use std::path::PathBuf;

fn dir(name: &str) -> PathBuf {
    let d = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join(name);
    let _ = std::fs::remove_dir_all(&d);
    d
}

#[test]
fn a_second_prism_is_refused_and_told_who_runs() {
    let d = dir("single-second");
    let _first = claim(&d).expect("the first one starts, and makes the folder");
    match claim(&d) {
        Err(Taken::By(pid)) => assert_eq!(pid, Some(std::process::id())),
        other => panic!("{other:?}"),
    }
}

#[test]
fn a_closed_or_crashed_prism_leaves_the_folder_free() {
    let d = dir("single-freed");
    drop(claim(&d).unwrap());
    assert!(d.join(LOCK_FILE).exists(), "the file stays, unlocked");
    // A longer id left by a crash is not mixed with this one's.
    std::fs::write(d.join(LOCK_FILE), "99999999999999").unwrap();
    let _again = claim(&d).expect("free again");
    let said = std::fs::read_to_string(d.join(LOCK_FILE)).unwrap();
    assert_eq!(said, std::process::id().to_string());
}

#[test]
fn two_folders_run_side_by_side() {
    let _a = claim(&dir("single-a")).unwrap();
    let _b = claim(&dir("single-b")).unwrap();
}

#[test]
fn a_folder_that_cannot_be_made_is_an_io_error() {
    let d = dir("single-file");
    std::fs::write(&d, "a file")
        .or_else(|_| {
            std::fs::create_dir_all(d.parent().unwrap())?;
            std::fs::write(&d, "a file")
        })
        .unwrap();
    assert!(matches!(claim(&d), Err(Taken::Io(_))));
    std::fs::remove_file(&d).unwrap();
}

#[test]
fn a_process_without_a_window_shows_nothing() {
    assert!(!show(std::process::id()));
}

//! Whether this PC has a network.

/// False only when Windows sees no network at all. As on Android, "no internet" is not believed: Windows says so on
/// some networks that work.
pub fn online() -> bool {
    #[cfg(windows)]
    {
        use windows_sys::Win32::NetworkManagement::IpHelper::GetNetworkConnectivityHint;
        use windows_sys::Win32::Networking::WinSock::{
            NL_NETWORK_CONNECTIVITY_HINT, NetworkConnectivityLevelHintNone,
        };
        let mut hint = NL_NETWORK_CONNECTIVITY_HINT::default();
        // SAFETY: `hint` is a valid place for the answer, and lives through the call.
        let failed = unsafe { GetNetworkConnectivityHint(&mut hint) };
        failed != 0 || hint.ConnectivityLevel != NetworkConnectivityLevelHintNone
    }
    #[cfg(not(windows))]
    true
}

#[cfg(all(test, windows))]
mod tests {
    /// Tests may run without a network; that Windows answers at all is what is checked.
    #[test]
    fn f005_ac009_windows_says_whether_there_is_a_network() {
        use windows_sys::Win32::NetworkManagement::IpHelper::GetNetworkConnectivityHint;
        let mut hint = Default::default();
        assert_eq!(unsafe { GetNetworkConnectivityHint(&mut hint) }, 0);
        assert!(
            (1..=5).contains(&hint.ConnectivityLevel),
            "{}",
            hint.ConnectivityLevel
        );
        super::online();
    }
}

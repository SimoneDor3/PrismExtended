# Log

## Moves
- 2026-12-24: bring the fork to 1.9.0 with the podcasts kept, then decide on the Rust desktop. Changed to: also bring the podcasts to upstream's Windows app, and keep finishing the Rust one in view, as a trial of Chef.
- 2026-12-25: merge 1.9.0 into the Rust app's branch and move it to `desktop-rust/`. Agreed.
- 2026-12-25: start M2 (Listen) with one Prism per data folder, then the stream and the engine. Agreed.
- 2026-12-25: the queue and its radio (S2.2), before the player and search. Agreed.
- 2026-12-25: the stream retry (S2.3), then one review of engine, queue and retry. Agreed.

## Friction
- 2026-12-24: the daily fork release stopped for five days on one conflict (Settings.kt) and opened an issue each day while the run said "success".
- 2026-12-24: this PC has only JDK 21.0.5; 1.9.0 asks for 17. Tests ran on 21 through a local override, without the Sing engine's.
- 2026-12-24: the podcast tests all passed while New episodes missed a show just added; opening the real app showed it in a minute.
- 2026-12-24: the review found eight more faults in the podcast work after its tests passed. Each has a test now.
- 2026-12-24: the Android emulator crashes on this PC shortly after Prism opens, so the phone pages need a real phone.
- 2026-12-25: `HardeningTest.clipReadingStopsWhenCancelled` (upstream's, a 100 ms limit) fails in full Windows runs beside the Android suite and passes alone.
- 2026-12-25: the Rust checks on GitHub failed on a test race that never showed here: two tests used the same port one after the other.
- 2026-12-25: one live run in about ten stopped on a refused link while every local test passed; running the live test many times found why.
- 2026-12-25: the review of engine, queue and retry found eight bugs and a security hole that 733 green tests had missed: cases no test had tried, such as an end that mpv tells late or a cut in the first bytes.

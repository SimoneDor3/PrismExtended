# Prism, the fork
For the owner: upstream Prism on Android and Windows with the fork's podcasts, and Prism Desktop, a Windows app in Rust.

## Now
- Feature: Catch up with upstream 1.9.1
- Size: small
- Step: review
- Turn: chef
- Why: 1.9.1 is merged on the local branch `fix/catch-up-1.9.1`, not pushed. Next: `code-review`, try the podcast search in the real app, then the pull request, which replaces number 48. Android: 5862 tests, the 2 that failed pass alone. Core: 484 pass. Windows: 2375 tests, 2 fail, and both fail the same on plain upstream 1.9.1 with this PC's JDK 21 (`LiveViewUiTest`, `StartArchiveTest`); `SingEngineTest` left out, it crashes on that JDK.

## Tickets

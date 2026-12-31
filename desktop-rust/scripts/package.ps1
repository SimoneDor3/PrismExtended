# Makes Prism Desktop as a folder that runs without building it: the program, what it runs beside (fetch-deps.ps1's
# pinned files) and every licence. An older one in its place is replaced; the listener's data is not in it.
# Outfit is inside the program; Android's other fonts come when a setting can choose them.
param([string]$Out = (Join-Path $PSScriptRoot '..\target\package\Prism Desktop'))
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$Out = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out).TrimEnd('\')
$new = "$Out.prism-new"; $old = "$Out.prism-old"
if ((Test-Path $Out) -and (Get-ChildItem $Out -Force) -and -not (Test-Path (Join-Path $Out 'prism-desktop.exe'))) {
    throw "$Out holds something other than Prism Desktop: choose another folder"
}
# Windows would let a running Prism's folder be moved, and then not removed; the program itself can't be written to.
function Assert-Closed {
    $exe = Join-Path $Out 'prism-desktop.exe'
    if (-not (Test-Path $exe)) { return }
    try { [IO.File]::Open($exe, 'Open', 'ReadWrite', 'None').Dispose() }
    catch { throw "$Out is in use: close Prism and run this again" }
}
Assert-Closed

& (Join-Path $PSScriptRoot 'fetch-deps.ps1')

# crt-static: runs on a PC without the Visual C++ runtime. The remap keeps this PC's user name out of the program.
$target = 'x86_64-pc-windows-msvc'
$env:CARGO_ENCODED_RUSTFLAGS = "-Ctarget-feature=+crt-static$([char]0x1f)--remap-path-prefix=$env:USERPROFILE=~"
Push-Location $root
try {
    cargo build --release --locked -p prism-desktop --target $target --target-dir target
    if ($LASTEXITCODE) { throw "cargo build failed ($LASTEXITCODE)" }
    [Console]::OutputEncoding = [Text.Encoding]::UTF8
    $meta = cargo metadata --format-version 1 --locked --filter-platform $target | ConvertFrom-Json
    if ($LASTEXITCODE) { throw "cargo metadata failed ($LASTEXITCODE)" }
    $commit = git rev-parse HEAD
    if (git status --porcelain -- .) { $commit += ', with changes' }
    $sysroot = rustc --print sysroot
}
finally {
    Pop-Location
    Remove-Item Env:CARGO_ENCODED_RUSTFLAGS
}

if (Test-Path $new) { Remove-Item -Recurse -Force $new }
$licenses = Join-Path $new 'licenses'
New-Item -ItemType Directory -Force "$new\vendor\mpv", $licenses | Out-Null
Copy-Item "$root\vendor\mpv\libmpv-2.dll" "$new\vendor\mpv"
Copy-Item -Recurse "$root\vendor\yt-dlp", "$root\vendor\qjs" "$new\vendor"
Remove-Item "$new\vendor\*\.sha256" -Force

Copy-Item "$root\licenses\*" $licenses
$android = "$root\..\app\src\main\assets\licenses"
Copy-Item "$android\gpl-3.0.txt", "$android\apache-2.0.txt", "$android\mpl-2.0.txt", "$android\outfit.txt" $licenses
Copy-Item "$sysroot\share\doc\rust\COPYRIGHT-library.html" "$licenses\rust-library.html"

# Every crate the program is built from, then each licence text once, under the crates that come with it.
$texts = [ordered]@{}
$list = foreach ($p in $meta.packages | Where-Object source) {
    $dir = Split-Path $p.manifest_path
    $files = @(Get-ChildItem $dir -Recurse -File)
    if ($p.source -like 'git+*') {
        # Its repository's own licence is at the top of it.
        while (-not (Test-Path (Join-Path $dir '.git'))) { $dir = Split-Path $dir }
        $files += Get-ChildItem $dir -File
    }
    $files = @($files | Where-Object {
        $_.Name -match '(licen[sc]e|copying|copyright|notice|^ofl)' -and $_.Extension -notin '.rs', '.toml', '.json' })
    foreach ($f in $files) {
        $text = [IO.File]::ReadAllText($f.FullName).Replace("`r`n", "`n").Trim()
        if (-not $texts.Contains($text)) { $texts[$text] = @() }
        $texts[$text] += "$($p.name) $($p.version)"
    }
    $by = if ($p.authors) { ", by $($p.authors -join ', ')" }
    $none = if (-not $files) { ' (comes without a licence text)' }
    "$($p.name) $($p.version): $($p.license)$by$none, $($p.repository)"
}
$line = '-' * 80
$crates = @('The Rust crates Prism Desktop is built from. The texts follow; Apache-2.0, MPL-2.0 and GPL-3.0 are beside this file, and MIT is as in quickjs-ng.txt, with the authors named here.', '') + $list
foreach ($t in $texts.Keys) { $crates += '', $line, (($texts[$t] | Select-Object -Unique) -join ', '), $line, $t }
[IO.File]::WriteAllText("$licenses\rust-crates.txt", ($crates -join "`n"))

[IO.File]::WriteAllText("$new\README.txt", (@"
Prism Desktop
Open prism-desktop.exe. Your library and settings are not in this folder but in %LOCALAPPDATA%\Prism Desktop.

Free software under the GNU GPL, version 3 or later (licenses\gpl-3.0.txt), with no warranty.
Source: https://github.com/SimoneDor3/PrismExtended, commit $commit

With it come:
- mpv and the libraries inside it, FFmpeg among them (vendor\mpv): GPL, licenses\gpl-3.0.txt
  https://github.com/shinchiro/mpv-winbuild-cmake, https://github.com/mpv-player/mpv
- yt-dlp (vendor\yt-dlp; Prism keeps newer ones, signed by yt-dlp, in %LOCALAPPDATA%\Prism Desktop\yt-dlp): licenses\yt-dlp.txt, and vendor\yt-dlp\_internal\THIRD_PARTY_LICENSES.txt for what is inside it
  https://github.com/yt-dlp/yt-dlp
- QuickJS-NG (vendor\qjs): MIT, licenses\quickjs-ng.txt
  https://github.com/quickjs-ng/quickjs
- the Outfit typeface: SIL Open Font License 1.1, licenses\outfit.txt
  https://github.com/Outfitio/Outfit-Fonts
- the Rust crates and Rust's own library: licenses\rust-crates.txt, licenses\rust-library.html
"@ -replace "`r?`n", "`r`n"))
# Last: a folder without the program is not finished.
Copy-Item "$root\target\$target\release\prism-desktop.exe" $new

if (Test-Path $old) { Remove-Item -Recurse -Force $old }
Assert-Closed # it may have been opened during the build
if (Test-Path $Out) { Move-Item $Out $old }
Move-Item $new $Out
if (Test-Path $old) { Remove-Item -Recurse -Force $old }
Write-Output $Out

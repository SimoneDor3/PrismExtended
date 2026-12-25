# Fills desktop-rust/vendor (gitignored) with the pinned files Prism Desktop runs beside: libmpv, yt-dlp and a JavaScript
# runtime for it. Each download must match its SHA-256 below; a folder already holding the pinned version is skipped.
# Windows PowerShell 5.1; unpacks with Windows' own tar.exe (it reads .7z and .zip).
# The JavaScript runtime is QuickJS-NG (D-018, measured in S0.3: Deno 2.9.8's challenge answers were refused).

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$deps = @(
    @{ Name = 'mpv'; File = 'mpv-dev.7z'
       Url = 'https://github.com/shinchiro/mpv-winbuild-cmake/releases/download/20261204/mpv-dev-x86_64-20261204-git-97f1d50712.7z'
       Sha = 'eab23d8f7ccdc68e09c12372338a23fee8e279e6f74ddccc5b449cf2919ad201' },
    @{ Name = 'yt-dlp'; File = 'yt-dlp_win.zip'
       Url = 'https://github.com/yt-dlp/yt-dlp/releases/download/2026.11.23/yt-dlp_win.zip'
       Sha = '824860984b96ca01de09f98f7bfd74ed7bbdce72a3340b51af8b9dc5ee037a5f' },
    @{ Name = 'qjs'; File = 'qjs.exe'
       Url = 'https://github.com/quickjs-ng/quickjs/releases/download/v0.18.0/qjs-windows-x86_64.exe'
       Sha = 'ff03398d74ea6e6bd3a8e58058f7003225abcac229d7d57775b7aaae812a49c7' }
)

$vendor = Join-Path $PSScriptRoot '..\vendor'
foreach ($d in $deps) {
    $dir = Join-Path $vendor $d.Name
    $stamp = Join-Path $dir '.sha256'
    if ((Test-Path $stamp) -and ((Get-Content $stamp) -eq $d.Sha)) { continue }
    if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
    New-Item -ItemType Directory -Force $dir | Out-Null
    $file = Join-Path $dir $d.File
    Write-Host "$($d.Name): $($d.Url)"
    Invoke-WebRequest $d.Url -OutFile $file -UseBasicParsing
    $got = (Get-FileHash $file -Algorithm SHA256).Hash.ToLower()
    if ($got -ne $d.Sha) {
        Remove-Item -Recurse -Force $dir
        throw "$($d.Name): SHA-256 $got, expected $($d.Sha)"
    }
    if ($file -match '\.(7z|zip)$') {
        & "$env:SystemRoot\System32\tar.exe" -xf $file -C $dir
        if ($LASTEXITCODE) { throw "$($d.Name): tar failed ($LASTEXITCODE)" }
        Remove-Item $file
    }
    Set-Content $stamp $d.Sha
}

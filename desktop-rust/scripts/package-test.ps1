# Makes the portable folder as package.ps1 does and tries it: what is in it, that its tools run, and that Prism opens
# from it with its own libmpv. Its data goes to a scratch folder. Nothing is played: YouTube may refuse a CI machine.
$ErrorActionPreference = 'Stop'
function Assert($ok, $what) { if (-not $ok) { throw "FAILED: $what" }; Write-Output "ok: $what" }
$scratch = Join-Path ([IO.Path]::GetTempPath()) "prism package $PID" # with a space, as many people's folders have
$out = Join-Path $scratch 'Prism Desktop'
$data = Join-Path $scratch 'data'
New-Item -ItemType Directory $out, $data | Out-Null
$app = $null
$was = $env:LOCALAPPDATA
try {
    Set-Content "$out\mine.txt" 'keep'
    $refused = $false
    try { & "$PSScriptRoot\package.ps1" -Out $out | Out-Null } catch { $refused = "$_" -like '*something other than Prism*' }
    Assert ($refused -and (Test-Path "$out\mine.txt")) 'a folder with other files in it is left alone'
    Remove-Item "$out\mine.txt"

    & "$PSScriptRoot\package.ps1" -Out $out | Out-Null
    $names = { param($dir) (Get-ChildItem $dir -Force | Sort-Object Name).Name -join ' ' }
    Assert ((& $names $out) -eq 'licenses prism-desktop.exe README.txt vendor') 'the folder holds the program, its licences and what it runs beside, and nothing else'
    Assert ((& $names "$out\vendor") -eq 'mpv qjs yt-dlp') 'mpv, QuickJS and yt-dlp are there'
    Assert ((& $names "$out\vendor\mpv") -eq 'libmpv-2.dll') 'of mpv only the library'
    Assert ((& $names "$out\licenses") -eq 'apache-2.0.txt gpl-3.0.txt mpl-2.0.txt outfit.txt quickjs-ng.txt rust-crates.txt rust-library.html yt-dlp.txt') 'every licence is there'
    Assert (-not (Get-ChildItem "$out\licenses" | Where-Object Length -lt 1000)) 'no licence is empty'
    Assert (Select-String -Quiet -SimpleMatch 'Copyright (c) 2026 Anomaly' "$out\licenses\rust-crates.txt") "Rune's licence is among the crates'"

    $exe = [Text.Encoding]::GetEncoding(28591).GetString([IO.File]::ReadAllBytes("$out\prism-desktop.exe"))
    Assert ($exe.IndexOf($env:USERPROFILE, [StringComparison]::OrdinalIgnoreCase) -lt 0) "the program doesn't name who built it"
    Assert ($exe.IndexOf('VCRUNTIME140', [StringComparison]::OrdinalIgnoreCase) -lt 0) "the program doesn't need the Visual C++ runtime"

    $version = & "$out\vendor\yt-dlp\yt-dlp.exe" --ignore-config --version
    Assert ($LASTEXITCODE -eq 0) "yt-dlp runs ($version)"
    Assert ((& "$out\vendor\qjs\qjs.exe" -e 'console.log(6*7)') -eq '42') 'QuickJS runs'

    $env:LOCALAPPDATA = $data
    $app = Start-Process "$out\prism-desktop.exe" -PassThru
    $mpv = $null
    for ($i = 0; $i -lt 60 -and -not ($mpv -and $app.MainWindowHandle -ne 0); $i++) {
        Start-Sleep -Milliseconds 500
        $app.Refresh()
        if ($app.HasExited) { throw "FAILED: Prism closed by itself ($($app.ExitCode))" }
        $mpv = $app.Modules | Where-Object ModuleName -eq 'libmpv-2.dll'
    }
    Assert ($app.MainWindowHandle -ne 0) "Prism's window opens"
    Assert ($mpv.FileName -like '*\Prism Desktop\vendor\mpv\libmpv-2.dll') 'with the mpv of its folder'
    Assert (Test-Path "$data\Prism Desktop\prism.db") 'and its data outside the folder'

    $refused = $false
    try { & "$PSScriptRoot\package.ps1" -Out $out | Out-Null } catch { $refused = "$_" -like '*is in use*' }
    Assert ($refused -and (Test-Path "$out\vendor\mpv\libmpv-2.dll")) 'while it runs the folder is left whole'
    Stop-Process -Id $app.Id; $app.WaitForExit(); $app = $null
    # The look for a newer yt-dlp may still have one running, which holds its folder.
    Get-Process yt-dlp -ErrorAction SilentlyContinue | Where-Object Path -like "$scratch\*" | Wait-Process -Timeout 30
    & "$PSScriptRoot\package.ps1" -Out $out | Out-Null
    Assert ((& $names $scratch) -eq 'data Prism Desktop') 'once closed, a new one takes its place'
}
finally {
    $env:LOCALAPPDATA = $was
    if ($app) { Stop-Process -Id $app.Id; $app.WaitForExit() }
    Get-Process yt-dlp -ErrorAction SilentlyContinue | Where-Object Path -like "$scratch\*" | Stop-Process -Force
    Remove-Item -Recurse -Force $scratch
}

# Everything a machine can check of Prism Desktop, as desktop.yml does (but for the mockups' pictures).
# Runs every test even after one has failed, and prints only what is wrong. The whole output is in target/check.log.
$ErrorActionPreference = 'Continue'
Set-Location (Join-Path $PSScriptRoot '..')
$log = 'target/check.log'
New-Item -ItemType Directory -Force target | Out-Null
$failed = @()
foreach ($step in @(
    'fmt --all --check',
    'clippy --workspace --all-targets --locked -- -D warnings',
    'test --workspace --locked --no-fail-fast'
)) {
    # Through cmd: Windows PowerShell takes what a program writes to stderr for an error.
    cmd /c "cargo $step > $log 2>&1"
    if ($LASTEXITCODE -ne 0) {
        $failed += $step
        Write-Output "FAILED: cargo $step"
        Select-String -Path $log -Pattern '^error', '^warning', '^Diff in', 'panicked at', '^test .* FAILED$' -Context 0, 6 |
            Select-Object -First 25 | ForEach-Object { "$_" }
        # Tests of what doesn't pass clippy may still say more; of what doesn't build they can't.
        if ($step -notlike 'fmt*') { break }
    }
}
if ($failed) { exit 1 }
$passed = (Select-String -Path $log -Pattern '^test result: ok\. (\d+) passed').Matches |
    ForEach-Object { [int]$_.Groups[1].Value } | Measure-Object -Sum
Write-Output "OK: fmt, clippy and $($passed.Sum) tests"

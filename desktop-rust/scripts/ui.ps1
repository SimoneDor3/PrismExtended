# Tries the real app as a user would, through Windows UI Automation: nothing goes to the keyboard or the pointer.
# Dot-source it in a script: `. desktop-rust/scripts/ui.ps1`, then for example
#   Start-App C:\some\scratch\folder; Press-El 'Library'; Set-El 'Name of a new playlist' 'Road trip'; Show-All; Stop-App
# The folder stands for %LOCALAPPDATA%, so the owner's own library and account are never touched; the sound is off,
# but not in a release build: `Start-App C:\some\folder 'C:\...\Prism Desktop\prism-desktop.exe'` tries a packaged one.
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$A=[System.Windows.Automation.AutomationElement]
function Start-App($data,$exe=(Join-Path $PSScriptRoot '..\target\debug\prism-desktop.exe')){ $env:LOCALAPPDATA=$data; $env:PRISM_MUTE='1'
  $script:p=Start-Process $exe -PassThru
  for($i=0;$i -lt 40;$i++){ Start-Sleep -Milliseconds 250; $script:p.Refresh(); if($script:p.MainWindowHandle -ne 0){break} }
  for($i=0;$i -lt 40;$i++){ $script:p.Refresh(); $script:w=$A::FromHandle($script:p.MainWindowHandle); if((Get-All).Count -gt 5){break}; Start-Sleep -Milliseconds 250 } }
function Get-All { $script:w.FindAll('Descendants',[System.Windows.Automation.Condition]::TrueCondition) }
function Show-All { (Get-All | % { $_.Current } | ? {$_.Name} | % { "$($_.ControlType.ProgrammaticName -replace 'ControlType.','')|$($_.Name)" }) -join "`n" }
function Find-El($name,$sec=15){ $end=(Get-Date).AddSeconds($sec)
  do { $e=Get-All | ? { $_.Current.Name -like $name } | select -First 1; if($e){return $e}; Start-Sleep -Milliseconds 250 } while((Get-Date) -lt $end)
  Write-Output "NOT FOUND: $name" | Out-Host; $null }
function Press-El($name,$sec=15){ $e=$null; $end=(Get-Date).AddSeconds($sec)
  do { $e=Get-All | ? { $_.Current.Name -like $name -and ($_.GetSupportedPatterns() | ? {$_.ProgrammaticName -match 'Invoke|Toggle|SelectionItem|ExpandCollapse'}) } | select -First 1; if(!$e){Start-Sleep -Milliseconds 250} } while(!$e -and (Get-Date) -lt $end)
  if(!$e){ Write-Host "NOT FOUND: $name"; return }
  $o=$null
  if($e.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern,[ref]$o)){$o.Invoke()}
  elseif($e.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern,[ref]$o)){$o.Toggle()}
  elseif($e.TryGetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern,[ref]$o)){$o.Select()}
  else{ $o=$e.GetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern); $o.Expand()}
  Write-Host "pressed $($e.Current.Name)"; Start-Sleep -Milliseconds 500 }
function Set-El($name,$text){ $e=Get-All | ? { $_.Current.Name -like $name -and $_.Current.ControlType.ProgrammaticName -match 'Edit|Combo' } | select -First 1
  if(!$e){Write-Host "NO FIELD $name";return}; $e.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($text); Start-Sleep -Milliseconds 400 }
function Stop-App { Stop-Process -Id $script:p.Id; Start-Sleep 1 }

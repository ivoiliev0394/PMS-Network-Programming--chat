# Read-only Windows ACL / Git hygiene review. No file contents or secrets are read.
[CmdletBinding()]
param([Parameter(Mandatory=$true)][string]$ProjectRoot)
$ErrorActionPreference='Stop'
$root=(Resolve-Path -LiteralPath $ProjectRoot).Path
if(-not (Test-Path -LiteralPath (Join-Path $root 'pom.xml'))){throw 'Wrong project root.'}
$allowed=@('S-1-5-18','S-1-5-32-544',[System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value)
$local=Join-Path $root '.local'
$todo=New-Object 'System.Collections.Generic.Queue[string]'
$review=0;$checked=0
if(Test-Path -LiteralPath $local){$todo.Enqueue($local)}else{Write-Warning '.local does not exist: local data not reviewed.';$review++}
while($todo.Count -gt 0){
    $path=$todo.Dequeue();$item=Get-Item -LiteralPath $path -Force
    if($item.Attributes -band [IO.FileAttributes]::ReparsePoint){Write-Warning "Skipped reparse point: $path";$review++;continue}
    $acl=Get-Acl -LiteralPath $path;$checked++
    foreach($rule in $acl.Access){
        if($rule.AccessControlType -ne [System.Security.AccessControl.AccessControlType]::Allow){continue}
        try{$sid=$rule.IdentityReference.Translate([System.Security.Principal.SecurityIdentifier]).Value}catch{$sid=$rule.IdentityReference.Value}
        if($allowed -notcontains $sid){$review++;Write-Warning "Review allow ACE: $path | $sid | $($rule.FileSystemRights)"}
    }
    if($item.PSIsContainer){foreach($child in (Get-ChildItem -LiteralPath $path -Force)){$todo.Enqueue($child.FullName)}}
}
$tracked=@(& git -C $root ls-files)
if($LASTEXITCODE -ne 0){throw 'git ls-files failed'}
$sensitive=@($tracked | Where-Object { $_ -match '(?i)(^|/)\.local(/|$)|(^|/)\.env($|\.)|\.(p12|pfx|jks|key|pem|ppk)$' -and $_ -notmatch '(^|/)\.env\.example$' })
if($sensitive.Count -gt 0){$review+=$sensitive.Count;Write-Warning "Tracked potentially sensitive paths: $($sensitive.Count). Review locally; never send secret contents."}
Write-Host "ACL objects inspected: $checked; review items: $review; tracked sensitive-looking paths: $($sensitive.Count)."
Write-Host 'This is an ACL review, not an effective-access or encryption proof. No permissions or files were changed.'

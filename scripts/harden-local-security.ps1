# Explicit opt-in local ACL hardening. Close the server and clients before Apply.
[CmdletBinding(DefaultParameterSetName='Preview')]
param([Parameter(Mandatory=$true)][string]$ProjectRoot,
      [Parameter(ParameterSetName='Preview')][switch]$DryRun,
      [Parameter(Mandatory=$true,ParameterSetName='Apply')][switch]$Apply)
$ErrorActionPreference='Stop'
$root=(Resolve-Path -LiteralPath $ProjectRoot).Path
if(-not (Test-Path -LiteralPath (Join-Path $root 'pom.xml'))){throw 'Wrong project root.'}
$local=Join-Path $root '.local'
if(-not (Test-Path -LiteralPath $local)){Write-Host 'No .local directory.';return}
$sid=[Security.Principal.WindowsIdentity]::GetCurrent().User
$queue=New-Object 'System.Collections.Generic.Queue[string]'
$queue.Enqueue($local)
$records=New-Object 'System.Collections.Generic.List[object]'
while($queue.Count -gt 0){
    $path=$queue.Dequeue();$item=Get-Item -LiteralPath $path -Force
    if($item.Attributes -band [IO.FileAttributes]::ReparsePoint){throw "Reparse point: $path"}
    $acl=Get-Acl -LiteralPath $path
    if($acl.GetOwner([Security.Principal.SecurityIdentifier]).Value -ne $sid.Value){throw "Different owner: $path. Review manually."}
    $records.Add([pscustomobject]@{Path=$path;Directory=$item.PSIsContainer;Sddl=$acl.Sddl})
    if($item.PSIsContainer){foreach($child in (Get-ChildItem -LiteralPath $path -Force)){$queue.Enqueue($child.FullName)}}
}
Write-Host "Objects inspected: $($records.Count). Only .local will be changed."
if(-not $Apply){Write-Host 'DRY RUN: no ACL changed.';return}
$backup=Join-Path (Split-Path -Parent $root) ('PMS_ACL_Backup_'+[Guid]::NewGuid().ToString('N')+'.json')
$records | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $backup -Encoding UTF8
try{
    foreach($r in $records){
        $item=Get-Item -LiteralPath $r.Path -Force
        if($item.Attributes -band [IO.FileAttributes]::ReparsePoint){throw 'Path changed during apply.'}
        $acl=Get-Acl -LiteralPath $r.Path
        $acl.SetAccessRuleProtection($true,$false)
        foreach($old in @($acl.Access)){[void]$acl.RemoveAccessRuleSpecific($old)}
        $inherit=[Security.AccessControl.InheritanceFlags]::None
        if($r.Directory){$inherit=[Security.AccessControl.InheritanceFlags]::ContainerInherit -bor [Security.AccessControl.InheritanceFlags]::ObjectInherit}
        $rule=New-Object Security.AccessControl.FileSystemAccessRule($sid, [Security.AccessControl.FileSystemRights]::FullControl, $inherit, [Security.AccessControl.PropagationFlags]::None, [Security.AccessControl.AccessControlType]::Allow)
        $acl.AddAccessRule($rule);Set-Acl -LiteralPath $r.Path -AclObject $acl
    }
}catch{
    $failed=$_;Write-Warning 'Restoring saved ACLs (parent first).'
    foreach($r in $records){try{$acl=Get-Acl -LiteralPath $r.Path;$acl.SetSecurityDescriptorSddlForm($r.Sddl,[Security.AccessControl.AccessControlSections]::Access);Set-Acl -LiteralPath $r.Path -AclObject $acl}catch{Write-Warning "Manual ACL restore needed: $($r.Path)"}}
    throw $failed
}
Write-Host "ACL APPLY completed; backup: $backup. Run audit-local-security.ps1 and verify effective access separately."

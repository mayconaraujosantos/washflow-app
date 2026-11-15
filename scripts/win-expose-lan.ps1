<#
.SYNOPSIS
  Exposes the app running in the Podman machine (WSL2) to the local network,
  so a phone on the same Wi-Fi can open http://<this-PC-LAN-IP>:<port>.

.DESCRIPTION
  WSL2 runs behind NAT: the Podman machine's IP (172.x) is reachable only from
  this PC, and Podman's published ports are not relayed to the LAN. This script
  (run as Administrator):
    1. finds the current IP of the podman machine (it changes on every reboot);
    2. adds a `netsh interface portproxy` rule 0.0.0.0:<port> -> <wsl-ip>:<port>;
    3. opens the port in Windows Firewall (all profiles - the Ethernet profile
       here is "Public");
  Run it again after rebooting Windows or restarting the podman machine.
  `-Remove` undoes both rules.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts/win-expose-lan.ps1
  powershell -ExecutionPolicy Bypass -File scripts/win-expose-lan.ps1 -Ports 7000,8025
  powershell -ExecutionPolicy Bypass -File scripts/win-expose-lan.ps1 -Remove
#>
param(
  [int[]]$Ports = @(7000),
  [string]$Distro = 'podman-machine-default',
  [switch]$Remove
)

$ErrorActionPreference = 'Stop'

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).
  IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
  # Relaunch elevated (UAC prompt) with the same arguments and wait for it.
  $argList = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "`"$PSCommandPath`"",
    '-Ports', ($Ports -join ','), '-Distro', $Distro)
  if ($Remove) { $argList += '-Remove' }
  $p = Start-Process powershell -Verb RunAs -ArgumentList $argList -Wait -PassThru
  exit $p.ExitCode
}

foreach ($port in $Ports) {
  netsh interface portproxy delete v4tov4 listenport=$port listenaddress=0.0.0.0 2>$null | Out-Null
  Get-NetFirewallRule -DisplayName "washflow LAN $port" -ErrorAction SilentlyContinue | Remove-NetFirewallRule
}
if ($Remove) {
  Write-Host "Removed LAN access for port(s) $($Ports -join ', ')."
  exit 0
}

$wslIp = $null
if ((wsl -d $Distro -- ip -4 -o addr show eth0) -join ' ' -match 'inet (\d+\.\d+\.\d+\.\d+)') { $wslIp = $Matches[1] }
if (-not $wslIp) { throw "Could not read the IP of WSL distro '$Distro'. Is the podman machine running?" }

foreach ($port in $Ports) {
  netsh interface portproxy add v4tov4 listenport=$port listenaddress=0.0.0.0 connectport=$port connectaddress=$wslIp | Out-Null
  New-NetFirewallRule -DisplayName "washflow LAN $port" -Direction Inbound -Protocol TCP `
    -LocalPort $port -Action Allow -Profile Any | Out-Null
}

$lanIps = Get-NetIPAddress -AddressFamily IPv4 |
  Where-Object { $_.IPAddress -notmatch '^(127\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.)' -and $_.PrefixOrigin -ne 'WellKnown' } |
  Select-Object -ExpandProperty IPAddress

Write-Host "Forwarding to $Distro ($wslIp):"
foreach ($port in $Ports) {
  foreach ($ip in $lanIps) { Write-Host "  http://${ip}:$port" }
}
Write-Host "Run again after a reboot (the WSL IP changes)."

[CmdletBinding()]
param(
    [switch]$Uninstall,
    [switch]$KeepPrevious
)

$ErrorActionPreference = 'Stop'
$installRoot = [IO.Path]::GetFullPath((Join-Path $env:LOCALAPPDATA 'Programs/RIPP'))

function Remove-RippImage([string]$Path) {
    $fullPath = [IO.Path]::GetFullPath($Path)
    if ((Split-Path -Parent $fullPath) -ne $installRoot -or (Split-Path -Leaf $fullPath) -notmatch '^app-[a-f0-9]{32}$') {
        throw 'Unexpected RIPP installation path.'
    }
    $image = Get-Item -LiteralPath $fullPath -ErrorAction SilentlyContinue
    if ($image -and ($image.Attributes -band [IO.FileAttributes]::ReparsePoint) -eq 0) {
        Remove-Item -LiteralPath $fullPath -Recurse -Force
    }
}

function Remove-LegacyUrlRegistration {
    $registry = [Microsoft.Win32.Registry]::CurrentUser
    $path = 'Software\Classes\ripp'
    $protocol = $registry.OpenSubKey($path)
    if (-not $protocol) { return }
    try {
        $owned = $protocol.GetValue('RIPP.InstallOwner') -eq 'mk.ripp.windows'
    } finally {
        $protocol.Dispose()
    }
    if ($owned) { $registry.DeleteSubKeyTree($path, $false) }
}

if (Test-Path -LiteralPath $installRoot) {
    $rootItem = Get-Item -LiteralPath $installRoot
    if (-not $rootItem.PSIsContainer -or ($rootItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw 'The RIPP installation directory must be a normal directory.'
    }
}

if ($Uninstall) {
    Remove-LegacyUrlRegistration
    if (Test-Path -LiteralPath $installRoot -PathType Container) {
        Get-ChildItem -LiteralPath $installRoot -Directory -Filter 'app-*' |
            Where-Object Name -Match '^app-[a-f0-9]{32}$' |
            ForEach-Object { Remove-RippImage $_.FullName }
    }
    Write-Output 'RIPP launcher removed. Download state is preserved.'
    return
}

$sourceImage = Join-Path $PSScriptRoot 'RIPP'
if (-not (Test-Path -LiteralPath (Join-Path $sourceImage 'RIPP.exe') -PathType Leaf)) {
    throw 'Extract the full RIPP Windows package before running this installer.'
}

$protocolPath = 'Software\Classes\ripp'
$registry = [Microsoft.Win32.Registry]::CurrentUser
$existing = $registry.OpenSubKey($protocolPath)
if ($existing) {
    try {
        if ($existing.GetValue('RIPP.InstallOwner') -ne 'mk.ripp.windows') {
            throw 'The ripp: protocol belongs to another application.'
        }
    } finally { $existing.Dispose() }
}
$null = New-Item -ItemType Directory -Force -Path $installRoot
$newImage = Join-Path $installRoot ('app-' + [Guid]::NewGuid().ToString('N'))
Copy-Item -LiteralPath $sourceImage -Destination $newImage -Recurse
$launcher = Join-Path $newImage 'RIPP.exe'
$protocol = $registry.CreateSubKey($protocolPath)
try {
    $protocol.SetValue('', 'URL:RIPP Protocol')
    $protocol.SetValue('URL Protocol', '')
    $protocol.SetValue('RIPP.InstallOwner', 'mk.ripp.windows')
    $protocol.SetValue('RIPP.InstallDirectory', $newImage)
    $command = $protocol.CreateSubKey('shell\open\command')
    try { $command.SetValue('', ('"{0}" "%1"' -f $launcher)) }
    finally { $command.Dispose() }
} finally { $protocol.Dispose() }
Get-ChildItem -LiteralPath $installRoot -Directory -Filter 'app-*' |
    Where-Object { !$KeepPrevious -and $_.Name -match '^app-[a-f0-9]{32}$' -and $_.FullName -ne $newImage } |
    ForEach-Object {
        try {
            Remove-RippImage $_.FullName
        } catch {
            Write-Warning 'An older RIPP application folder could not be removed. Close the older client before uninstalling.'
        }
    }

Write-Output "Installed RIPP at $launcher"

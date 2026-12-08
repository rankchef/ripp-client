[CmdletBinding(DefaultParameterSetName='Install')]
param(
    [Parameter(Mandatory, ParameterSetName='Install')]
    [Uri]$CatalogueBaseUrl,
    [Parameter(Mandatory, ParameterSetName='Uninstall')]
    [switch]$Uninstall
)

$ErrorActionPreference = 'Stop'
$installRoot = [IO.Path]::GetFullPath((Join-Path $env:LOCALAPPDATA 'Programs/RIPP'))
$protocolPath = 'Software\Classes\ripp'
$owner = 'mk.ripp.windows'
$registry = [Microsoft.Win32.Registry]::CurrentUser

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

$protocol = $registry.OpenSubKey($protocolPath)
if ($protocol) {
    try {
        if ($protocol.GetValue('RIPP.InstallOwner') -ne $owner) {
            throw 'Another application owns the ripp: protocol. Its registration has been preserved.'
        }
        $previous = $protocol.GetValue('RIPP.InstallDirectory')
    } finally {
        $protocol.Dispose()
    }
}

if (Test-Path -LiteralPath $installRoot) {
    $rootItem = Get-Item -LiteralPath $installRoot
    if (-not $rootItem.PSIsContainer -or ($rootItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw 'The RIPP installation directory must be a normal directory.'
    }
}

if ($Uninstall) {
    if ($protocol) {
        $registry.DeleteSubKeyTree($protocolPath)
    }
    if (Test-Path -LiteralPath $installRoot -PathType Container) {
        Get-ChildItem -LiteralPath $installRoot -Directory -Filter 'app-*' |
            Where-Object Name -Match '^app-[a-f0-9]{32}$' |
            ForEach-Object { Remove-RippImage $_.FullName }
    }
    Write-Output 'RIPP launcher and URL registration removed. Download state is preserved.'
    return
}

if (-not $CatalogueBaseUrl.IsAbsoluteUri -or $CatalogueBaseUrl.Scheme -notin 'http', 'https' -or
    -not $CatalogueBaseUrl.Host -or $CatalogueBaseUrl.Port -eq 0 -or
    $CatalogueBaseUrl.UserInfo -or $CatalogueBaseUrl.Query -or $CatalogueBaseUrl.Fragment) {
    throw 'Enter the absolute HTTP(S) catalogue URL without credentials, a query, or a fragment.'
}

$sourceImage = Join-Path $PSScriptRoot 'RIPP'
if (-not (Test-Path -LiteralPath (Join-Path $sourceImage 'RIPP.exe') -PathType Leaf)) {
    throw 'Extract the full RIPP Windows package before running this installer.'
}

$null = New-Item -ItemType Directory -Force -Path $installRoot
$newImage = Join-Path $installRoot ('app-' + [Guid]::NewGuid().ToString('N'))
Copy-Item -LiteralPath $sourceImage -Destination $newImage -Recurse
$launcher = Join-Path $newImage 'RIPP.exe'
$catalogueFile = Join-Path $newImage 'app/catalogue-url.txt'
[IO.File]::WriteAllText($catalogueFile, $CatalogueBaseUrl.AbsoluteUri)

$protocol = $registry.CreateSubKey($protocolPath)
try {
    $protocol.SetValue('', 'URL:RIPP Download Protocol')
    $protocol.SetValue('URL Protocol', '')
    $protocol.SetValue('RIPP.InstallOwner', $owner)
    $command = $protocol.CreateSubKey('shell\open\command')
    try {
        $command.SetValue('', ('"{0}" "%1"' -f $launcher))
    } finally {
        $command.Dispose()
    }
    $protocol.SetValue('RIPP.InstallDirectory', $newImage)
} finally {
    $protocol.Dispose()
}

if ($previous -and $previous -ne $newImage) {
    try {
        Remove-RippImage $previous
    } catch {
        Write-Warning 'An older RIPP application folder could not be removed. Close the older client before uninstalling.'
    }
}

Write-Output "Installed RIPP at $launcher"
Write-Output "Catalogue: $($CatalogueBaseUrl.AbsoluteUri)"

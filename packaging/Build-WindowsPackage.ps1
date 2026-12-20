[CmdletBinding()]
param(
    [string]$Maven = 'mvn.cmd',
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$target = Join-Path $project 'target'
$version = ([xml](Get-Content -Raw -LiteralPath (Join-Path $project 'pom.xml'))).project.version
$jarName = "ripp-client-$version.jar"
$jpackage = Get-Command jpackage.exe -ErrorAction Stop

if (-not [Environment]::Is64BitOperatingSystem -or $env:PROCESSOR_ARCHITECTURE -ne 'AMD64') {
    throw 'Build the Windows x64 package on an x64 Windows machine with an x64 JDK.'
}

$work = Join-Path $target ('windows-' + [Guid]::NewGuid().ToString('N'))
$dependencies = Join-Path $work 'dependencies'
$mavenArgs = @('-B', '-f', (Join-Path $project 'pom.xml'), "-Dripp.runtimeDirectory=$dependencies", 'package')
if ($Offline) { $mavenArgs = @('-o') + $mavenArgs }
& $Maven @mavenArgs
if ($LASTEXITCODE -ne 0) { throw 'Maven could not build the client.' }

$inputDir = New-Item -ItemType Directory -Path (Join-Path $work 'input') -Force
$bundle = New-Item -ItemType Directory -Path (Join-Path $work 'RIPP-Windows-x64')
$native = Get-ChildItem -LiteralPath $dependencies -Filter 'webrtc-java-*-windows-x86_64.jar' -File
if (-not $native) { throw 'The Windows x64 WebRTC native dependency is missing.' }

Copy-Item -LiteralPath (Join-Path $target $jarName) -Destination $inputDir.FullName
Get-ChildItem -LiteralPath $dependencies -Filter '*.jar' -File |
    Copy-Item -Destination $inputDir.FullName
$consoleLauncher = Join-Path $work 'console.properties'
@('win-console=true', 'java-options=--enable-native-access=ALL-UNNAMED -Dripp.cli=true') |
    Set-Content -LiteralPath $consoleLauncher -Encoding ASCII

& $jpackage.Source --type app-image --name RIPP --input $inputDir.FullName --dest $bundle.FullName `
    --main-jar $jarName --main-class mk.ripp.Main --app-version ($version -replace '-SNAPSHOT$', '') `
    --add-modules java.desktop,java.net.http,java.sql,jdk.crypto.ec `
    --java-options '--enable-native-access=ALL-UNNAMED -Dripp.desktop=true' `
    --add-launcher "RIPP-CLI=$consoleLauncher"
if ($LASTEXITCODE -ne 0) { throw 'jpackage could not build the RIPP application image.' }

foreach ($file in @('Install-RIPP.ps1', 'Windows-Setup.txt')) {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $file) -Destination $bundle.FullName
}
$archive = Join-Path $target 'RIPP-Windows-x64.zip'
Compress-Archive -LiteralPath $bundle.FullName -DestinationPath $archive -Force
Write-Output "Windows package: $archive"
Write-Output "Unpacked package: $($bundle.FullName)"

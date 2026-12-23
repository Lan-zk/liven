param(
    [switch]$Install
)
$ErrorActionPreference = "Stop"

$jdk = if ($env:LIVEN_JDK) { $env:LIVEN_JDK } else { "D:\WorkLocal\HuanJ\JDK\jdk-21_windows-x64_bin\jdk-21.0.9" }
$javac = Join-Path $jdk "bin\javac.exe"
$jar = Join-Path $jdk "bin\jar.exe"
if (-not (Test-Path $javac)) { throw "javac not found: $javac (set LIVEN_JDK)" }

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$src = Join-Path $root "src"
$build = Join-Path $root "build"
$classes = Join-Path $build "classes"
$outJar = Join-Path $build "liven.jar"

if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force $classes | Out-Null

$sources = Get-ChildItem -Recurse -Filter *.java $src | ForEach-Object { $_.FullName }
$argfile = Join-Path $build "sources.txt"
($sources | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' }) | Set-Content -Encoding ASCII $argfile

& $javac --release 8 -Xlint:-options -encoding UTF-8 -d $classes "@$argfile"
if ($LASTEXITCODE -ne 0) { throw "compile failed" }

$manifest = Join-Path $build "MANIFEST.MF"
@(
    "Manifest-Version: 1.0"
    "Main-Class: com.liven.Main"
    "Premain-Class: com.liven.agent.LivenAgent"
    "Agent-Class: com.liven.agent.LivenAgent"
    "Can-Redefine-Classes: true"
    "Can-Retransform-Classes: true"
) | Set-Content -Encoding ASCII $manifest

& $jar cfm $outJar $manifest -C $classes .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }
Write-Output "built: $outJar"

$skillRoot = Join-Path (Split-Path -Parent $root) "skills\liven"
$skillBin = Join-Path $skillRoot "bin"
if (Test-Path $skillBin) {
    Copy-Item -Force $outJar (Join-Path $skillBin "liven.jar")
    Write-Output "bundled: $skillBin\liven.jar"
}

if ($Install) {
    $binDir = Join-Path $env:USERPROFILE ".liven\bin"
    New-Item -ItemType Directory -Force $binDir | Out-Null
    Copy-Item -Force $outJar (Join-Path $binDir "liven.jar")
    $cmd = @(
        "@echo off"
        "java -jar ""%~dp0liven.jar"" %*"
    ) -join "`r`n"
    Set-Content -Encoding ASCII (Join-Path $binDir "liven.cmd") $cmd
    $sh = @(
        "#!/bin/sh"
        "exec java -jar ""`$(dirname ""`$0"")/liven.jar"" ""`$@"""
    ) -join "`n"
    Set-Content -Encoding ASCII (Join-Path $binDir "liven.sh") ($sh + "`n")
    Write-Output "installed: $binDir\liven.jar"
}

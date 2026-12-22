param([switch]$IncludeTests)
$ErrorActionPreference = 'Stop'
$base = 'C:\Users\pront\AppData\Local\AndroidDev'
$jdk = (Get-ChildItem (Join-Path $base 'jdk') -Directory | Select-Object -First 1).FullName
$env:JAVA_HOME = $jdk
$env:Path = "$jdk\bin;$env:Path"
$proj = Split-Path -Parent $PSScriptRoot

# AGP не любит не-ASCII пути в Windows, поэтому собираем через ASCII-junction на ту же папку.
$buildProj = $proj
if ($proj -match '[^\x00-\x7F]') {
    $linkRoot = Join-Path $base 'work'
    New-Item -ItemType Directory -Force -Path $linkRoot | Out-Null
    $buildProj = Join-Path $linkRoot 'RouterControl'
    $existing = Get-Item $buildProj -Force -ErrorAction SilentlyContinue
    if (-not $existing) {
        New-Item -ItemType Junction -Path $buildProj -Target $proj | Out-Null
    }
}

# Артефакты сборки держим вне OneDrive: иначе синхронизация/антивирус блокируют
# удаление snapshot-каталогов Kotlin при инкрементальной компиляции.
$outRoot = Join-Path $base 'work\build'
New-Item -ItemType Directory -Force -Path $outRoot | Out-Null
$initScript = Join-Path $base 'work\init-builddir.gradle'
$initText = "allprojects {`n    buildDir = new File('" + ($outRoot -replace '\\', '/') + "/' + project.name)`n}`n"
[IO.File]::WriteAllText($initScript, $initText, [Text.Encoding]::ASCII)

$gradle = Join-Path $base 'gradle-8.7\bin\gradle.bat'
$tasks = @(':app:assembleDebug')
if ($env:HRWD_KEYSTORE_FILE) { $tasks = @(':app:assembleRelease') + $tasks }
if ($IncludeTests) { $tasks = @(':app:testDebugUnitTest') + $tasks }
& $gradle -p $buildProj -I $initScript @tasks --console=plain

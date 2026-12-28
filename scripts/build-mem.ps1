# Build the lmg-mem app-image for delivery (jpackage, self-contained runtime).
# ============================================================
# Produces build/lmg/lmg-mem/ = lmg-mem.exe + runtime/ + app/<jar>. Target machine needs no JDK.
# One shape with the sibling repos: delivery output under build/lmg/, regenerable
# intermediates (the jpackage input dir) under build/intermediates/, README.md at
# the build/ top level maintained in place. This dir is the delivery mem/.
#
# Usage (self-locating, run from anywhere):
#   powershell -File scripts\build-mem.ps1             # mvn package -DskipTests + jpackage
#   powershell -File scripts\build-mem.ps1 -SkipBuild  # reuse newest lmg-mem-app\target\*.jar, jpackage only
#   (tests are a separate gate: mvn test / scripts\verify-mem.ps1)
#
# jpackage notes (parameters verified against the spike artifact app/lmg-mem.cfg):
#   - --main-jar only, no --main-class: the Spring Boot repackaged manifest carries Main-Class,
#     same as the spike image that passed firstboot.
#   - --input is a CLEAN dir holding ONLY the fat jar: everything under --input lands in app/,
#     so pointing it at target/ would ship classes/, old jars and other junk.
#   - A resident dev app may lock lmg-mem-app\target\<same-version>.jar (mvn package then fails with
#     "file in use"): scripts\services.ps1 app stop first, or rely on the version bump giving a new file.
# ============================================================

param([switch]$SkipBuild)

$root = (Resolve-Path "$PSScriptRoot/..").Path
Set-Location $root
. (Join-Path $PSScriptRoot "env.ps1")
function Check([string]$step) { if ($LASTEXITCODE -ne 0) { throw "$step failed (exit code $LASTEXITCODE)" } }

if (-not $SkipBuild) {
  Write-Host "[$(Get-Date -Format HH:mm:ss)] mvn package -DskipTests ..."
  mvn package -DskipTests -q
  Check "mvn package"
}

# Newest jar wins (same rule as services.ps1 app start): an old version can never shadow the current one.
$jar = Get-ChildItem (Join-Path $root "lmg-mem-app\target") -Filter "lmg-mem-*.jar" |
  Sort-Object LastWriteTime | Select-Object -Last 1
if (-not $jar) { throw "no lmg-mem-*.jar in lmg-mem-app\target\ (run without -SkipBuild)" }
Write-Host "[$(Get-Date -Format HH:mm:ss)] jar: $($jar.Name)"

# Clean input dir: everything under --input is copied into app/, so it must hold ONLY the jar.
$inputDir = Join-Path $root "build\intermediates\jpkg-input"
if (Test-Path $inputDir) { Remove-Item $inputDir -Recurse -Force }
New-Item -ItemType Directory -Force (Join-Path $root "build\intermediates") | Out-Null
New-Item -ItemType Directory -Force $inputDir | Out-Null
Copy-Item $jar.FullName $inputDir

# Mirror rebuild: jpackage does not clean an existing app dir (a stale jar from a previous
# version would survive next to the new one). Only the app dir itself is removed - the rest
# of build/lmg/ and everything at the build/ top level (README.md, user files) stays.
$dest = Join-Path $root "build\lmg"
$appDir = Join-Path $dest "lmg-mem"
New-Item -ItemType Directory -Force $dest | Out-Null
if (Test-Path $appDir) { Remove-Item $appDir -Recurse -Force }

Write-Host "[$(Get-Date -Format HH:mm:ss)] jpackage app-image ..."
$jpArgs = @("--type", "app-image", "--name", "lmg-mem",
            "--input", $inputDir, "--main-jar", $jar.Name, "--dest", $dest)
& "$env:JAVA_HOME\bin\jpackage.exe" @jpArgs
Check "jpackage"

$size = [math]::Round((Get-ChildItem $appDir -Recurse -File | Measure-Object Length -Sum).Sum / 1MB)
Write-Host "app-image: $appDir ($size MB)"

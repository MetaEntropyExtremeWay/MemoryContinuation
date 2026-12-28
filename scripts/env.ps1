# Dev env for lmg-mem. Source it (dot): . scripts\env.ps1
# Locates a JDK 21+ and Maven, sets JAVA_HOME / PATH, then loads memory/.env.
# Lookup order (first hit wins; candidates below JDK 21 are skipped - the pom
# compiles --release 21, an older JDK on PATH must not shadow a valid install):
#   1. scripts\env.local.ps1  - machine-specific overrides (gitignored):
#        $JdkDir   = "D:\path\to\jdk"     (honored even below 21, with a warning)
#        $MavenDir = "D:\path\to\maven"
#   2. JAVA_HOME  - used if it points at a JDK 21+
#   3. PATH       - java resolvable (resolved back to its JDK home, version-gated)
#   4. Common install roots - C:\Program Files\Java, D:\Program Files\Java,
#     Eclipse Adoptium, Microsoft, Amazon Corretto (newest valid version wins)
# Nothing found -> install guidance is printed (JDK 21+, Maven 3.6+); .env loading
# still continues (running the packaged jar needs neither JDK nor Maven).
# Contract kept for callers (build-mem.ps1 / services.ps1):
#   JAVA_HOME = valid JDK dir; mvn resolvable on PATH.
# ASCII only (PS 5.1 + UTF-8-no-BOM pitfall).

$JdkDir   = $null
$MavenDir = $null
$local = Join-Path $PSScriptRoot "env.local.ps1"
if (Test-Path $local) { . $local }

$minJdkMajor = 21

function Test-JdkDir([string]$dir) {
  return ($dir -and (Test-Path (Join-Path $dir "bin\java.exe")))
}

function Get-JdkVersion([string]$dir) {
  # Parse the `release` file shipped in standard JDK layouts; $null = unknown
  # (unknown versions are accepted - exotic distros exist, do not over-block).
  $release = Join-Path $dir "release"
  if (-not (Test-Path $release)) { return $null }
  $line = Get-Content $release -ErrorAction SilentlyContinue |
    Where-Object { $_ -match '^JAVA_VERSION="?(\d+[\d._]*)' } | Select-Object -First 1
  if (-not $line) { return $null }
  try { return [version]($Matches[1] -replace '_', '.') } catch { return $null }
}

# $explicit = user pointed at this dir on purpose (env.local.ps1): honor it
# below 21 too, but say so. Auto-discovered candidates are silently skipped.
function Test-JdkOk([string]$dir, [bool]$explicit) {
  if (-not (Test-JdkDir $dir)) { return $false }
  $v = Get-JdkVersion $dir
  if ($v -and $v.Major -lt $minJdkMajor) {
    if ($explicit) {
      Write-Warning "env.local.ps1 JDK is version $($v.Major) (< $minJdkMajor); using it anyway (build needs $minJdkMajor+)."
      return $true
    }
    return $false
  }
  return $true
}

# --- JDK ---
$jdk = $null
if (Test-JdkOk $JdkDir $true) { $jdk = $JdkDir }
elseif (Test-JdkOk $env:JAVA_HOME $false) { $jdk = $env:JAVA_HOME }
else {
  # java already on PATH? resolve its install back to a JDK home; version gate
  # skips shims (fail the bin\java.exe check) and old JDKs (fail the 21+ gate).
  $javaCmd = Get-Command java -ErrorAction SilentlyContinue
  $fromPath = $null
  if ($javaCmd) { $fromPath = Split-Path -Parent (Split-Path -Parent $javaCmd.Source) }
  if (Test-JdkOk $fromPath $false) { $jdk = $fromPath }
  else {
    foreach ($rootDir in @("C:\Program Files\Java", "D:\Program Files\Java", "C:\Program Files\Eclipse Adoptium", "C:\Program Files\Microsoft", "C:\Program Files\Amazon Corretto")) {
      if (-not (Test-Path $rootDir)) { continue }
      $cand = Get-ChildItem $rootDir -Directory | Sort-Object Name -Descending |
        Where-Object { Test-JdkOk $_.FullName $false } | Select-Object -First 1
      if ($cand) { $jdk = $cand.FullName; break }
    }
  }
}

# --- Maven (only needed when mvn is not already on PATH) ---
$maven = $null
$mvnCmd = Get-Command mvn -ErrorAction SilentlyContinue
if (-not $mvnCmd) {
  if ($MavenDir -and (Test-Path (Join-Path $MavenDir "bin\mvn.cmd"))) { $maven = $MavenDir }
  else {
    foreach ($rootDir in @("C:\", "D:\", "C:\Program Files", "D:\Program Files")) {
      $cand = Get-ChildItem $rootDir -Directory -Filter "apache-maven-*" -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
      if ($cand -and (Test-Path (Join-Path $cand.FullName "bin\mvn.cmd"))) { $maven = $cand.FullName; break }
    }
  }
}

# --- apply ---
if ($jdk) {
  $env:JAVA_HOME = $jdk
  if ($maven) { $env:Path = "$jdk\bin;$maven\bin;" + $env:Path }
  else        { $env:Path = "$jdk\bin;" + $env:Path }
} else {
  Write-Warning "No JDK $minJdkMajor+ found. Fix it one of these ways:"
  Write-Warning '  - set JAVA_HOME to a JDK 21+ dir, or'
  Write-Warning '  - put a JDK 21+ on PATH, or'
  Write-Warning '  - create scripts\env.local.ps1 with: $JdkDir = "C:\path\to\jdk"'
}
if (-not $mvnCmd -and -not $maven) {
  Write-Warning "Maven not found (need 3.6+)."
  Write-Warning '  - install Maven on PATH, or'
  Write-Warning '  - create scripts\env.local.ps1 with: $MavenDir = "C:\path\to\maven"'
}

# --- local secrets (memory/.env, not for delivery/commit; see .env.example) ---
# KEY=VALUE lines. The startup default lives in services.ps1 (real embed when keys
# exist, -StubEmbed to degrade); a PROVIDER line here, when present, wins over it.
$dotenv = Join-Path (Split-Path -Parent $PSScriptRoot) ".env"
if (Test-Path $dotenv) {
  Get-Content $dotenv | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith("#")) {
      $parts = $line -split "=", 2
      if ($parts.Length -eq 2) { Set-Item ("Env:" + $parts[0].Trim()) $parts[1].Trim() }
    }
  }
  $keyNames = Get-Content $dotenv | Where-Object { $_ -match '^[A-Z]' } | ForEach-Object { ($_ -split "=", 2)[0].Trim() }
  Write-Output "loaded .env (keys: $($keyNames -join ', '))"
}

Write-Output "JAVA_HOME=$env:JAVA_HOME"
if ($maven) { Write-Output "MAVEN_HOME=$maven (prepended to PATH)" }
elseif ($mvnCmd) { Write-Output "mvn already on PATH" }

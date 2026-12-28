# Idempotent dev-service lifecycle for the lmg-mem project: one script, two targets.
# ============================================================
#   app : the lmg-mem Spring Boot resident on :8080
#         - start always takes over the port first: it kills any PREVIOUS lmg-mem
#           listener and only refuses when a non-lmg-mem process squats on 8080
#         - start always picks the NEWEST lmg-mem-*.jar in lmg-mem-app\target\ (Sort LastWriteTime),
#           so a stale jar can never shadow the current one
#         - start PRE-CHECKS the dev PostgreSQL and fails fast with the fix when it
#           is down; on an unhealthy boot it prints the last log errors + a hint
#   db  : the dev PostgreSQL instance on :5433 (portable PG under memory/dev/pg)
#
# Usage:
#   .\scripts\services.ps1 app start [-StubEmbed]  # REAL embeddings are the default
#   .\scripts\services.ps1 app stop | restart | status    # (-StubEmbed degrades to
#   .\scripts\services.ps1 db  init | start | stop | status   #  hash stubs; see below)
#
# Embedding startup default: openai whenever .env carries embed credentials, stub
# with a warning otherwise (fresh clone keeps working); -StubEmbed forces stub.
# A PROVIDER line in .env, when present, wins over this default. The DELIVERED
# application.yml still defaults to stub - external users have no credentials.
# The flag is named StubEmbed (NOT EmbedStub) on purpose, and [CmdletBinding()]
# makes binding STRICT - two defenses against the legacy "-Embed" flag:
#   1. "Embed" is not a prefix of "StubEmbed" (with "EmbedStub" it was, and prefix
#      binding silently inverted the OLD meaning of -Embed = opt INTO real embed);
#   2. without CmdletBinding a basic function collects unknown names into $args
#      SILENTLY - a typo like -StubEmbd would run real embed while looking degraded.
# This file only manages this project's own two services.
# ASCII-only per scripts/ convention (PS 5.1 reads BOM-less UTF-8 as ANSI).

[CmdletBinding()]
param(
  [string]$Target = "",
  [string]$Action = "",
  [switch]$StubEmbed
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$port = 8080

# ---------------- app : lmg-mem resident on :8080 ----------------

function Get-Listener {
  $c = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
  if (-not $c) { return $null }
  return (Get-CimInstance Win32_Process -Filter "ProcessId=$($c.OwningProcess)")
}

function Stop-App {
  $p = Get-Listener
  if (-not $p) { Write-Host "app stop: nothing listening on $port"; return $true }
  if ($p.CommandLine -notmatch 'lmg-mem') {
    Write-Host "app stop: REFUSED - port $port held by a non-lmg-mem process (pid $($p.ProcessId)), not killing it:"
    Write-Host "      $($p.CommandLine)"
    return $false
  }
  Stop-Process -Id $p.ProcessId -Force
  foreach ($i in 1..20) {
    if (-not (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue)) { break }
    Start-Sleep -Milliseconds 300
  }
  Write-Host "app stop: killed lmg-mem pid $($p.ProcessId)"
  return $true
}

# Print the last log errors plus a classified hint; the full-log pointer is the
# LAST resort, not the first report (digging the log should never be step one).
function Show-StartFailure([string]$why) {
  $log = Join-Path $root "logs\lmg-mem.log"
  Write-Host "app start: FAIL - $why"
  if (-not (Test-Path $log)) { Write-Host "      no log yet at $log"; return }
  $err = @(Get-Content $log -Tail 500 | Where-Object { $_ -match ' ERROR |Caused by:' } | Select-Object -Last 6)
  if ($err.Count -gt 0) {
    Write-Host "      last errors from logs\lmg-mem.log:"
    foreach ($l in $err) {
      if ($l.Length -gt 240) { $l = $l.Substring(0, 240) + "..." }
      Write-Host "        $l"
    }
    $all = $err -join " "
    if ($all -match 'Connection refused|Cannot create PoolableConnection|Unable to open JDBC') {
      Write-Host "      hint: DB unreachable - PostgreSQL down? (.\scripts\services.ps1 db start)"
    } elseif ($all -match 'Flyway') {
      Write-Host "      hint: Flyway schema mismatch - DB schema drifted from the migrations"
    } elseif ($all -match 'Unauthorized|401') {
      Write-Host "      hint: credentials rejected (embed endpoint?) - check .env keys"
    }
  }
  Write-Host "      full log: $log"
}

function Start-App {
  $jar = Get-ChildItem (Join-Path $root "lmg-mem-app\target") -Filter "lmg-mem-*.jar" |
    Sort-Object LastWriteTime | Select-Object -Last 1
  if (-not $jar) { Write-Host "app start: FAIL - no jar in lmg-mem-app\target\ (run: mvn package)"; return $false }

  # PRE-CHECK the DB before touching anything: Spring needs PostgreSQL, and a dead
  # PG used to surface only as a buried log error after the 48s health timeout.
  if (-not (Test-Path $data)) {
    Write-Host "app start: FAIL - no PG data dir at dev\pgdata (fresh machine?)."
    Write-Host "      fix: .\scripts\services.ps1 db init"
    return $false
  }
  & (Join-Path $pgbin "pg_ctl.exe") @("-D", $data, "status") | Out-Null
  if ($LASTEXITCODE -ne 0) {
    if (Get-NetTCPConnection -LocalPort 5433 -State Listen -ErrorAction SilentlyContinue) {
      Write-Host "app start: FAIL - port 5433 is served by a PostgreSQL that is NOT dev\pgdata."
      Write-Host "      stop that cluster in its own checkout, or see dev\pg.log"
    } else {
      Write-Host "app start: FAIL - PostgreSQL (127.0.0.1:5433) is not running."
      Write-Host "      fix: .\scripts\services.ps1 db start"
    }
    return $false
  }
  if (-not (Stop-App)) { return $false }

  . (Join-Path $PSScriptRoot "env.ps1")
  # Embedding startup default = real (openai) when credentials exist. This is the
  # STARTUP face only - the delivered application.yml default stays stub. A PROVIDER
  # line in .env (loaded above) is an explicit choice and wins over the default.
  if ($StubEmbed) {
    $env:LMG_MEM_EMBED_PROVIDER = "stub"
    $emb = "stub (-StubEmbed)"
  } elseif ($env:LMG_MEM_EMBED_PROVIDER) {
    $emb = "$($env:LMG_MEM_EMBED_PROVIDER) (.env)"
    if ($env:LMG_MEM_EMBED_PROVIDER -eq "openai" -and -not $env:LMG_MEM_EMBED_API_KEY) {
      $env:LMG_MEM_EMBED_PROVIDER = "stub"
      $emb = "stub (fallback: .env wants openai but has no API key)"
      Write-Warning "app start: .env asks for openai embed but has no API key - falling back to stub"
    }
  } elseif ($env:LMG_MEM_EMBED_API_KEY) {
    $env:LMG_MEM_EMBED_PROVIDER = "openai"
    $emb = "openai (default)"
  } else {
    $env:LMG_MEM_EMBED_PROVIDER = "stub"
    $emb = "stub (fallback: no embed keys in .env)"
    Write-Warning "app start: no embed credentials in .env - embedding falls back to stub"
  }

  # File logging is the single source of truth (Spring Boot rolling -> logs/lmg-mem.log under
  # $root); stdout/stderr are dropped: Start-Process -Redirect* OVERWRITES on every restart,
  # which truncated historical stacks (post-mortem evidence loss, found via controlled replay).
  $p = Start-Process -FilePath (Join-Path $env:JAVA_HOME "bin\java.exe") -ArgumentList "-jar", $jar.FullName `
    -WorkingDirectory $root -PassThru -WindowStyle Hidden

  $up = $false
  foreach ($i in 1..60) {
    try {
      $h = Invoke-RestMethod "http://127.0.0.1:$port/actuator/health" -TimeoutSec 2
      if ($h.status -eq 'UP') { $up = $true; break }
    } catch {}
    if ($p.HasExited) { Show-StartFailure "process exited early"; return $false }
    Start-Sleep -Milliseconds 800
  }
  if (-not $up) { Show-StartFailure "not healthy after 48s"; return $false }
  Write-Host "app start: OK  pid=$($p.Id)  jar=$($jar.Name)  embedding=$emb  log=logs\lmg-mem.log"
  return $true
}

function Show-AppStatus {
  $p = Get-Listener
  if (-not $p) { Write-Host "app status: nothing listening on $port"; return }
  Write-Host "app status: pid=$($p.ProcessId)"
  Write-Host "        cmd=$($p.CommandLine)"
  try {
    $h = Invoke-RestMethod "http://127.0.0.1:$port/actuator/health" -TimeoutSec 2
    $ct = (Invoke-WebRequest -UseBasicParsing "http://127.0.0.1:$port/memories/search?q=x&context_id=/root").Headers["Content-Type"]
    Write-Host "        health=$($h.status)  content-type=$ct"
  } catch { Write-Host "        health=UNREACHABLE" }
}

# ---------------- db : dev PostgreSQL on :5433 ----------------

$pgbin = Join-Path $root "dev\pg\pgsql\bin"   # EDB zip layout: pgsql/bin
if (-not (Test-Path $pgbin)) { $pgbin = Join-Path $root "dev\pg\bin" }  # fallback: flattened layout
$data  = Join-Path $root "dev\pgdata"
$dblog = Join-Path $root "dev\pg.log"

function Run($exe, $exeArgs) { & $exe @exeArgs; if ($LASTEXITCODE -ne 0) { throw "$exe failed ($LASTEXITCODE)" } }

function Initialize-Db {
  if (-not (Test-Path $data)) {
    Run (Join-Path $pgbin "initdb.exe") @("-D", $data, "-U", "lmg", "-A", "trust", "--locale=C", "--encoding=UTF8")
    # local-only listen + fixed dev port 5433 (avoid clashing with any system PG on 5432)
    Add-Content (Join-Path $data "postgresql.conf") "`nport = 5433`nlisten_addresses = '127.0.0.1'"
  }
  # ensure server running (init must be self-contained: createdb needs a live server)
  Start-Db
  # ensure database exists (idempotent rerun)
  $exists = & (Join-Path $pgbin "psql.exe") @("-h", "127.0.0.1", "-p", "5433", "-U", "lmg", "-d", "postgres", "-tAc", "SELECT 1 FROM pg_database WHERE datname='lmg_mem'")
  if ("$exists" -notmatch "1") {
    Run (Join-Path $pgbin "createdb.exe") @("-h", "127.0.0.1", "-p", "5433", "-U", "lmg", "lmg_mem")
  }
  Write-Output "dev db ready: 127.0.0.1:5433/lmg_mem (user lmg, trust auth)"
}

function Start-Db {
  # idempotent: a rerun while already up must skip, not error out of pg_ctl
  & (Join-Path $pgbin "pg_ctl.exe") @("-D", $data, "status") | Out-Null
  if ($LASTEXITCODE -eq 0) { Write-Output "already running (skipped)"; return }
  # Start-Process (own hidden console): on Windows pg_ctl spawns postgres via a cmd wrapper
  # that sits on the CALLER's console; every process on that console receives Ctrl+C, and
  # postgres maps it to fast shutdown. A detached console keeps PG immune to Ctrl+C in any
  # user terminal. NOTE: no -Wait here - Start-Process -Wait also waits for the detached
  # postgres tree pg_ctl leaves behind (observed: hangs forever). WaitForExit() on the
  # Process object waits for pg_ctl itself, which is what -w's exit code is about.
  $p = Start-Process -FilePath (Join-Path $pgbin "pg_ctl.exe") `
    -ArgumentList @("-D", $data, "-l", $dblog, "-w", "start") `
    -WindowStyle Hidden -PassThru
  if (-not $p.WaitForExit(90000)) { throw "pg_ctl start timed out after 90s" }
  if ($p.ExitCode -ne 0) { throw "pg_ctl start failed ($($p.ExitCode))" }
  Write-Output "started (detached console, log: $dblog)"
}

function Stop-Db {
  Run (Join-Path $pgbin "pg_ctl.exe") @("-D", $data, "-m", "fast", "-w", "stop")
  Write-Output "stopped"
}

function Show-DbStatus {
  & (Join-Path $pgbin "pg_ctl.exe") @("-D", $data, "status")
}

# ---------------- dispatch ----------------

# try/catch so a throwing path (Run throws on pg_ctl / initdb failure) still exits
# non-zero with the message printed - without it the caller sees a stale $LASTEXITCODE.
try {

switch ("$Target|$Action") {
  "app|start"   { if (-not (Start-App)) { exit 1 } }
  "app|stop"    { if (-not (Stop-App)) { exit 1 } }
  "app|restart" { if (-not (Start-App)) { exit 1 } }   # Start-App stops any previous instance first
  "app|status"  { Show-AppStatus }
  "db|init"     { Initialize-Db }
  "db|start"    { Start-Db }
  "db|stop"     { Stop-Db }
  "db|status"   { Show-DbStatus }
  default {
    Write-Host "usage: .\scripts\services.ps1 <app|db> <action> [-StubEmbed]"
    Write-Host "  app start [-StubEmbed] | stop | restart | status   (lmg-mem resident, :8080; real embed default)"
    Write-Host "  db  init | start | stop | status                  (dev PostgreSQL, :5433)"
    exit 1
  }
}

} catch {
  Write-Host "error: $($_.Exception.Message)"
  exit 1
}

# Always exit explicitly: a .ps1 ending without exit leaves the caller's
# $LASTEXITCODE at its stale previous value (profile leftovers etc.).
exit 0

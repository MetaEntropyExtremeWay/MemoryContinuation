# Automated first-boot check for the delivery form (app-image + portable PG baseline).
# Boots lmg-mem.exe against a FRESH throwaway data dir (true first boot: initdb -> start ->
# createdb -> Flyway), asserts /actuator/health is UP incl. db, then tears everything down
# and removes the throwaway dir. Requires build/lmg/lmg-mem (see README, delivery form).
# ASCII only (PS 5.1 + UTF-8-no-BOM pitfall).
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot

$exe = Join-Path $root "build\lmg\lmg-mem\lmg-mem.exe"
$pg  = Join-Path $root "dev\spike-clean\pgsql"
if (-not (Test-Path $exe)) { Write-Output "FAIL  app-image not found: $exe (rebuild via jpackage, see README)"; exit 1 }
if (-not (Test-Path (Join-Path $pg "bin\pg_ctl.exe"))) { Write-Output "FAIL  portable PG baseline not found: $pg"; exit 1 }

$stamp   = Get-Date -Format "yyyyMMdd-HHmmss"
$dataDir = Join-Path $root "dev\spike-delivery\auto-$stamp"
$log     = Join-Path $root "dev\spike-delivery\auto-$stamp.log"

$env:LMG_MEM_PG_DIR  = $pg
$env:LMG_MEM_PG_DATA = $dataDir
$env:LMG_MEM_PG_PORT = "5435"
$env:LMG_MEM_DB_NAME = "lmg_mem"
$env:LMG_MEM_PORT    = "8081"
# File log into the throwaway set too: default would be logs/lmg-mem.log under CWD (memory/),
# colliding with the resident dev app writing the same rolling file.
$env:LMG_MEM_LOG_FILE = Join-Path $root "dev\spike-delivery\auto-$stamp.applog"

# Start-Process with file redirect: the app spawns a postgres daemon; keeping it out of
# this script's pipe avoids the inherited-handle hang (grandchild never closes the pipe).
$app = Start-Process -FilePath $exe -WorkingDirectory $root -RedirectStandardOutput $log -PassThru -WindowStyle Hidden
$h = $null
for ($i = 0; $i -lt 90; $i++) {
  try { $h = Invoke-RestMethod "http://127.0.0.1:8081/actuator/health" -TimeoutSec 2; break } catch { Start-Sleep -Seconds 1 }
}

$fail = 1
try {
  if ($null -ne $h -and $h.status -eq "UP" -and $h.components.db.status -eq "UP") {
    Write-Output "PASS  delivery first boot (fresh dir): health UP + db UP"
    Write-Output "      data dir and log cleaned: auto-$stamp"
    $fail = 0
  } else {
    Write-Output "FAIL  health not UP+db after 90s (log: $log)"
  }
} finally {
  Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue
  try { & (Join-Path $pg "bin\pg_ctl.exe") -D $dataDir stop | Out-Null } catch { }
  Start-Sleep -Seconds 2
  Remove-Item $dataDir -Recurse -Force -ErrorAction SilentlyContinue
  Remove-Item $log -Force -ErrorAction SilentlyContinue
  Remove-Item $env:LMG_MEM_LOG_FILE -Force -ErrorAction SilentlyContinue
}
exit $fail

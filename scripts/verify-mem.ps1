# One-shot acceptance for lmg-mem: build -> ensure dev DB -> boot app -> health + schema asserts -> teardown.
# ASCII only (PS 5.1 + UTF-8-no-BOM pitfall).
param([switch]$SkipBuild)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot "env.ps1")
if (-not $env:JAVA_HOME) { throw "JAVA_HOME not set (see scripts\env.ps1)" }

$fail = 0
function Check($name, $cond) {
  if ($cond) { Write-Output "PASS  $name" } else { Write-Output "FAIL  $name"; $script:fail = 1 }
}

# 1. build
if (-not $SkipBuild) {
  $mvn = "D:\apache-maven-3.8.4\bin\mvn.cmd"
  Push-Location $root
  # PS 5.1: EAP=Stop turns native stderr (e.g. Mockito self-attach warning) into a
  # terminating NativeCommandError. Drop EAP around the call, merge+discard output,
  # judge by LASTEXITCODE only.
  $ErrorActionPreference = "Continue"
  # keep build output on disk (quiet flag): a swallowed transient failure is
  # undiagnosable - the exit code alone says nothing about which test flaked.
  $mvnLog = Join-Path $root "dev\mvn-verify.log"
  & $mvn -B -q package 2>&1 | Out-File -FilePath $mvnLog -Encoding utf8
  $mvnRc = $LASTEXITCODE
  $ErrorActionPreference = "Stop"
  Pop-Location
  Check "mvn package" ($mvnRc -eq 0)
  if ($mvnRc -ne 0) { Write-Output "mvn output: $mvnLog"; exit 1 }
}

# 2. dev DB (idempotent: initdb/start/createdb as needed)
& (Join-Path $PSScriptRoot "services.ps1") db init | Out-Null
Check "dev db up" ($LASTEXITCODE -eq 0)

# 3. boot app (take over 8080 from any previous lmg-mem instance first)
& (Join-Path $PSScriptRoot "services.ps1") app stop
if ($LASTEXITCODE -ne 0) { Write-Output "FAIL  port 8080 held by a non-lmg-mem process"; exit 1 }
$jar = Get-ChildItem (Join-Path $root "lmg-mem-app\target") -Filter "lmg-mem-*.jar" | Sort-Object LastWriteTime | Select-Object -Last 1
if (-not $jar) { Write-Output "FAIL  no jar in lmg-mem-app\target\"; exit 1 }
$log = Join-Path $root "dev\verify-app.log"
# ASCII suffix override (default is CJK full-width parens - this script is ASCII-only).
$env:LMG_MEM_SEARCH_DEPRECATED_SUFFIX = " [stale]"
$app = Start-Process -FilePath (Join-Path $env:JAVA_HOME "bin\java.exe") -ArgumentList "-jar", $jar.FullName `
  -WorkingDirectory $root -RedirectStandardOutput $log -PassThru -WindowStyle Hidden
$health = $null
for ($i = 0; $i -lt 30; $i++) {
  try { $health = Invoke-RestMethod "http://127.0.0.1:8080/actuator/health" -TimeoutSec 2; break } catch { Start-Sleep -Milliseconds 800 }
}
try {
  Check "health UP" ($null -ne $health -and $health.status -eq "UP")
  Check "db component UP" ($null -ne $health -and $health.components.db.status -eq "UP")
  $own = Get-NetTCPConnection -LocalPort 8080 -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
  Check "app owns 8080" ($null -ne $own -and $own.OwningProcess -eq $app.Id)
} finally { }

$psql = Join-Path $root "dev\pg\pgsql\bin\psql.exe"
function Q($sql) { (& $psql -h 127.0.0.1 -p 5433 -U lmg -d lmg_mem -tAc $sql) -join "" }

try {
  # flyway applied count must equal the shipped migration files (self-maintaining:
  # a hardcoded version would go stale whenever migrations are added).
  $migs = (Get-ChildItem (Join-Path $root "lmg-mem-core\src\main\resources\db\migration") -Filter "V*.sql").Count
  Check "flyway all migrations applied ($migs)" ((Q "SELECT count(*) FROM flyway_schema_history WHERE success") -eq "$migs")
  Check "table contexts"    ((Q "SELECT count(*) FROM pg_tables WHERE tablename='contexts'") -eq "1")
  Check "table memories"    ((Q "SELECT count(*) FROM pg_tables WHERE tablename='memories'") -eq "1")
  Check "table outbox_event" ((Q "SELECT count(*) FROM pg_tables WHERE tablename='outbox_event'") -eq "1")
  Check "table memories_vec" ((Q "SELECT count(*) FROM pg_tables WHERE tablename='memories_vec'") -eq "1")
  Check "table audit_log"   ((Q "SELECT count(*) FROM pg_tables WHERE tablename='audit_log'") -eq "1")
  Check "table review_queue" ((Q "SELECT count(*) FROM pg_tables WHERE tablename='review_queue'") -eq "1")
  Check "halfvec hnsw index" ((Q "SELECT count(*) FROM pg_indexes WHERE indexname='idx_mem_vec_hnsw'") -eq "1")
  Check "trgm gin index"    ((Q "SELECT count(*) FROM pg_indexes WHERE indexname='idx_mem_doc_trgm'") -eq "1")
  Check "root seed"          ((Q "SELECT count(*) FROM contexts WHERE context_id='/root' AND layer='root'") -eq "1")

  # 4. end-to-end: write -> async index (worker on by default in this boot)
  $name = "verify-e2e-" + (Get-Date -Format "yyyyMMddHHmmss")
  $rid = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/doc-save" `
    -ContentType "application/json" -Body ('{"context_id":"/root","name":"' + $name + '","doc":"verify end to end indexing"}')
  $memId = $rid.mem_id
  $indexed = $false
  for ($i = 0; $i -lt 15; $i++) {
    if ((Q "SELECT emb_status FROM memories WHERE mem_id='$memId'") -eq "success") { $indexed = $true; break }
    Start-Sleep -Milliseconds 1000
  }
  Check "write -> async index (emb_status=success)" $indexed
  Check "vector row landed (2560d)" ((Q "SELECT vector_dims(embedding) FROM memories_vec WHERE mem_id='$memId'") -eq "2560")
  Check "outbox drained" ((Q "SELECT count(*) FROM outbox_event WHERE mem_id='$memId' AND status='pending'") -eq "0")

  # 5. search e2e: exact-doc query recalls the row, response leaks no value.
  #    Recall = the written row is IN results (an aborted earlier run can leave
  #    an identical-doc sibling at /root - rank-1 among exact ties is a coin
  #    flip, so first-position is not the contract).
  $eq = [uri]::EscapeDataString("verify end to end indexing")
  $sr = Invoke-RestMethod "http://127.0.0.1:8080/memories/search?q=$eq&context_id=/root&topk=5"
  $results = @($sr.results) # PS 5.1: single-element arrays collapse to scalars
  $hit = $results | Where-Object { $_.mem_id -eq $memId } | Select-Object -First 1
  Check "search recalls written row" ($null -ne $hit)
  Check "search response hides value" ($null -ne $hit -and -not ($hit.PSObject.Properties.Name -contains "value"))

  # 5b. M5 e2e: skill-save writes a defn with a value body -> load-context lists it
  #     (no value), skill-get returns the body (the ONLY endpoint exposing value), audit row lands.
  $fnName = "verify-fn-" + (Get-Date -Format "yyyyMMddHHmmss")
  $rfn = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/skill-save" `
    -ContentType "application/json" -Body ('{"context_id":"/root","kind":"defn","name":"' + $fnName + '","doc":"verify function endpoint body","value":"(define (' + $fnName + ' x)\n  x)"}')
  $lc = Invoke-RestMethod "http://127.0.0.1:8080/memories/load-context?context_id=/root&topk=32"
  $lcRows = @($lc.results | Where-Object { $_.mem_id -eq $rfn.mem_id })
  Check "load-context lists written defn" ($lcRows.Count -eq 1)
  Check "load-context hides value" ($lcRows.Count -eq 1 -and -not ($lcRows[0].PSObject.Properties.Name -contains "value"))
  $fv = Invoke-RestMethod "http://127.0.0.1:8080/memories/get?context_id=/root&name=$fnName&facet=body&kind=defn"
  Check "get body face returns value body" ($fv.value -eq "(define ($fnName x)`n  x)")
  Check "function fetch audited" ((Q "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name='$fnName' AND hit") -eq "1")

  # 5c. contexts tree mgmt + load-context dual zone: create returns node;
  #     is@project row lands in ambient for a session under it and NOT in
  #     results (zones disjoint by construction - chain resolution is exercised
  #     implicitly: load-context walks session -> project -> root to pick the
  #     row up). GET /contexts/chain was retired from the HTTP face, so the
  #     chain-walk assert lives here now.
  $ctxName = "/verify-ctx-" + (Get-Date -Format "yyyyMMddHHmmss")
  $rc1 = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/contexts" `
    -ContentType "application/json" -Body ('{"context_id":"' + $ctxName + '","parent_id":"/root","layer":"project","label":"verify probe"}')
  Check "contexts create returns node" ($rc1.context_id -eq $ctxName -and $rc1.layer -eq "project")
  $ambName = "verify-amb-" + (Get-Date -Format "yyyyMMddHHmmss")
  $ra = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/doc-save" `
    -ContentType "application/json" -Body ('{"context_id":"' + $ctxName + '","name":"' + $ambName + '","doc":"verify ambient zone row"}')
  $ctxSess = $ctxName + "/s"
  Invoke-RestMethod -Method Post "http://127.0.0.1:8080/contexts" `
    -ContentType "application/json" -Body ('{"context_id":"' + $ctxSess + '","parent_id":"' + $ctxName + '","layer":"session","label":"verify session"}') | Out-Null
  $lc2 = Invoke-RestMethod "http://127.0.0.1:8080/memories/load-context?context_id=$ctxSess&topk=10"
  $ambRows = @($lc2.ambient | Where-Object { $_.mem_id -eq $ra.mem_id }) # PS 5.1: collapse guard
  $resRows = @($lc2.results | Where-Object { $_.mem_id -eq $ra.mem_id })
  Check "load-context ambient carries is@project" ($ambRows.Count -eq 1)
  Check "load-context results excludes ambient row" ($resRows.Count -eq 0)

  # (5d failure-strike / deprecated HTTP face and 5f /reviews endpoint were
  #  retired from the HTTP surface at 0.9.83 - service-layer fallbacks remain,
  #  covered by the Maven suite. Acceptance here only asserts live endpoints.)

  # 5e. same-name rebuild after destroy - destroyed tombstone releases the
  #     name (new mem_id), stays queryable by old id as destroyed; write event audited.
  #     Destroy is by mem_id: probes sit in /root, where by-name destroy is the
  #     admin-only guard face (403) while by-id destroy is unrestricted.
  $rbName = "verify-rb-" + (Get-Date -Format "yyyyMMddHHmmss")
  $rb1 = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/doc-save" `
    -ContentType "application/json" -Body ('{"context_id":"/root","name":"' + $rbName + '","doc":"verify rebuild v1"}')
  Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/destroy" `
    -ContentType "application/json" -Body ('{"mem_id":"' + $rb1.mem_id + '"}') | Out-Null
  $rb2 = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/doc-save" `
    -ContentType "application/json" -Body ('{"context_id":"/root","name":"' + $rbName + '","doc":"verify rebuild v2"}')
  $rbIt = Invoke-RestMethod "http://127.0.0.1:8080/memories/get?context_id=/root&name=$rbName&facet=doc"
  $rbOld = Invoke-RestMethod "http://127.0.0.1:8080/memories/get?mem_id=$($rb1.mem_id)&facet=doc"
  Check "rebuild takes over the name" ($rb2.mem_id -ne $rb1.mem_id -and $rbIt.mem_id -eq $rb2.mem_id -and $rbIt.status -eq "active")
  Check "old row stays destroyed tombstone" ($rbOld.status -eq "destroyed")
  Check "write audited" ((Q "SELECT count(*) FROM audit_log WHERE event='write' AND mem_id='$($rb2.mem_id)' AND hit") -eq "1")

  # 5f. (retired with the /reviews endpoint at 0.9.83 - see note above 5e)

  # best-effort cleanup: root-layer probes are destroyed by mem_id (by-name destroy
  # in /root hits the admin-only guard, 403 - silently swallowed by the old by-name
  # cleanup, leaving probe rows behind to pollute later runs' search checks).
  try { Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/destroy" `
    -ContentType "application/json" -Body ('{"mem_id":"' + $rid.mem_id + '"}') | Out-Null } catch { }
  try { Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/destroy" `
    -ContentType "application/json" -Body ('{"mem_id":"' + $rfn.mem_id + '"}') | Out-Null } catch { }
  try { Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/destroy" `
    -ContentType "application/json" -Body ('{"mem_id":"' + $ra.mem_id + '"}') | Out-Null } catch { }
  try { Invoke-RestMethod -Method Post "http://127.0.0.1:8080/memories/destroy" `
    -ContentType "application/json" -Body ('{"mem_id":"' + $rb2.mem_id + '"}') | Out-Null } catch { }
  # dual-zone probe rows sit under the throwaway context tree - remove the
  # tombstone + both context rows outright (no FK order to honor).
  try { Q "DELETE FROM memories WHERE mem_id='$($ra.mem_id)'" | Out-Null } catch { }
  try { Q "DELETE FROM contexts WHERE context_id IN ('$ctxName','$ctxSess')" | Out-Null } catch { }
} finally {
  Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue
}

if ($fail -eq 0) { Write-Output "ALL PASS"; exit 0 } else { Write-Output "HAS FAILURES (app log: $log)"; exit 1 }

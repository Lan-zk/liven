param(
  [string]$Fixture = 'E:\File\self\github\java-hot-dev\phase0\fixtures\boot27-hello',
  [Parameter(Mandatory=$true)][string]$PublishDir
)

$mvn = 'D:\WorkLocal\HuanJ\maven\apache-maven-3.9.6\bin\mvn.cmd'
$mvnArgs = "-q -s D:/WorkLocal/HuanJ/maven/settings-onelink.xml -Dmaven.repo.local=D:/WorkLocal/HuanJ/maven/repo -DskipTests compile -f `"$Fixture\pom.xml`""
$out = & cmd.exe /c "`"$mvn`" $mvnArgs" 2>&1 | Out-String
$code = $LASTEXITCODE
if ($code -ne 0) {
  [pscustomobject]@{ status = 'compile_error'; exitCode = $code; output = $out.Trim() } | ConvertTo-Json -Compress
  exit 1
}

$srcRoot = Join-Path $Fixture 'target\classes'
$copied = New-Object System.Collections.ArrayList
$deleted = New-Object System.Collections.ArrayList
$srcRel = @{}

if (-not (Test-Path $PublishDir)) { New-Item -ItemType Directory -Force $PublishDir | Out-Null }

foreach ($f in Get-ChildItem $srcRoot -Recurse -File) {
  $rel = $f.FullName.Substring($srcRoot.Length).TrimStart('\')
  $srcRel[$rel] = $true
  $dest = Join-Path $PublishDir $rel
  $destDir = Split-Path $dest -Parent
  if (-not (Test-Path $destDir)) { New-Item -ItemType Directory -Force $destDir | Out-Null }
  $need = $true
  if (Test-Path $dest) {
    $df = Get-Item $dest
    if ($df.Length -eq $f.Length) {
      $h1 = (Get-FileHash $f.FullName -Algorithm SHA256).Hash
      $h2 = (Get-FileHash $dest -Algorithm SHA256).Hash
      if ($h1 -eq $h2) { $need = $false }
    }
  }
  if ($need) {
    Copy-Item $f.FullName $dest -Force
    [void]$copied.Add($rel)
  }
}

foreach ($f in Get-ChildItem $PublishDir -Recurse -File) {
  $rel = $f.FullName.Substring($PublishDir.Length).TrimStart('\')
  if (-not $srcRel.ContainsKey($rel)) {
    Remove-Item $f.FullName -Force
    [void]$deleted.Add($rel)
  }
}

$status = if ($copied.Count -eq 0 -and $deleted.Count -eq 0) { 'no_changes' } else { 'published' }
[pscustomobject]@{
  status = $status
  exitCode = 0
  copied = @($copied)
  deleted = @($deleted)
  output = $out.Trim()
} | ConvertTo-Json -Depth 4 -Compress

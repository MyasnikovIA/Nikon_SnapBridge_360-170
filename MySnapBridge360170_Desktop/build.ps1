$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$src = Join-Path $root 'src\main\java'
$out = Join-Path $root 'target\classes'
$jar = Join-Path $root 'target\MySnapBridge360170-Desktop.jar'
New-Item -ItemType Directory -Force -Path $out | Out-Null
$files = Get-ChildItem -LiteralPath $src -Recurse -Filter '*.java' |
    ForEach-Object { $_.FullName }
if ($files.Count -eq 0) {
    throw "Java sources not found in $src"
}
& javac --release 17 -encoding UTF-8 -d $out $files
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& jar --create --file $jar --main-class ru.miacomsoft.nikon.Main -C $out .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "Built $jar"

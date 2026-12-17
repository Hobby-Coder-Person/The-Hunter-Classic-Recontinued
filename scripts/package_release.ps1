param(
    [string]$OutputPath,
    [string]$Javac,
    [string]$Python
)
$ErrorActionPreference = 'Stop'
$toolkitRoot = Split-Path $PSScriptRoot -Parent
if (-not $OutputPath) { $OutputPath = Join-Path $toolkitRoot 'dist/thehunter-offline-toolkit.zip' }
$OutputPath = [IO.Path]::GetFullPath($OutputPath)
if (Test-Path -LiteralPath $OutputPath) { throw "Output already exists; choose a new -OutputPath: $OutputPath" }
if (-not $Javac) {
    if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/javac.exe'))) {
        $Javac = Join-Path $env:JAVA_HOME 'bin/javac.exe'
    } else {
        $compiler = Get-Command javac -ErrorAction SilentlyContinue
        if ($compiler) { $Javac = $compiler.Source }
    }
}
if (-not $Javac -or -not (Test-Path -LiteralPath $Javac)) { throw 'Pass -Javac with the path to a JDK compiler (Java 8+).' }
if (-not $Python) {
    $interpreter = Get-Command python -ErrorAction SilentlyContinue
    if ($interpreter) { $Python = $interpreter.Source }
}
if (-not $Python -or -not (Test-Path -LiteralPath $Python)) { throw 'Pass -Python with a Python 3 interpreter for the preservation and trainer tests.' }
$stageRoot = Join-Path $toolkitRoot 'dist'
$stage = Join-Path $stageRoot ('hunter-release-' + [Guid]::NewGuid().ToString('N'))
$release = Join-Path $stage 'offline-tool'
New-Item -ItemType Directory -Path $release | Out-Null
try {
    # An allowlist is deliberate: adding private folders cannot silently change a release.
    $files = @(
        'README.md', 'LICENSE', '.gitignore', '.gitattributes', 'build.cmd', 'Play Offline.cmd', 'START HERE.txt',
        'docs/PROTOCOL.md', 'docs/DEVELOPMENT.md', 'docs/TRAINER.md', 'docs/CONTRIBUTING.md',
        'java/build.cmd', 'java/run.cmd', 'java/test.cmd',
        'scripts/find_java.cmd', 'scripts/hosts_on.cmd', 'scripts/hosts_off.cmd',
        'scripts/install_cert.cmd', 'scripts/package_release.ps1', 'scripts/package_player.ps1',
        'assist/hunter_assist.c', 'assist/build.cmd',
        'trainer/py/trainer/signatures.json',
        'certs/regenerate.cmd', 'certs/san.cnf',
        'mods/README.md', 'mods/mod.schema.json',
        'data/README.txt', 'data/responses/README.txt', 'data/static/README.txt'
    )
    foreach ($relative in $files) {
        $target = Join-Path $release $relative
        New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
        Copy-Item -LiteralPath (Join-Path $toolkitRoot $relative) -Destination $target
    }
    foreach ($relative in @('java/src/offline', 'java/test/offline')) {
        $target = Join-Path $release $relative
        New-Item -ItemType Directory -Force -Path $target | Out-Null
        Get-ChildItem -LiteralPath (Join-Path $toolkitRoot $relative) -Filter '*.java' -File |
            ForEach-Object { Copy-Item -LiteralPath $_.FullName -Destination $target }
    }
    # Ship trainer source, never its local configuration, logs, captures or caches.
    Get-ChildItem -LiteralPath (Join-Path $toolkitRoot 'trainer') -Recurse -File -Filter '*.py' |
        Where-Object { $_.FullName -notmatch '[\\/](gui_capture|__pycache__)[\\/]' } |
        ForEach-Object {
            $relative = $_.FullName.Substring($toolkitRoot.Length + 1)
            $target = Join-Path $release $relative
            New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
            Copy-Item -LiteralPath $_.FullName -Destination $target
        }
    foreach ($example in @('example-spawn-rates', 'example-custom-weapon', 'trainer-animal-spawning', 'trainer-ballistics', 'trainer-no-noise')) {
        $target = Join-Path $release "mods/$example"
        New-Item -ItemType Directory -Path $target | Out-Null
        $manifest = Get-Content -LiteralPath (Join-Path $toolkitRoot "mods/$example/mod.json") -Raw | ConvertFrom-Json
        $manifest.enabled = $false
        $json = $manifest | ConvertTo-Json -Depth 100
        [IO.File]::WriteAllText((Join-Path $target 'mod.json'), $json, (New-Object Text.UTF8Encoding($false)))
    }
    $bin = Join-Path $release 'java/bin'
    New-Item -ItemType Directory -Path $bin | Out-Null
    $sources = @(Get-ChildItem -LiteralPath (Join-Path $release 'java/src/offline') -Filter '*.java' -File | ForEach-Object { $_.FullName })
    $compilerVersion = (& $Javac -version 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 0) { throw 'Cannot run javac.' }
    if ($compilerVersion -match 'javac 1\.8\.') { $compatibility = @('-source', '8', '-target', '8') }
    else { $compatibility = @('--release', '8') }
    & $Javac -encoding UTF-8 @compatibility '-Xlint:-options' -d $bin @sources
    if ($LASTEXITCODE -ne 0) { throw 'Release compilation failed.' }
    if (-not (Test-Path -LiteralPath (Join-Path $bin 'offline/App.class'))) {
        throw "Compiler produced no App.class from $($sources.Count) source files."
    }
    $testBin = Join-Path $stage 'test-bin'
    New-Item -ItemType Directory -Path $testBin | Out-Null
    $tests = @(Get-ChildItem -LiteralPath (Join-Path $release 'java/test/offline') -Filter '*.java' -File | ForEach-Object { $_.FullName })
    $testCompileArgs = @('-encoding', 'UTF-8') + $compatibility + @('-Xlint:-options', '-classpath', $bin, '-d', $testBin) + $tests
    & $Javac @testCompileArgs
    if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed.' }
    $java = Join-Path (Split-Path $Javac -Parent) 'java.exe'
    & $java -cp "$bin;$testBin" offline.RegressionTests
    if ($LASTEXITCODE -ne 0) { throw 'Release regression tests failed.' }
    & $java -cp "$bin;$testBin" offline.PreservationTests
    if ($LASTEXITCODE -ne 0) { throw 'Preservation regression tests failed.' }
    Push-Location $release
    try {
        & $java -cp "$bin;$testBin" offline.CaptureTests
        if ($LASTEXITCODE -ne 0) { throw 'Capture regression tests failed.' }
    & $java -cp "$bin;$testBin" offline.SessionTests
    if ($LASTEXITCODE -ne 0) { throw 'Session-state regression tests failed.' }
    & $java -cp "$bin;$testBin" offline.PlayerTests
    if ($LASTEXITCODE -ne 0) { throw 'Player regression tests failed.' }
    } finally { Pop-Location }
    # The trainer harness writes settings and GUI probes. Test a separate copy
    # so those generated artifacts cannot get into the release.
    $trainerTests = Join-Path $stage 'trainer-tests'
    Copy-Item -LiteralPath (Join-Path $release 'trainer') -Destination $trainerTests -Recurse
    & $Python -B (Join-Path $trainerTests 'tools/test_load.py')
    if ($LASTEXITCODE -ne 0) { throw 'Trainer load tests failed.' }
    & $Python -B (Join-Path $trainerTests 'tools/test_remote.py')
    if ($LASTEXITCODE -ne 0) { throw 'Trainer remote backend tests failed.' }
    New-Item -ItemType Directory -Force -Path (Split-Path $OutputPath -Parent) | Out-Null
    # Archive in staging, then move the finished file to the requested destination.
    $archive = Join-Path $stage 'release.zip'
    Compress-Archive -LiteralPath $release -DestinationPath $archive
    Move-Item -LiteralPath $archive -Destination $OutputPath
    $hash = (Get-FileHash -LiteralPath $OutputPath -Algorithm SHA256).Hash
    [IO.File]::WriteAllText(($OutputPath + '.sha256'), ($hash + '  ' + [IO.Path]::GetFileName($OutputPath) + "`n"))
    Write-Output "Release: $OutputPath"
    Write-Output "SHA256: $hash"
} finally {
    # Check the resolved target before recursive removal. The GUID folder is ours alone.
    $resolvedStage = [IO.Path]::GetFullPath($stage)
    $resolvedStageRoot = [IO.Path]::GetFullPath($stageRoot).TrimEnd('\') + '\'
    if ($resolvedStage.StartsWith($resolvedStageRoot, [StringComparison]::OrdinalIgnoreCase) -and
        (Split-Path $resolvedStage -Leaf) -match '^hunter-release-[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $resolvedStage -Recurse -Force
    } else { throw "Refusing to remove an unexpected staging path: $resolvedStage" }
}

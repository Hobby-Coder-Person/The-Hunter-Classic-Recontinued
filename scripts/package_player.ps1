<#
Builds the player download: a folder with "theHunter Offline.exe", its own
private Java runtime, the player guide and the example mods - zipped.

Players need nothing installed but the game and Steam. Nothing personal goes
in: no certificates (each PC makes its own on first run), no profiles, no
captures, no mirrored assets. An explicit allowlist decides what is copied.

    pwsh -File scripts\package_player.ps1 [-Jdk C:\path\to\jdk-21] [-OutputPath file.zip] [-InstallHere]

-InstallHere also puts "theHunter Offline.exe" (with its app\ and runtime\
folders) into the toolkit folder itself, so it uses this folder's existing
data\, certs\ and mods\. A copy unzipped anywhere else starts with its own,
empty data folder.

Needs a JDK 17+ (for jpackage). Runs every Java test suite first and
smoke-tests the packaged .exe before zipping.
#>
param(
    [string]$Jdk,
    [string]$OutputPath,
    [switch]$InstallHere
)
$ErrorActionPreference = 'Stop'
$toolkitRoot = Split-Path $PSScriptRoot -Parent

if (-not $Jdk) {
    if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/jpackage.exe'))) { $Jdk = $env:JAVA_HOME }
    else {
        $found = Get-ChildItem -Directory -ErrorAction SilentlyContinue `
            "$env:ProgramFiles\Java", "$env:ProgramFiles\Eclipse Adoptium", "$env:ProgramFiles\Microsoft" |
            Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin/jpackage.exe') } |
            Sort-Object Name -Descending | Select-Object -First 1
        if ($found) { $Jdk = $found.FullName }
    }
}
if (-not $Jdk -or -not (Test-Path -LiteralPath (Join-Path $Jdk 'bin/jpackage.exe'))) {
    throw 'Pass -Jdk with a JDK 17 or newer (it must contain bin\jpackage.exe).'
}
$bin = Join-Path $Jdk 'bin'
$javac = Join-Path $bin 'javac.exe'; $java = Join-Path $bin 'java.exe'
$jar = Join-Path $bin 'jar.exe'; $jdeps = Join-Path $bin 'jdeps.exe'; $jpackage = Join-Path $bin 'jpackage.exe'

$brand = Get-Content -LiteralPath (Join-Path $toolkitRoot 'java/src/offline/Brand.java') -Raw
if ($brand -notmatch 'VERSION = "(\d{4})\.(\d{2})\.(\d{2})"') { throw 'Cannot read Brand.VERSION.' }
$version = "$($Matches[1]).$($Matches[2]).$($Matches[3])"
# Windows executable versions are numeric components without leading zeros.
$exeVersion = "$([int]$Matches[1]).$([int]$Matches[2]).$([int]$Matches[3])"
if (-not $OutputPath) { $OutputPath = Join-Path $toolkitRoot "dist/theHunter-Offline-$version.zip" }
$OutputPath = [IO.Path]::GetFullPath($OutputPath)
if (Test-Path -LiteralPath $OutputPath) { throw "Output already exists; choose a new -OutputPath: $OutputPath" }

$appName = 'theHunter Offline'
$stageRoot = Join-Path $toolkitRoot 'dist'
$stage = Join-Path $stageRoot ('hunter-player-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage | Out-Null
try {
    # ---------------------------------------------------------- compile + test
    $classes = Join-Path $stage 'classes'; $testClasses = Join-Path $stage 'test-classes'
    New-Item -ItemType Directory -Path $classes, $testClasses | Out-Null
    $sources = @(Get-ChildItem -LiteralPath (Join-Path $toolkitRoot 'java/src/offline') -Filter '*.java' -File | ForEach-Object FullName)
    & $javac -encoding UTF-8 --release 8 -Xlint:-options -d $classes @sources
    if ($LASTEXITCODE -ne 0) { throw 'Compilation failed.' }
    $tests = @(Get-ChildItem -LiteralPath (Join-Path $toolkitRoot 'java/test/offline') -Filter '*.java' -File | ForEach-Object FullName)
    & $javac -encoding UTF-8 --release 8 -Xlint:-options -cp $classes -d $testClasses @tests
    if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed.' }
    Push-Location $toolkitRoot
    try {
        foreach ($suite in 'RegressionTests', 'PreservationTests', 'CaptureTests', 'SessionTests', 'PlayerTests') {
            & $java -cp "$classes;$testClasses" "offline.$suite"
            if ($LASTEXITCODE -ne 0) { throw "$suite failed." }
        }
    } finally { Pop-Location }

    # -------------------------------------------------------------- jar + icon
    $jarDir = Join-Path $stage 'input'
    New-Item -ItemType Directory -Path $jarDir | Out-Null
    $mainJar = 'thehunter-offline.jar'
    & $jar --create --file (Join-Path $jarDir $mainJar) --main-class offline.App -C $classes .
    if ($LASTEXITCODE -ne 0) { throw 'jar failed.' }
    $icon = Join-Path $stage 'icon.ico'
    & $java -cp $classes offline.Brand --write-ico $icon
    if ($LASTEXITCODE -ne 0) { throw 'Icon generation failed.' }

    # Only the modules the code uses, plus EC for the old browser's ECDHE
    # ciphers and the accessibility bridge for screen readers.
    $deps = (& $jdeps --print-module-deps --ignore-missing-deps (Join-Path $jarDir $mainJar) | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or -not $deps) { throw 'jdeps failed.' }
    $modules = (($deps -split ',') + @('jdk.crypto.ec', 'jdk.accessibility', 'jdk.httpserver') |
        Where-Object { $_ } | Sort-Object -Unique) -join ','
    Write-Output "Runtime modules: $modules"

    # ------------------------------------------------------------ app image
    $images = Join-Path $stage 'image'
    & $jpackage --type app-image --name $appName --app-version $exeVersion `
        --vendor 'theHunter Offline Preservation' `
        --description 'Play theHunter Classic without the online servers' `
        --icon $icon --input $jarDir --main-jar $mainJar --main-class offline.App `
        --add-modules $modules `
        --jlink-options '--strip-debug --no-man-pages --no-header-files --compress=zip-6' `
        --java-options '-Dfile.encoding=UTF-8' `
        --dest $images
    if ($LASTEXITCODE -ne 0) { throw 'jpackage failed.' }
    $app = Join-Path $images $appName
    $exe = Join-Path $app "$appName.exe"
    if (-not (Test-Path -LiteralPath $exe)) { throw "jpackage produced no $exe" }

    # ------------------------------------------------- player files (allowlist)
    Copy-Item -LiteralPath (Join-Path $toolkitRoot 'START HERE.txt') -Destination $app
    $docs = Join-Path $app 'docs'
    New-Item -ItemType Directory -Path $docs | Out-Null
    Copy-Item -LiteralPath (Join-Path $toolkitRoot 'README.md') -Destination $docs
    foreach ($doc in 'PROTOCOL.md', 'DEVELOPMENT.md', 'TRAINER.md') {
        Copy-Item -LiteralPath (Join-Path $toolkitRoot "docs/$doc") -Destination $docs
    }
    $mods = Join-Path $app 'mods'
    New-Item -ItemType Directory -Path $mods | Out-Null
    Copy-Item -LiteralPath (Join-Path $toolkitRoot 'mods/README.md'), (Join-Path $toolkitRoot 'mods/mod.schema.json') -Destination $mods
    foreach ($example in 'example-spawn-rates', 'example-custom-weapon', 'trainer-animal-spawning', 'trainer-ballistics', 'trainer-no-noise') {
        $target = Join-Path $mods $example
        New-Item -ItemType Directory -Path $target | Out-Null
        Copy-Item -LiteralPath (Join-Path $toolkitRoot "mods/$example/mod.json") -Destination $target
        # Ship every example switched off, using the app's own minimal edit.
        & $java -cp $classes offline.App --set-mod-enabled (Join-Path $target 'mod.json') false
        if ($LASTEXITCODE -ne 0) { throw "Could not disable example mod $example." }
    }
    # Hunting assist helper: rebuilt from source when gcc is available, so the
    # shipped exe always matches hunter_assist.c; otherwise the checked-in build.
    $assistSrc = Join-Path $toolkitRoot 'assist'
    if (Get-Command gcc -ErrorAction SilentlyContinue) {
        & cmd.exe /d /c (Join-Path $assistSrc 'build.cmd') | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Building hunter-assist.exe failed.' }
    }
    $assistExe = Join-Path $assistSrc 'hunter-assist.exe'
    if (-not (Test-Path -LiteralPath $assistExe)) { throw "Missing $assistExe - run assist\build.cmd." }
    New-Item -ItemType Directory -Path (Join-Path $app 'assist') | Out-Null
    Copy-Item -LiteralPath $assistExe -Destination (Join-Path $app 'assist')

    # In-game trainer menu package, without anything a run of it generates.
    $trainerSrc = Join-Path $toolkitRoot 'trainer/py/trainer'
    Get-ChildItem -LiteralPath $trainerSrc -Recurse -File |
        Where-Object { $_.FullName -notmatch '[\\/](gui_capture|__pycache__)[\\/]' -and
                       $_.Name -notin @('trainer.log', 'config.json') -and $_.Extension -notin @('.pyc', '.pyo') } |
        ForEach-Object {
            $relative = $_.FullName.Substring($toolkitRoot.Length + 1)
            $target = Join-Path $app $relative
            New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
            Copy-Item -LiteralPath $_.FullName -Destination $target
        }

    $scripts = Join-Path $app 'scripts'
    New-Item -ItemType Directory -Path $scripts | Out-Null
    foreach ($script in 'hosts_on.cmd', 'hosts_off.cmd', 'install_cert.cmd') {
        Copy-Item -LiteralPath (Join-Path $toolkitRoot "scripts/$script") -Destination $scripts
    }

    # ---------------------------------------------------------- smoke test
    # The packaged runtime must be able to mint certificates and serve TLS.
    # Run it, check, then remove what it made: a release must never carry a CA.
    $p = Start-Process -FilePath $exe -ArgumentList '--make-certs' -WorkingDirectory $stage -Wait -PassThru -WindowStyle Hidden
    $certs = Join-Path $app 'certs'
    if ($p.ExitCode -ne 0 -or -not (Test-Path -LiteralPath (Join-Path $certs 'server.p12')) -or -not (Test-Path -LiteralPath (Join-Path $certs 'ca.crt'))) {
        throw "Packaged app could not create certificates (exit $($p.ExitCode))."
    }
    Remove-Item -LiteralPath $certs -Recurse -Force
    foreach ($private in 'certs', 'data', 'logs') {
        if (Test-Path -LiteralPath (Join-Path $app $private)) { throw "Release image contains a private folder: $private" }
    }
    Write-Output 'Smoke test: packaged runtime created and verified certificates; removed them again.'

    # -------------------------------------------------------------------- zip
    New-Item -ItemType Directory -Force -Path (Split-Path $OutputPath -Parent) | Out-Null
    $archive = Join-Path $stage 'player.zip'
    Compress-Archive -LiteralPath $app -DestinationPath $archive
    Move-Item -LiteralPath $archive -Destination $OutputPath
    $hash = (Get-FileHash -LiteralPath $OutputPath -Algorithm SHA256).Hash
    [IO.File]::WriteAllText(($OutputPath + '.sha256'), ($hash + '  ' + [IO.Path]::GetFileName($OutputPath) + "`n"))
    $size = [Math]::Round((Get-Item -LiteralPath $OutputPath).Length / 1MB, 1)
    Write-Output "Player package: $OutputPath ($size MB)"
    Write-Output "SHA256: $hash"

    if ($InstallHere) {
        # Replace only what a previous -InstallHere put here: the exe and the
        # two folders jpackage owns. Player files (data, certs, mods) are untouched.
        # The assist helper and trainer files come from this folder already.
        foreach ($folder in 'app', 'runtime') {
            $old = Join-Path $toolkitRoot $folder
            if (Test-Path -LiteralPath $old) {
                $marker = if ($folder -eq 'app') { Join-Path $old $mainJar } else { Join-Path $old 'release' }
                if (-not (Test-Path -LiteralPath $marker)) { throw "Refusing to replace $old - it is not a previous install." }
                Remove-Item -LiteralPath $old -Recurse -Force
            }
            Copy-Item -LiteralPath (Join-Path $app $folder) -Destination $toolkitRoot -Recurse
        }
        Copy-Item -LiteralPath $exe -Destination $toolkitRoot -Force
        Write-Output "Installed here: $(Join-Path $toolkitRoot "$appName.exe") (uses this folder's data, certs and mods)"
    }
} finally {
    # Check the resolved target before recursive removal. The GUID folder is ours alone.
    $resolvedStage = [IO.Path]::GetFullPath($stage)
    $resolvedStageRoot = [IO.Path]::GetFullPath($stageRoot).TrimEnd('\') + '\'
    if ($resolvedStage.StartsWith($resolvedStageRoot, [StringComparison]::OrdinalIgnoreCase) -and
        (Split-Path $resolvedStage -Leaf) -match '^hunter-player-[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $resolvedStage -Recurse -Force
    } else { throw "Refusing to remove an unexpected staging path: $resolvedStage" }
}

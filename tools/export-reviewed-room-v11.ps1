# Preparation only: review this script before separately approving its KSP execution.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
if (!$IsWindows -or $PSVersionTable.PSVersion.Major -lt 7) { throw 'V11_EXPORT_PWSH7_REQUIRED' }
$repo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$commit = 'f73d357050477527386a1d1816a9eb9116d7295f'
$utf8 = [Text.UTF8Encoding]::new($false, $true)
function Git-Read {
    $value = & git -C $repo @args
    if ($LASTEXITCODE) { throw 'V11_EXPORT_GIT_FAILED' }
    $value
}
$null = Git-Read cat-file -e "$commit^{commit}"
$java = 'C:\Program Files\Android\Android Studio\jbr'
$sdk = 'C:\Users\SANTOSH\AppData\Local\Android\Sdk'
$gradleHome = 'C:\Users\SANTOSH\.gradle'
$gradle = Join-Path $gradleHome 'wrapper/dists/gradle-8.11.1-bin/bpt9gzteqjrbo1mjrsomdt32c/gradle-8.11.1/bin/gradle.bat'
foreach ($p in @("$java/bin/java.exe", "$sdk/platforms/android-35/android.jar", $gradle)) {
    if (!(Test-Path -LiteralPath $p -PathType Leaf)) { throw 'V11_EXPORT_OFFLINE_TOOL_MISSING' }
}
$parent = Join-Path $repo 'app/build'
if (!(Test-Path -LiteralPath $parent -PathType Container) -or
    (Get-Item -LiteralPath $parent).Attributes.HasFlag([IO.FileAttributes]::ReparsePoint)) {
    throw 'V11_EXPORT_ROOT_REJECTED'
}
$case = Join-Path $parent ("v11-schema-export-" + [guid]::NewGuid())
if (Test-Path -LiteralPath $case) { throw 'V11_EXPORT_CASE_EXISTS' }
$null = New-Item -ItemType Directory -Path $case
$archive = Join-Path $case 'pinned.zip'
# Archive pinned blob bytes, not this Windows checkout's CRLF conversion.
$null = Git-Read -c core.autocrlf=false -c core.eol=lf archive --format=zip "--output=$archive" $commit -- app/src/main app/build.gradle.kts gradle gradlew.bat settings.gradle.kts build.gradle.kts gradle.properties
$checkout = Join-Path $case 'checkout'
Expand-Archive -LiteralPath $archive -DestinationPath $checkout

# Verify every copied application source byte against the immutable Git blob.
$sources = @(Git-Read ls-tree -r --name-only $commit -- app/src/main)
foreach ($source in $sources) {
    $copy = Join-Path $checkout $source
    if (!(Test-Path -LiteralPath $copy -PathType Leaf) -or
        (Git-Read hash-object --no-filters -- $copy) -cne (Git-Read rev-parse "${commit}:$source")) {
        throw 'V11_EXPORT_SOURCE_BLOB_MISMATCH'
    }
}
$buildFile = Join-Path $checkout 'app/build.gradle.kts'
$text = $utf8.GetString([IO.File]::ReadAllBytes($buildFile))
if ($text -match 'room.schemaLocation') { throw 'V11_EXPORT_UNEXPECTED_CONFIG' }
$text += "`nksp { arg(`"room.schemaLocation`", layout.projectDirectory.dir(`"v11-room-export`").asFile.absolutePath) }`n"
[IO.File]::WriteAllText($buildFile, $text, $utf8)
$guard = Join-Path $case 'schema-only.gradle'
[IO.File]::WriteAllText($guard, @'
gradle.taskGraph.whenReady { graph ->
    def allowed = [
        'checkKotlinGradlePluginConfigurationErrors', 'preBuild', 'preDebugBuild',
        'generateDebugBuildConfig', 'generateDebugResValues', 'checkDebugAarMetadata',
        'mapDebugSourceSetPaths', 'generateDebugResources', 'packageDebugResources',
        'mergeDebugResources', 'createDebugCompatibleScreenManifests',
        'extractDeepLinksDebug', 'parseDebugLocalResources', 'processDebugMainManifest',
        'processDebugManifest', 'processDebugManifestForPackage', 'processDebugResources',
        'kspDebugKotlin'
    ] as Set
    if (!gradle.startParameter.offline || graph.allTasks.any {
        it.project.path != ':app' || !allowed.contains(it.name)
    }) { throw new GradleException('V11_EXPORT_TASK_GRAPH_REJECTED') }
}
'@, $utf8)
$oldJava = $env:JAVA_HOME
$oldSdk = $env:ANDROID_HOME
$oldGradle = $env:GRADLE_USER_HOME
try {
    $env:JAVA_HOME = $java
    $env:ANDROID_HOME = $sdk
    $env:GRADLE_USER_HOME = $gradleHome
    $output = & $gradle -p $checkout :app:kspDebugKotlin --offline '-Dorg.gradle.java.installations.auto-download=false' '-Porg.gradle.java.installations.auto-download=false' --init-script $guard 2>&1
    $exitCode = $LASTEXITCODE
    # Never print raw Gradle output. Keep failure reporting to fixed categories.
    if ($exitCode) {
        $category = if (($output -join "`n") -match 'V11_EXPORT_TASK_GRAPH_REJECTED') { 'TASK_GRAPH' } else { 'GRADLE_FAILED' }
        throw "V11_EXPORT_$category"
    }
} finally {
    $env:JAVA_HOME = $oldJava
    $env:ANDROID_HOME = $oldSdk
    $env:GRADLE_USER_HOME = $oldGradle
}
$schema = Join-Path $checkout 'app/v11-room-export/com.agrios.app.core.database.AppDatabase/11.json'
if (!(Test-Path -LiteralPath $schema -PathType Leaf)) { throw 'V11_EXPORT_SCHEMA_MISSING' }
$artifact = $utf8.GetString([IO.File]::ReadAllBytes($schema)) | ConvertFrom-Json
if ($artifact.formatVersion -ne 1 -or $artifact.database.version -ne 11 -or
    $artifact.database.entities.Count -ne 15) { throw 'V11_EXPORT_SCHEMA_SHAPE' }
"source_commit=$commit"
"verified_source_blobs=$($sources.Count)"
"schema_sha256=$((Get-FileHash -LiteralPath $schema -Algorithm SHA256).Hash)"
"version=11 entity_tables=15"
"schema=$schema"
"export_configuration=$buildFile"
"task_guard=$guard"
'No database, migration, APK or device operation was run. Export directory retained for review.'

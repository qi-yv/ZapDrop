param(
    [string]$Jdk = $env:JAVA_HOME,
    [string]$AndroidSdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Android\Sdk' } else { '' }),
    [string]$BuildToolsVersion = '36.1.0',
    [string]$PlatformVersion = 'android-36.1'
)

$ErrorActionPreference = 'Continue'

$scriptPath = $MyInvocation.MyCommand.Path
if ([string]::IsNullOrWhiteSpace($scriptPath)) {
    Write-Error '无法确定脚本路径。'
    exit 1
}
$app = [System.IO.Path]::GetFullPath((Split-Path -Parent $scriptPath))
$manifestPath = Join-Path $app 'AndroidManifest.xml'
if ([string]::IsNullOrWhiteSpace($app) -or -not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    Write-Error '脚本所在目录无效：未找到 AndroidManifest.xml。'
    exit 1
}
$appPrefix = $app.TrimEnd([System.IO.Path]::DirectorySeparatorChar) + [System.IO.Path]::DirectorySeparatorChar

$src = [System.IO.Path]::GetFullPath((Join-Path $app 'src'))
$cls = [System.IO.Path]::GetFullPath((Join-Path $app 'cls'))
$dex = [System.IO.Path]::GetFullPath((Join-Path $app 'dex'))
$libs = [System.IO.Path]::GetFullPath((Join-Path $app 'libs'))
$resDir = [System.IO.Path]::GetFullPath((Join-Path $app 'res'))
$assetsDir = [System.IO.Path]::GetFullPath((Join-Path $app 'assets'))
$genDir = [System.IO.Path]::GetFullPath((Join-Path $app 'gen'))

foreach ($item in @(
    @{ Path = $src; Leaf = 'src' },
    @{ Path = $libs; Leaf = 'libs' },
    @{ Path = $resDir; Leaf = 'res' },
    @{ Path = $assetsDir; Leaf = 'assets' }
)) {
    $full = $item.Path
    $expected = [System.IO.Path]::GetFullPath((Join-Path $app $item.Leaf))
    if ([string]::IsNullOrWhiteSpace($full) -or $full -ne $expected -or -not $full.StartsWith($appPrefix, [System.StringComparison]::OrdinalIgnoreCase) -or -not (Test-Path -LiteralPath $full -PathType Container)) {
        Write-Error "工程目录校验失败：$($item.Leaf)"
        exit 1
    }
}
foreach ($item in @(
    @{ Path = $cls; Leaf = 'cls' },
    @{ Path = $dex; Leaf = 'dex' }
)) {
    $full = $item.Path
    $expected = [System.IO.Path]::GetFullPath((Join-Path $app $item.Leaf))
    if ([string]::IsNullOrWhiteSpace($full) -or $full -ne $expected -or -not $full.StartsWith($appPrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
        Write-Error "构建目录校验失败：$($item.Leaf)"
        exit 1
    }
}

if (-not $Jdk -or -not (Test-Path -LiteralPath (Join-Path $Jdk 'bin\javac.exe') -PathType Leaf)) {
    Write-Error '未找到 JDK 17：请设置 JAVA_HOME，或通过 -Jdk 指定 JDK 目录。'
    exit 1
}
if (-not $AndroidSdk) {
    Write-Error '未找到 Android SDK：请设置 ANDROID_HOME / ANDROID_SDK_ROOT，或通过 -AndroidSdk 指定 SDK 目录。'
    exit 1
}
$bt = Join-Path $AndroidSdk "build-tools\$BuildToolsVersion"
$aj = Join-Path $AndroidSdk "platforms\$PlatformVersion\android.jar"
if (-not (Test-Path -LiteralPath (Join-Path $bt 'aapt2.exe') -PathType Leaf) -or -not (Test-Path -LiteralPath $aj -PathType Leaf)) {
    Write-Error "未找到 Android SDK 工具：请检查 ANDROID_HOME，或通过 -AndroidSdk / -BuildToolsVersion / -PlatformVersion 指定。"
    exit 1
}

$manifestText = [System.IO.File]::ReadAllText($manifestPath, [System.Text.Encoding]::UTF8)
$vcMatch = [regex]::Match($manifestText, 'android:versionCode="(\d+)"')
$vnMatch = [regex]::Match($manifestText, 'android:versionName="([^"]+)"')
if (-not $vcMatch.Success -or -not $vnMatch.Success) {
    Write-Error '无法从 AndroidManifest.xml 读取 versionCode / versionName。'
    exit 1
}
$versionCode = $vcMatch.Groups[1].Value
$versionName = $vnMatch.Groups[1].Value

# 清空并重建构建中间目录（均已校验位于工程目录内）
foreach ($dir in @($cls, $dex)) {
    $leaf = Split-Path -Leaf $dir
    $expected = [System.IO.Path]::GetFullPath((Join-Path $app $leaf))
    if ($dir -ne $expected -or -not $dir.StartsWith($appPrefix, [System.StringComparison]::OrdinalIgnoreCase) -or $leaf -notin @('cls', 'dex')) {
        Write-Error "构建目录校验失败：$dir"
        exit 1
    }
    if (Test-Path -LiteralPath $dir -PathType Container) {
        Remove-Item -LiteralPath $dir -Recurse -Force
    }
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
}
if (-not (Test-Path -LiteralPath $genDir -PathType Container)) {
    New-Item -ItemType Directory -Force -Path $genDir | Out-Null
}

$files = Get-ChildItem -LiteralPath $src -Recurse -Filter *.java -File | ForEach-Object { $_.FullName }
& (Join-Path $Jdk 'bin\javac.exe') -source 8 -target 8 -bootclasspath $aj -classpath "$libs\api-classes.jar;$libs\provider-classes.jar;$libs\aidl-classes.jar" -encoding UTF-8 -d $cls @files 2>&1 | Select-Object -First 30
if ($LASTEXITCODE -ne 0) { Write-Error 'javac failed'; exit 1 }
'javac OK'

# 类文件打成 jar 再喂给 d8（类多了逐个列路径会撞 cmd 8191 字符上限）
$clsJar = [System.IO.Path]::GetFullPath((Join-Path $app 'cls.jar'))
if ($clsJar -ne [System.IO.Path]::GetFullPath((Join-Path $app 'cls.jar')) -or -not $clsJar.StartsWith($appPrefix, [System.StringComparison]::OrdinalIgnoreCase)) { Write-Error 'cls.jar 路径无效'; exit 1 }
if (Test-Path -LiteralPath $clsJar -PathType Leaf) { Remove-Item -LiteralPath $clsJar -Force }
& (Join-Path $Jdk 'bin\jar.exe') --create --file $clsJar -C $cls . 2>&1 | Select-Object -First 5
$d8 = Join-Path $bt 'd8.bat'
$d8cmd = "`"$d8`" --lib `"$aj`" --min-api 30 --output `"$dex`" `"$clsJar`" `"$libs\api-classes.jar`" `"$libs\provider-classes.jar`" `"$libs\aidl-classes.jar`""
cmd /c $d8cmd 2>&1 | Select-String -Pattern 'error|Error' | Select-Object -First 10
$classesDex = Join-Path $dex 'classes.dex'
if (-not (Test-Path -LiteralPath $classesDex -PathType Leaf)) { Write-Error 'd8 failed'; exit 1 }
"d8 OK: $((Get-Item -LiteralPath $classesDex).Length) bytes"

$resZip = [System.IO.Path]::GetFullPath((Join-Path $app 'res.zip'))
& (Join-Path $bt 'aapt2.exe') compile --dir $resDir -o $resZip 2>&1 | Select-Object -First 15
if ($LASTEXITCODE -ne 0) { Write-Error 'aapt2 compile failed'; exit 1 }

$baseApk = [System.IO.Path]::GetFullPath((Join-Path $app 'base.apk'))
& (Join-Path $bt 'aapt2.exe') link --manifest $manifestPath -I $aj --min-sdk-version 30 --target-sdk-version 33 --version-code $versionCode --version-name $versionName -A $assetsDir -R $resZip --auto-add-overlay -o $baseApk --java $genDir 2>&1 | Select-Object -First 15
if ($LASTEXITCODE -ne 0) { Write-Error 'aapt2 link failed'; exit 1 }
'aapt2 OK'

$unsignedApk = [System.IO.Path]::GetFullPath((Join-Path $app 'unsigned.apk'))
$alignedApk = [System.IO.Path]::GetFullPath((Join-Path $app 'aligned.apk'))
$outApk = [System.IO.Path]::GetFullPath((Join-Path $app 'actctl-installer.apk'))
Copy-Item -LiteralPath $baseApk -Destination $unsignedApk -Force
& (Join-Path $Jdk 'bin\jar.exe') --update --file $unsignedApk -C $dex classes.dex 2>&1 | Select-Object -First 5
& (Join-Path $bt 'zipalign.exe') -f 4 $unsignedApk $alignedApk 2>&1 | Select-Object -First 5

$keystore = [System.IO.Path]::GetFullPath((Join-Path $app 'dbg.keystore'))
if (-not (Test-Path -LiteralPath $keystore -PathType Leaf)) {
    & (Join-Path $Jdk 'bin\keytool.exe') -genkeypair -keystore $keystore -alias dbg -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname 'CN=ZapDrop Dev,O=ZapDrop,C=CN' 2>&1 | Select-Object -Last 2
}
& (Join-Path $bt 'apksigner.bat') sign --ks $keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias dbg --out $outApk $alignedApk 2>&1 | Select-Object -Last 3
if ($LASTEXITCODE -ne 0) { Write-Error 'apksigner sign failed'; exit 1 }
& (Join-Path $bt 'apksigner.bat') verify $outApk 2>&1 | Select-Object -First 3
if ($LASTEXITCODE -ne 0) { Write-Error 'apksigner verify failed'; exit 1 }
if (Test-Path -LiteralPath $outApk -PathType Leaf) { "APK OK: v$versionName ($versionCode), $((Get-Item -LiteralPath $outApk).Length) bytes" }

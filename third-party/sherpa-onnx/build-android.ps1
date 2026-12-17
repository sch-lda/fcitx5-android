[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $OutputDir,
    [string] $AndroidSdk = $env:ANDROID_HOME,
    [string] $QnnSdkRoot = $env:QNN_SDK_ROOT,
    [string] $WorkDir = "$PSScriptRoot/../../build/offline-voice",
    [int] $Jobs = 8
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$revision = '5d2bd37de78b223a2e8e00e25483d12c5b164299'
$ortVersion = '1.31.0'
$ortDigest = 'be178835b05a8e9439e8fa1729072e4f0437166fdaf3390ea76156ff1df6f56c'
$versions = 68, 69, 73, 75, 79, 81
$cmake = Join-Path $AndroidSdk 'cmake/4.1.2/bin/cmake.exe'
$ninja = Join-Path $AndroidSdk 'cmake/4.1.2/bin/ninja.exe'
$toolchain = Join-Path $AndroidSdk 'ndk/29.0.14206865/build/cmake/android.toolchain.cmake'
foreach ($file in $cmake, $ninja, $toolchain) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing $file" }
}

$work = (New-Item -ItemType Directory -Force -Path $WorkDir).FullName
$output = (New-Item -ItemType Directory -Force -Path $OutputDir).FullName
$nativeDir = New-Item -ItemType Directory -Force -Path "$output/arm64-v8a"
$source = "$work/sherpa-onnx"
if (!(Test-Path -LiteralPath "$source/.git")) {
    git init $source
    git -C $source remote add origin https://github.com/k2-fsa/sherpa-onnx.git
    git -C $source fetch --depth 1 origin $revision
    git -C $source checkout --detach FETCH_HEAD
} elseif ((git -C $source rev-parse HEAD) -ne $revision) {
    throw "Unexpected sherpa-onnx revision in $source"
}

foreach ($patch in 'lyraime-qnn.patch', 'jni-qnn-errors.patch') {
    $file = "$PSScriptRoot/$patch"
    $PSNativeCommandUseErrorActionPreference = $false
    git -C $source apply --reverse --check $file 2>$null
    $alreadyApplied = $LASTEXITCODE -eq 0
    $PSNativeCommandUseErrorActionPreference = $true
    if (!$alreadyApplied) { git -C $source apply $file }
}

$archive = "$work/onnxruntime-android-$ortVersion.zip"
if (!(Test-Path -LiteralPath $archive)) {
    curl.exe -fSL --retry 2 -o "$archive.part" "https://github.com/csukuangfj/onnxruntime-libs/releases/download/v$ortVersion/onnxruntime-android-$ortVersion.zip"
    Move-Item -LiteralPath "$archive.part" -Destination $archive
}
if ((Get-FileHash -LiteralPath $archive).Hash -ne $ortDigest) { throw "Unexpected SHA-256 for $archive" }
$ort = (New-Item -ItemType Directory -Force -Path "$work/ort").FullName
tar.exe -xf $archive -C $ort headers jni/arm64-v8a
$env:SHERPA_ONNXRUNTIME_LIB_DIR = "$ort/jni/arm64-v8a"
$env:SHERPA_ONNXRUNTIME_INCLUDE_DIR = "$ort/headers"

$qnn = 'OFF'
$qnnFiles = @()
if ($QnnSdkRoot) {
    $env:QNN_SDK_ROOT = (Resolve-Path -LiteralPath $QnnSdkRoot).Path
    $qnn = 'ON'
    $qnnFiles += 'lib/aarch64-android/libQnnHtp.so', 'lib/aarch64-android/libQnnHtpPrepare.so', 'lib/aarch64-android/libQnnSystem.so'
    foreach ($version in $versions) {
        $qnnFiles += "lib/aarch64-android/libQnnHtpV${version}Stub.so", "lib/hexagon-v$version/unsigned/libQnnHtpV${version}Skel.so"
    }
    foreach ($file in $qnnFiles) {
        if (!(Test-Path -LiteralPath "$env:QNN_SDK_ROOT/$file" -PathType Leaf)) { throw "Missing QAIRT file: $file" }
    }
}

$build = "$work/build-sherpa"
$options = @(
    "-DCMAKE_MAKE_PROGRAM=$ninja", "-DCMAKE_TOOLCHAIN_FILE=$toolchain",
    '-DANDROID_ABI=arm64-v8a', '-DANDROID_PLATFORM=android-27',
    '-DCMAKE_BUILD_TYPE=Release', '-DCMAKE_POLICY_VERSION_MINIMUM=3.5',
    '-DBUILD_SHARED_LIBS=ON', "-DSHERPA_ONNX_ENABLE_QNN=$qnn",
    '-DSHERPA_ONNX_ENABLE_JNI=ON', '-DSHERPA_ONNX_LINK_LIBSTDCPP_STATICALLY=ON',
    '-DSHERPA_ONNX_ENABLE_PYTHON=OFF', '-DSHERPA_ONNX_ENABLE_TESTS=OFF',
    '-DSHERPA_ONNX_ENABLE_CHECK=OFF', '-DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF',
    '-DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF', '-DSHERPA_ONNX_ENABLE_BINARY=OFF',
    '-DSHERPA_ONNX_ENABLE_TTS=OFF', '-DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF',
    '-DSHERPA_ONNX_ENABLE_C_API=OFF'
)
& $cmake -S $source -B $build -G Ninja @options
& $cmake --build $build --target sherpa-onnx-jni --parallel $Jobs

# Output directory is dedicated to this runtime. Avoid retaining stale QNN libraries in a CPU build.
Get-ChildItem -LiteralPath $nativeDir.FullName -Filter 'libQnn*.so' | Remove-Item
Copy-Item "$build/lib/libsherpa-onnx-jni.so", "$env:SHERPA_ONNXRUNTIME_LIB_DIR/libonnxruntime.so" $nativeDir.FullName
foreach ($file in $qnnFiles) { Copy-Item -LiteralPath "$env:QNN_SDK_ROOT/$file" -Destination $nativeDir.FullName }

# Run the release build with the matching GStreamer runtime on PATH.
$ErrorActionPreference = 'Stop'
$roots = @(
    $env:GSTREAMER_ROOT_MSVC_X86_64
    (Join-Path $PSScriptRoot '.local\gstreamer')
    (Join-Path $env:LOCALAPPDATA 'Programs\gstreamer\1.0\msvc_x86_64')
    (Join-Path $env:ProgramFiles 'gstreamer\1.0\msvc_x86_64')
    'C:\gstreamer\1.0\msvc_x86_64'
)
$gst = $roots | Where-Object {
    $_ -and (Test-Path -LiteralPath (Join-Path $_ 'bin\gstreamer-1.0-0.dll'))
} | Select-Object -First 1
if ($gst) {
    $env:Path = "$(Join-Path $gst 'bin');$env:Path"
}
$viewer = Join-Path $PSScriptRoot 'nvr-viewer.exe'
if (!(Test-Path -LiteralPath $viewer)) {
    $viewer = Join-Path $PSScriptRoot 'target\release\nvr-viewer.exe'
}
if (!(Test-Path -LiteralPath $viewer)) {
    throw 'Extract the Windows release archive or run cargo build --release --locked first.'
}
& $viewer @args
exit $LASTEXITCODE

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$localProps = Join-Path $repoRoot "android\local.properties"
$targetFile = Join-Path (Split-Path -Parent $PSScriptRoot) "utils\secrets.js"

if (-not (Test-Path $localProps)) {
    Write-Error "android/local.properties 파일을 찾을 수 없습니다. 수동으로 utils/secrets.js를 작성해주세요."
    exit 1
}

$pskHex = $null
foreach ($line in Get-Content $localProps) {
    if ($line -match '^\s*carnokey\.pskHex\s*=\s*([0-9a-fA-F]{64})\s*$') {
        $pskHex = $Matches[1].ToLower()
        break
    }
}

if (-not $pskHex) {
    Write-Error "android/local.properties에서 64자리 carnokey.pskHex 항목을 찾지 못했습니다."
    exit 1
}

$content = @"
// 자동 생성됨 (Git 추적 제외 - 절대 커밋 금지)
export const CARNOKEY_PSK_HEX = '$pskHex'
"@

[System.IO.File]::WriteAllText($targetFile, $content, (New-Object System.Text.UTF8Encoding($false)))
Write-Host "성공: utils/secrets.js에 32바이트 PSK 동기화를 완료했습니다. (키 값 비노출)"

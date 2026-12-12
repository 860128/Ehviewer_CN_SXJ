[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$AppDir = $PSScriptRoot
$BaseDir = Split-Path -Parent $PSScriptRoot
$VenvPy = Join-Path $AppDir ".venv\Scripts\python.exe"

Write-Host "=================================================="
Write-Host "  EhViewer WiFi 漫画翻译服务 (本地 Qwen4-35B 驱动)"
Write-Host "=================================================="
Write-Host ""

if (-not (Test-Path -LiteralPath $VenvPy)) {
    Write-Host "[错误] 未找到 Python 虚拟环境：$VenvPy"
    exit 1
}

$qwenReady = $false
try {
    $resp = Invoke-WebRequest -Uri "http://127.0.0.1:8080/health" -UseBasicParsing -TimeoutSec 2
    if ($resp.StatusCode -eq 200) { $qwenReady = $true }
} catch {}

if ($qwenReady) {
    Write-Host "[1/2] 检测到 Qwen4-35B 模型服务 (8080 端口) 已就绪。"
} else {
    Write-Host "[提示] 未检测到 Qwen4 模型服务 (8080 端口)，正在先帮你启动 Qwen4 服务..."
    $chatBat = Join-Path $BaseDir "启动聊天界面.bat"
    if (Test-Path -LiteralPath $chatBat) {
        & cmd.exe /c "`"$chatBat`""
    } else {
        Write-Host "[警告] 请先启动 E:\Qwen4-Local\启动聊天界面.bat 后再使用翻译！"
    }
}

Write-Host ""
Write-Host "[2/2] 本机可用的 WiFi 地址（在手机 EhViewer 中填入下面 WLAN 地址）："
Get-NetIPAddress -AddressFamily IPv4 |
    Where-Object { $_.IPAddress -match '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)' } |
    ForEach-Object {
        Write-Host ("  -> http://" + $_.IPAddress + ":8085  (" + $_.InterfaceAlias + ")")
    }
Write-Host ""
Write-Host "[提示] 保持此窗口开启即可随时供手机翻译；关闭此窗口即停止服务。"
Write-Host "[提示] 如果手机连不上，请检查 Windows 防火墙是否放行了 8085 端口或设为专用网络。"
Write-Host ""

Set-Location -LiteralPath $AppDir
& $VenvPy -m uvicorn server:app --host 0.0.0.0 --port 8085
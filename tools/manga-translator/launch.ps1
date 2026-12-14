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

function Test-HttpOk([string]$Url) {
    try {
        $r = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 2
        return ($r.StatusCode -eq 200)
    } catch {
        return $false
    }
}

function Test-PortBindable([int]$Port, [switch]$AnyAddress) {
    $listener = $null
    try {
        $addr = if ($AnyAddress) { [System.Net.IPAddress]::Any } else { [System.Net.IPAddress]::Loopback }
        $listener = [System.Net.Sockets.TcpListener]::new($addr, $Port)
        $listener.Server.ExclusiveAddressUse = $true
        $listener.Start()
        return $true
    } catch {
        return $false
    } finally {
        if ($listener -ne $null) {
            try { $listener.Stop() } catch {}
        }
    }
}

$llamaPort = $null
foreach ($cand in @(8080, 18080, 18081, 28080)) {
    if (Test-HttpOk "http://127.0.0.1:$cand/health") {
        $llamaPort = $cand
        Write-Host "[1/2] 检测到 Qwen4-35B 模型服务 ($llamaPort 端口) 已就绪。"
        break
    }
}

if ($null -eq $llamaPort) {
    foreach ($cand in @(8080, 18080, 18081, 28080)) {
        if (Test-PortBindable $cand) {
            $llamaPort = $cand
            break
        }
    }

    $binDir = Join-Path $BaseDir "bin"
    $llamaExe = Join-Path $binDir "llama-server.exe"
    $modelFile = Join-Path $BaseDir "models\Qwen4-35B-A3B-Uncensored-AD-IQ3_S-00001-of-00002.gguf"
    $loraFile = Join-Path $BaseDir "models\Qwen4-35B-A3B-Uncensored-Repair-LoRA.gguf"

    if ((Test-Path -LiteralPath $llamaExe) -and (Test-Path -LiteralPath $modelFile) -and ($null -ne $llamaPort)) {
        if ($llamaPort -ne 8080) {
            Write-Host "[提示] 8080 端口被 Windows 系统临时保留，自动改用 $llamaPort 端口启动 Qwen4。"
        } else {
            Write-Host "[1/2] 正在启动本地 Qwen4-35B 模型服务 (8080 端口，首次加载约 12 秒)..."
        }
        $stdoutLog = Join-Path $AppDir "llama_stdout.log"
        $stderrLog = Join-Path $AppDir "llama_stderr.log"
        $llamaArgs = @(
            "-m", $modelFile,
            "--host", "127.0.0.1",
            "--port", "$llamaPort",
            "-np", "1",
            "-c", "16384",
            "-fa", "on",
            "-ctk", "q8_0",
            "-ctv", "q8_0",
            "-fit", "on",
            "--spec-type", "draft-mtp"
        )
        if (Test-Path -LiteralPath $loraFile) {
            $llamaArgs = @("-m", $modelFile, "--lora", $loraFile) + $llamaArgs[2..($llamaArgs.Count - 1)]
        }
        $proc = Start-Process -FilePath $llamaExe -ArgumentList $llamaArgs -WorkingDirectory $binDir -WindowStyle Minimized -RedirectStandardOutput $stdoutLog -RedirectStandardError $stderrLog -PassThru
        $ready = $false
        for ($i = 1; $i -le 45; $i++) {
            Start-Sleep -Seconds 2
            if ($proc.HasExited) {
                Write-Host ""
                Write-Host "[错误] Qwen4 模型服务提前退出 (ExitCode=$($proc.ExitCode))，最后日志："
                if (Test-Path -LiteralPath $stderrLog) {
                    Get-Content -LiteralPath $stderrLog -Tail 25 | ForEach-Object { Write-Host "  $_" }
                }
                exit 1
            }
            if (Test-HttpOk "http://127.0.0.1:$llamaPort/health") {
                $ready = $true
                break
            }
            Write-Host -NoNewline "."
        }
        Write-Host ""
        if (-not $ready) {
            Write-Host "[错误] Qwen4 模型服务启动超时（90 秒），请查看 $stderrLog"
            exit 1
        }
        Write-Host "[1/2] Qwen4-35B 模型服务 ($llamaPort 端口) 已就绪！"
    } else {
        $llamaPort = 8080
        Write-Host "[提示] 未检测到直启文件或可用端口，尝试调用启动聊天界面.bat..."
        $chatBat = Join-Path $BaseDir "启动聊天界面.bat"
        if (Test-Path -LiteralPath $chatBat) {
            & cmd.exe /c "`"$chatBat`""
        } else {
            Write-Host "[警告] 请先启动 E:\Qwen4-Local\启动聊天界面.bat 后再使用翻译！"
        }
    }
}

$env:QWEN4_CHAT_URL = "http://127.0.0.1:$llamaPort/v1/chat/completions"
$env:QWEN4_HEALTH_URL = "http://127.0.0.1:$llamaPort/health"

$existingSvcPort = $null
foreach ($cand in @(8085, 18085, 18086, 28085)) {
    try {
        $resp = Invoke-RestMethod -Uri "http://127.0.0.1:$cand/health" -TimeoutSec 2
        if ($null -ne $resp -and $resp.PSObject.Properties["ocr_engine"]) {
            $existingSvcPort = $cand
            break
        }
    } catch {}
}

if ($null -ne $existingSvcPort) {
    Write-Host ""
    Write-Host "[2/2] 检测到漫画翻译服务已在 $existingSvcPort 端口运行，无需重复启动！"
    Get-NetIPAddress -AddressFamily IPv4 |
        Where-Object { $_.IPAddress -match '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)' } |
        ForEach-Object {
            Write-Host ("  -> http://" + $_.IPAddress + ":$existingSvcPort  (" + $_.InterfaceAlias + ")")
        }
    Write-Host ""
    exit 0
}

$svcPort = $null
foreach ($cand in @(8085, 18085, 18086, 28085)) {
    if (Test-PortBindable $cand -AnyAddress) {
        $svcPort = $cand
        break
    }
}
if ($null -eq $svcPort) {
    Write-Host "[错误] 8085 / 18085 / 18086 / 28085 端口全部不可用，请检查 Windows 端口保留范围。"
    exit 1
}
$env:MANGA_SERVER_PORT = "$svcPort"

Write-Host ""
if ($svcPort -ne 8085) {
    Write-Host "[注意] 8085 端口当前被 Windows 系统临时保留 (8011-8110)，已自动改用 $svcPort 端口！"
    Write-Host "[注意] 请在手机 EhViewer 翻译设置中把端口改为 :$svcPort（或重启电脑后继续用 8085）。"
    Write-Host ""
}
Write-Host "[2/2] 本机可用的 WiFi 地址（在手机 EhViewer 中填入下面 WLAN 地址）："
Get-NetIPAddress -AddressFamily IPv4 |
    Where-Object { $_.IPAddress -match '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)' } |
    ForEach-Object {
        Write-Host ("  -> http://" + $_.IPAddress + ":$svcPort  (" + $_.InterfaceAlias + ")")
    }
Write-Host ""
Write-Host "[提示] 保持此窗口开启即可随时供手机翻译；关闭此窗口即停止服务。"
Write-Host "[提示] 如果手机连不上，请检查 Windows 防火墙是否放行了 $svcPort 端口或设为专用网络。"
Write-Host ""

Set-Location -LiteralPath $AppDir
& $VenvPy -m uvicorn server:app --host 0.0.0.0 --port $svcPort

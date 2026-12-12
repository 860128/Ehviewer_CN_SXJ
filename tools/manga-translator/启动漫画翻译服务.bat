@echo off
chcp 65001 >nul
setlocal
set "BASE_DIR=%~dp0"
set "APP_DIR=%BASE_DIR%manga_translator"
set "VENV_PY=%APP_DIR%\.venv\Scripts\python.exe"

echo ==================================================
echo   EhViewer WiFi 漫画翻译服务 (本地 Qwen4-35B 驱动)
echo ==================================================
echo.

if not exist "%VENV_PY%" (
    echo [错误] 未找到 Python 虚拟环境：%VENV_PY%
    pause
    exit /b 1
)

powershell -NoProfile -Command "try { $r = Invoke-WebRequest -Uri 'http://127.0.0.1:8080/health' -UseBasicParsing -TimeoutSec 2; if ($r.StatusCode -eq 200) { exit 0 } else { exit 1 } } catch { exit 1 }"
if %errorlevel%==0 (
    echo [1/2] 检测到 Qwen4-35B 模型服务 (:8080^) 已就绪。
) else (
    echo [提示] 未检测到 Qwen4 模型服务 (:8080^)，正在先帮你启动 Qwen4 服务...
    if exist "%BASE_DIR%启动聊天界面.bat" (
        call "%BASE_DIR%启动聊天界面.bat"
    ) else (
        echo [警告] 请先启动 E:\Qwen4-Local\启动聊天界面.bat 后再使用翻译！
    )
)

echo.
echo [2/2] 本机可用的 WiFi 地址（在手机 EhViewer 中填入下面 WLAN 地址）：
powershell -NoProfile -Command "Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -match '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)' } | ForEach-Object { Write-Host ('  -> http://' + $_.IPAddress + ':8085  (' + $_.InterfaceAlias + ')') }"
echo.
echo [提示] 保持此窗口开启即可随时供手机翻译；关闭此窗口即停止服务。
echo [提示] 如果手机连不上，请检查 Windows 防火墙是否放行了 8085 端口或设为专用网络。
echo.

cd /d "%APP_DIR%"
"%VENV_PY%" -m uvicorn server:app --host 0.0.0.0 --port 8085
pause

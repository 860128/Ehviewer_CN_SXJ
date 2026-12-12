# EhViewer WiFi 漫画翻译桥接服务

配套本分支 EhViewer 的手机端「WiFi 漫画翻译」功能，在电脑端运行轻量 OCR + 嵌字排版，并调用本机 `Qwen4-35B-A3B-Uncensored`（`http://127.0.0.1:8080/v1`）进行整页上下文翻译。

## 目录结构
- `pipeline.py`：RapidOCR 检测 + 气泡聚合 + MangaOCR(CPU) 日漫竖排识别 + Qwen4 整页 JSON 翻译 + 气泡修补与中文自动排版嵌字
- `server.py`：FastAPI 服务（`GET /health`、`POST /translate`），监听 `0.0.0.0:8085`
- `启动漫画翻译服务.bat`：一键启动脚本

## 使用步骤
1. 确保 `E:\Qwen4-Local` 模型服务已启动（`8080` 端口）。
2. 双击 `E:\Qwen4-Local\启动漫画翻译服务.bat`，窗口会打印电脑的局域网地址（例如 `http://192.168.31.195:8085`）。
3. 手机与电脑连在同一 WiFi 下，在 EhViewer 阅读器长按右侧「译」按钮 → 进入「设置 WiFi 翻译服务器」填入上述地址并点击「测试连接」即可开始使用。

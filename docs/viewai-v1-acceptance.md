# ViewAI v1 用户验收清单

## 从这里开始

当前验收环境运行在本机。打开 [ViewAI](http://127.0.0.1:15173/)，注册或登录自己的验收账号。上传文件后进入 Video Agent，输入分析目标并点击「开始分析」。报告出现后，可以点引用跳转，也可以从下方继续追问。前端代理的 [健康检查](http://127.0.0.1:15173/health) 返回 `UP` 时，页面已连到后端。

每项验收记录样片、分析目标、实际结果和是否通过。若有差异，记下页面提示、引用时间或播放器实际位置。

## 已完成，可从页面核验

| 勾选 | 场景与操作 | 通过条件 |
| --- | --- | --- |
| ☐ | **上传与混合证据分析。** 上传 [aligned.mp4](../server/target/viewai-v1-acceptance/samples/aligned.mp4)，输入「讲解者邀请大家体验什么？引用开头语音，并给出画面 MARK TWO 的证据。」 | 资料库出现素材，分析进入完成状态。报告给出开头的 ASR 证据和 `MARK TWO` 画面证据。分别点击引用，播放器跳到对应内容。已测参考位置为 `4.240 s` 和 `32.000 s`。 |
| ☐ | **延迟音轨对齐。** 上传 [delayed.mp4](../server/target/viewai-v1-acceptance/samples/delayed.mp4)，使用相同的分析目标。 | 同一开头语音的引用约后移 `2 s`，已测参考位置为 `6.236 s`。画面引用仍指向 `32.000 s`，点击能看到 `MARK TWO`。 |
| ☐ | **画面检索与追问。** 在第一份报告里，先用「定位证据」搜索 `MARK TWO`，再追问「何时显示 MARK TWO？请引用画面。」 | 检索命中对应画面，追问答案给出可点击的画面引用，两处都能跳到 `32.000 s`。 |
| ☐ | **纯画面视频。** 上传 [interval-small-change.mp4](../server/target/viewai-v1-acceptance/samples/interval-small-change.mp4)，问「画面开头的 TOTAL 是多少？请引用画面。」 | 即使没有音轨，分析仍完成，报告显示开头的 `TOTAL 123` 并提供可点击的 OCR 引用。 |
| ☐ | **刷新与重分析。** 正常分析完成后刷新页面，从资料库重新打开原报告。再点「重新分析」，观察运行中和完成后的结果。 | 刷新后可找回原报告并点击引用。重分析期间可查看上一次结果，完成后的报告可继续追问。 |
| ☐ | **完整长录音。** 上传 [europe.ogg](../server/target/natural-chunk-benchmark/europe.ogg)，问「西欧气候受什么影响？请引用提到西风和洋流的原句。」然后追问录音末尾提到的许可证。 | 约 23 分 41 秒的录音能上传并分析。已测两处引用分别跳到 `11:51.860` 和 `23:17.640`。实测正常分析约 184 秒，可先用短片完成前面的快测。 |

## 已完成，已有可复核证据

| 项目 | 验证结果 |
| --- | --- |
| 句级时间与分块 | Filetrans 模型句段保持完整，OCR 按显示区间与句段求交，引用使用原始时间戳。独立 OCR 块可检索。 |
| 120 秒默认跨度 | 30、60、120 秒和旧 5 分钟均做过对照。真实媒体中，30 秒与 120 秒的必需证据 Recall@3 均为 `95.8%`，120 秒在长录音上构建的块更少。指标与逐题排名见 [真实媒体评测](benchmark/natural-chunk-evaluation.md)。 |
| 上传超时与降级 | 长录音重传耗尽原预算时，有可用 OCR 就显示本次 OCR 与语音失败提示。两路都无可用证据时，任务进入失败状态。已单独实测长录音重传耗尽预算和「有 OCR」的重分析降级。 |
| 原报告保护 | 受控重分析上传超时后，本次仍返回 OCR，原报告逐字保留，旧语音检索和追问仍能引用 `4.240 s`。 |
| 服务重启恢复 | 上传中重启可接手原分析并沿用原预算。已拿到任务 ID 后重启会继续轮询同一 Filetrans 任务，实测只提交一次。 |

以上后台验收使用过隔离进程、真实任务检查点或受控超时。详情见 [首版实现与降级验收](viewai-media-iteration.md#第一版实现验收顺序) 和 [重启复测](benchmark/natural-chunk-evaluation.md#上传中断与服务重启)。

## 待完成

- [ ] 由验收人执行上述页面勾选项，记录通过或反馈偏差。
- [ ] 验证其他部署网络下长录音的重传成功率。v1 接受超时后按现有规则降级，继续使用 WAV。无损 FLAC 留到后续。

## 本机重新启动

在 PowerShell 中从 `D:\gpt-pr\ViewAI-Agent` 执行。Docker Desktop 需已运行，`.env` 需包含数据库、中间件、百炼和文本模型配置。本机已有 Java 21、Maven、Node、FFmpeg、ffprobe、Tesseract 及所需语言包。

**1. 启动中间件**

当前验收使用独立 Docker 数据卷。验收用配置位于本地构建目录。

```powershell
Set-Location D:\gpt-pr\ViewAI-Agent
docker compose -p viewai-timed-e2e --env-file .env -f docker-compose.yml -f server/target/viewai-timed-e2e.compose.yml up -d --wait
```

新检出且没有本地覆盖文件时，可用 `docker compose --env-file .env up -d --wait`。两套配置使用相同的本机端口，切换前先停止当前一套。

**2. 启动后端，在单独的终端执行**

```powershell
Set-Location D:\gpt-pr\ViewAI-Agent
foreach ($line in Get-Content .env) {
    if ($line -match '^([A-Z_0-9]+)=(.*)$') {
        [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2].Trim().Trim('"').Trim("'"), 'Process')
    }
}
$env:SERVER_PORT = '19090'
$env:SERVER_ADDRESS = '127.0.0.1'
$env:CORS_ALLOWED_ORIGINS = 'http://127.0.0.1:15173'
$env:FFMPEG_DIR = (Resolve-Path 'server/target/media-e2e-tools').Path
$env:TESSDATA_PREFIX = (Resolve-Path 'server/target/media-e2e-tessdata').Path
$env:PATH = "$env:FFMPEG_DIR;$env:PATH"
$runtime = (New-Item -ItemType Directory -Force 'server/target/viewai-v1-acceptance').FullName
$javaOpts = @("-Djava.io.tmpdir=$runtime", '-Dhttp.nonProxyHosts=localhost|127.*')
if ($env:HTTPS_PROXY) {
    $proxy = [uri]$env:HTTPS_PROXY
    $javaOpts += @("-Dhttps.proxyHost=$($proxy.DnsSafeHost)", "-Dhttps.proxyPort=$($proxy.Port)")
}
Set-Location server
mvn -DskipTests package
if ($LASTEXITCODE -eq 0) { java @javaOpts -jar target/server-0.0.1-SNAPSHOT.jar }
```

`media-e2e-tools` 和 `media-e2e-tessdata` 是本机工具目录。换机器时将它们替换为实际的 FFmpeg/ffprobe 目录和 Tesseract 语言包目录。后端启动后，[直连健康检查](http://127.0.0.1:19090/health) 应返回 `UP`。

**3. 启动前端，在另一个终端执行**

```powershell
Set-Location D:\gpt-pr\ViewAI-Agent\client
$env:VITE_DEV_PROXY_TARGET = 'http://127.0.0.1:19090'
$env:VITE_API_BASE_URL = ''
# 首次安装依赖时执行 npm ci
npm run dev -- --host 127.0.0.1 --port 15173 --strictPort
```

本次后台启动日志位于 [server/target/viewai-v1-acceptance](../server/target/viewai-v1-acceptance)，其中 `backend.log` 和 `frontend.log` 记录服务启动，`pids.json` 记录本次进程号。

# 真实媒体的 Qdrant 分块验收

**第一版继续使用 120 秒默认值。** 实际 Qdrant 对照中，30 秒和 120 秒的必需证据 Recall@3 均为 `95.8%`，各有 `11/12` 道题找齐，最相关块平均均排第 `1.25`。30 秒的 nDCG@3 高 `0.0067`，上下文更少。120 秒在长录音上构建的块由 65 个降为 13 个，摘要与向量构建耗时从 `119.0 s` 降为 `40.6 s`。上一轮相似干扰对照中，120 秒在新方案里有更高的 Top 3 证据召回。本次两份真实素材支持保留第一版配置，样本量不足以确定所有视频的最优跨度。

| 方案 | Chunk Recall@1 / @3 / @5 | nDCG@1 / @3 / @5 | 必需证据 Recall@3 | Top 3 找齐 | 最相关块平均排名 | 12 题上下文文本字符 |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| 30 秒 | 62.5% / 95.8% / 95.8% | 0.833 / 0.894 / 0.894 | 95.8% | 11/12 | 1.25 | 12,489 |
| 60 秒 | 66.7% / 87.5% / 87.5% | 0.833 / 0.846 / 0.846 | 87.5% | 10/12 | 1.50 | 13,982 |
| **120 秒** | **66.7% / 95.8% / 95.8%** | **0.833 / 0.887 / 0.887** | **95.8%** | **11/12** | **1.25** | **20,352** |
| 旧 5 分钟 | 66.7% / 95.8% / 100% | 0.833 / 0.906 / 0.928 | 95.8% | 11/12 | 1.17 | 49,231 |

| 方案 | 长录音 chunk 数 | 长录音分块、摘要和 Embedding | 静音录屏 chunk 数 | 两份媒体 Qdrant 写入合计 |
| --- | ---: | ---: | ---: | ---: |
| 30 秒 | 65 | 119.0 s | 8 | 88 ms |
| 60 秒 | 27 | 63.7 s | 8 | 33 ms |
| 120 秒 | 13 | 40.6 s | 8 | 21 ms |
| 旧 5 分钟 | 5 | 24.0 s | 2 | 18 ms |

- 长录音的 7 道题，三档新方案均在 Top 3 找齐。旧组在 E4 只找到了两条证据中的一条，另一条在第 4 名。旧组虽然整体 nDCG 较高，提供给模型的文本也最多。
- 30 秒和 120 秒都在录屏 S5 漏了一张画面。纯 OCR 的新方案都有 8 个独立帧块，跨度参数对这条样片的块结构没有影响。相同帧块独立生成摘要和向量，因此 60 秒组录屏得分较低也包含模型输出波动。不能从这组纯 OCR 的差异推断时长影响。
- 表中的构建时间是这次并行评测中的实际计时，Qdrant 列为预热后顺序写入。上下文只计 `transcript` 和 `ocrTexts`，不含提示模板和 JSON 元数据。评测核对的是证据排名和覆盖，答案生成质量、在线并发和完整端到端耗时留作独立指标。

[逐题排序](results/natural-chunks/natural-qdrant-ranking.json) · [逐素材构建与索引计时](results/natural-chunks/natural-qdrant-index.json)

## 素材和时间轴

| 素材 | 实际长度 | 处理方式 |
| --- | ---: | --- |
| 吉恩录制的中文维基百科《欧洲》朗读 | 23 分 41.526 秒 | 保留完整录音，用 Filetrans 提取句段。文件许可包含 CC BY-SA 3.0。 [来源与授权](https://commons.wikimedia.org/wiki/File:Zh-%E6%AC%A7%E6%B4%B2.ogg) |
| Ocdp 的 Inkscape 录屏 | 5 分 21.240 秒 | 复制原视频轨并移除音轨，走现有抽帧、差异哈希和 Tesseract 路径。文件标注 CC0。 [来源与授权](https://commons.wikimedia.org/wiki/File:How_to_use_Inkscape.webm) |

首次评测时，《欧洲》的原始 Ogg 触发了抽轨器的时间不连续保护。逐帧探测发现 5,182 处超过 1 ms 的相邻时间差，最大为 `10.1875 ms`。从零点累计的 PCM 时长和末帧 PTS 结束位置同为 `1421.5265 s`，抽查第 5、10、15、20 分钟的帧均无累计偏移。评测将它解码为连续的单声道 PCM WAV，再无损压缩成 FLAC，通过临时存储提交 Filetrans。后来在生产抽轨器中修复了这次误判，复测记录见下文。

已下载的原件 SHA-256 如下。

| 文件 | SHA-256 |
| --- | --- |
| `europe.ogg` | `b59e78e869f1cfb984fd7a012285ed7c901a376dca5e152b2c0b159eedfff0d7` |
| `inkscape.webm` | `b7b39da4e336109175e614b7f456bbf8c61ef2f514fe9b4cb9fabf6fe4f37252` |

## 评测方法

在隔离的 Qdrant 实例中，为 `30 / 60 / 120 秒`以及现有 `5 分钟`基线分别写入向量。冻结证据、题目和每题检索意图对所有组一致。使用项目的 Qdrant 查询、Top 6 向量候选与生产评分函数，记录生产 Top 3 截断前的完整排序。判断指标沿用 [分块排序规则](timed-chunk-evaluation.md#检索排序补测)。记录分块摘要和 Embedding 的构建时间、Qdrant 写入时间，以及 Top 3 返回后进入上下文预算的语音和 OCR 文本字符。

普通话录音产生 106 个 Filetrans 句段，静音录屏经真实抽帧和 OCR 得到 8 张文字证据帧。根据实际转写和画面标注 12 道题，含 7 道语音题和 5 道画面题。同一个证据 ID 在四组中指向同一条原始句段或帧。录音中的历史描述按它录制时的内容标注。画面题需要回到原帧查看，OCR 字段不保证覆盖图中所有文字。 [题目与标注](natural-chunk-cases.json)

## 复现

从来源页下载原件，在 `server/target/natural-chunk-benchmark` 下分别保存为 `europe.ogg` 和 `inkscape.webm`。配置已有百炼、文本模型及隔离 Qdrant 环境变量，并确保 `ffmpeg`、`ffprobe` 与已配置中英文语言包的 `tesseract` 可用。从 `server` 目录运行。

```powershell
$out = 'target/natural-chunk-benchmark'
ffmpeg -v error -y -i "$out/europe.ogg" -map 0:a:0 -af 'aresample=16000,asetpts=N/SR/TB' -ac 1 -c:a pcm_s16le "$out/europe-extracted.wav"
ffmpeg -v error -y -i "$out/europe-extracted.wav" -sample_fmt s16 -c:a flac "$out/europe-compact.flac"
python ../docs/benchmark/transcribe-natural-fixture.py "$out/europe-compact.flac" "$out/europe-evidence.json"
mvn "-Dviewai.eval.timed.dir=$out" '-Dviewai.eval.timed.ffmpeg=ffmpeg' '-Dtest=TimedChunkBenchmarkTest#freezeNaturalOcrEvidence' test
mvn "-Dviewai.eval.timed.dir=$out" '-Dtest=TimedChunkBenchmarkTest#compareNaturalQdrant' test
```

连续时间轴输出的 PCM 和评测使用的 FLAC 解码后逐字节一致，音频数据 SHA-256 为 `35f4ae6fba64989d50383ef58a4d872401d281d6b26517983fca7dfd47891e2c`。

保留 `europe-evidence.json` 和 `inkscape-evidence.json` 可直接重跑最后一条命令。Filetrans 更新可能改变句段边界或序号，重新冻结前后的标注 ID 应再次核对。产物 `natural-qdrant-ranking.json` 与 `natural-qdrant-index.json` 分别记录逐题排序和逐素材的索引时间。仓库保存排序和标注，原始录音及完整转写留在本地测试目录。

## Ogg 抽轨回归

2026-11-22 用原始《欧洲》验证共享抽轨器。抽轨器用首帧 PTS 和累计采样数推导每个解码帧的预期 PTS，允许 20 ms 的偏差。导出时长仍以采样数计算，媒体起始偏移仍来自首帧 PTS。

| 场景 | 实际结果 |
| --- | --- |
| 完整原始 Ogg | 生产抽轨器直接导出 `1421527 ms` 的 WAV，媒体起点是 `0 ms`。PCM 有 `22744424` 个样本，SHA-256 与上面的评测基线相同。Chrome 在基线句段的 `0.280 s`、`711.860 s`、`1397.640 s` 成功 seek。 |
| 同源短 Ogg | 复制前 59 秒音频包，抽轨日志仍有 `10.1875 ms` 抖动。生产提取器导出的 WAV 经生产网关上传并完成 Filetrans，开头、中间和近结尾各一处句段的识别词及起止时间通过对照，实际使用的起止时间容差为 `500 ms`。 |
| 延迟 AAC | 生产提取器保留 `1936 ms` 的媒体起点。真实 Filetrans 的三处句段相对正常版均保留约 `2000 ms` 的内容延迟。Chrome 还能按此前延迟样片的三个语音引用时间 seek。 |
| 时间异常 | 日志回归覆盖前跳、后跳和逐帧积累的漂移。另用 FFmpeg 生成两份 PCM/Matroska 夹具，分别制造 200 ms 前跳和 1.5% 的时间轴漂移。生产抽轨器均报时间不连续。 |
| 完整 WAV 上传 | 修复前，网关上传约 45.5 MB 的 WAV 时触发 30 秒请求超时，Filetrans 提交次数为 `0`。修复后使用独立上传预算，见下文。 |

Chrome 测试直接在媒体元素上验证 seek。句段对照使用前一轮冻结的 Filetrans 数据，另由前端测试核对引用链接写入的跳转位置。人工听标及本轮 ViewAI 页面上传和引用点击回归待补。

在 `server` 下复现短 Ogg 的真实 Filetrans 测试。环境中需设置 `VIEWAI_FILETRANS_TEST_KEY`。

```powershell
$out = Join-Path (Get-Location) 'target/natural-chunk-benchmark'
ffmpeg -v error -y -i "$out/europe.ogg" -t 59 -map 0:a:0 -c:a copy "$out/europe-excerpt.ogg"
mvn '-Dviewai.test.ffmpeg=ffmpeg' "-Dviewai.test.europeExcerpt=$out/europe-excerpt.ogg" '-Dtest=BailianFiletransIntegrationTest#mapsRealSentenceTimestampsAcrossOggExcerptWithJitter' test
```

### 完整 WAV 上传超时定位

2026-11-22 用同一个 `45488926` 字节 WAV、同一网络和百炼模型做对照。两次获取上传凭证均收到 HTTP 200，返回的单文件上限为 `1024 MB`，凭证有效期为 `300 s`。

| 对照 | 实测结果 |
| --- | --- |
| 修复前的网关，OSS 上传请求上限 30 秒 | 已开始写请求体，`30.015 s` 时抛出 `InterruptedIOException: timeout`，未收到 OSS 响应。 |
| 本地实验，仅将 OSS 上传请求上限提高到 120 秒 | `70.088 s` 发完请求体，`72.238 s` 收到 OSS HTTP 200。随后提交、轮询并下载完整 Filetrans 结果，得到 106 个句段。 |

这次失败发生在客户端的上传时限，文件大小在实测凭证允许范围内。生产代码通过 `ALIYUN_FILETRANS_UPLOAD_TIMEOUT` 配置每轮上传的总预算，默认 `PT2M`。获取凭证、单次上传及最多两次重试的退避均计入该预算。检查点保存上传截止时间、已消费的尝试和退避时刻。首次转写提交后若需要重新上传，上传预算同时受剩余转写时间限制。凭证、提交、查询和下载的单请求上限仍为 30 秒，转写预算仍从首次提交开始计时。

修复后，原始 Ogg 通过生产抽轨器、网关与转写器得到 106 个映射到媒体时间轴的句段，开头、中间和结尾各一处时间锚点的起止误差均在 500 ms 以内。单条集成测试约耗时 103 秒，包括抽轨、上传、提交、轮询和结果下载。检查点恢复有序列化回归，实际进程重启的结果见下文。

在 `server` 目录设置 `VIEWAI_FILETRANS_TEST_KEY` 后，可对原始 Ogg 重跑完整生产组件集成测试。

```powershell
$out = Join-Path (Get-Location) 'target/natural-chunk-benchmark'
mvn '-Dviewai.test.ffmpeg=ffmpeg' "-Dviewai.test.europeOgg=$out/europe.ogg" '-Dtest=BailianFiletransIntegrationTest#transcribesTheEntireOriginalOggThroughTheDefaultUploadBudget' test
```

可用的替代方案是把整个音轨无损编码成 FLAC。本素材从 45.49 MB 降到 24.71 MB，解码 PCM 校验一致，先前已用评测脚本转写出 106 个句段。生产接入时需让临时上传文件名和 MIME 都与格式匹配。更长文件或不稳定网络可以使用私有 OSS 的分片或断点续传，完成后给 Filetrans 短期签名下载 URL。 [百炼临时存储与限制](https://help.aliyun.com/zh/model-studio/get-temporary-file-url) · [OSS 上传方式](https://www.alibabacloud.com/help/en/oss/user-guide/upload-objects-to-oss/) · [OSS 签名下载](https://www.alibabacloud.com/help/en/oss/user-guide/download-files/)

### 完整录音的页面端到端回归

2026-11-22，从 Chrome 向本地 ViewAI 上传原始 `europe.ogg`，后端使用隔离的 MySQL、Redis、MinIO、RocketMQ 与 Qdrant。页面发出两次分片上传及一次合并请求，均返回 HTTP 200。播放器读取到 `1421.529 s` 的录音，分析提交返回 HTTP 202，后台生成 Filetrans 任务时检查点记录为一次提交。页面在约 184 秒后显示报告，关闭并重新打开浏览器后仍可从资料库打开该报告。

| 操作 | 实际得到的引用 | 点击后的播放器位置 |
| --- | --- | --- |
| 分析目标填写「录音如何描述西欧的气候？」并要求引用提到西风和洋流的原句 | `asr-53`，`11:51.860–12:01.120` | `11:51.860` |
| 在同一报告中追问录音末尾提到的许可证 | `asr-105`，`23:17.640–23:41.180` | `23:17.640` |

两次跳转均通过浏览器的 `seeked` 事件核对，实际播放位置与所点引用的起始时间一致。报告出现重复引用同一语音句段的情况。当时后端的 `PATH` 无法执行 `ffprobe`，音轨类型探测走了既有兜底分支。用同一工具目录的 `ffprobe` 单独确认该素材只有音轨，路径问题的复测见下文。不同部署网络下的表现仍待验证。

### 上传中断与服务重启

2026-11-22 在同一隔离环境上传完整原始 Ogg 并发起一次分析。检查点显示第一次上传尝试已登记，Filetrans 提交次数为 `0`。JVM 线程栈确认生产网关正写入 OSS multipart 请求体，此时强制终止测试后端，随后直接启动替代进程。测试期间未重新发起分析。

替代进程在约 `6.7 s` 后就绪，收到原分析消息时旧 Redis 锁仍在。消费者记录 `acquired=false`，正常返回。随后 broker 显示消费偏移已追平、无在途消息。旧锁过期后，分析的 active 标记仍在，实际执行次数仍为 `1`。进程终止后观察约 `209 s`，上传检查点维持在原截止时间、上传尝试 `1`、Filetrans 提交 `0`，分析状态仍为处理中。

复现的问题发生在进入 Filetrans 检查点恢复之前。修复后，新版时序分析首次取锁失败时最多等待 35 秒，覆盖默认 Redisson watchdog 的 30 秒锁存活期。等待超时会交由 RocketMQ 重试，成功取得锁后按消息里的原分析 ID 继续。消费者回归覆盖等待后接手、超时触发重投以及旧版分析遇锁的原有行为。

**完整 Ogg 复测。** 替代 JVM 在 `6.4 s` 后就绪，等待旧锁释放后接手原任务。第二次上传沿用同一个检查点以及原截止时间，上传尝试从 `1` 增至 `2`，Filetrans 提交次数仍为 `0`。第二次上传在原时限内未完成。终止检查点的写入时间与原截止时间相差约 4 ms，HTTP 分析状态进入 `FAILED` 并显示语音转写失败及无可用 OCR。

**59 秒片段复测。** 同样在 OSS 请求体发送期间终止 JVM。替代进程等旧锁释放后复用原检查点及截止时间，第二次上传成功，之后仅提交一次 Filetrans。原分析经 HTTP 查询进入 `COMPLETED`，报告包含预期的开头语音证据。两轮复测均只发起了一次用户分析请求。其他网络下完整长录音的重传成功率仍待实测。

**Filetrans 轮询中重启。** 使用同源 59 秒片段，等数据库写入远端任务 ID 且 JVM 进入轮询后，再强制终止后端。替代进程在约 `6.1 s` 后就绪，待旧锁释放后继续原分析。对比前后检查点，Filetrans 任务 ID 和转写截止时间一致，提交次数始终为 `1`，上传状态未重新出现。HTTP 状态最终为 `COMPLETED`，报告包含开头语音证据。

### FFmpeg 工具目录与静音视频 OCR

使用 12 秒且只有视频轨的板书样片。修复前设置 `FFMPEG_DIR`，同时让 `PATH` 能找到 `ffmpeg` 但找不到 `ffprobe`。实际抽取的证据帧已上传，在读取媒体时长失败后被清理，分析返回「OCR 处理失败」。将 `ffprobe` 补入 `PATH` 后，同一份样片生成了包含 `TOTAL 123` 及对应画面引用的报告。

修复后，`VideoContextService` 的抽帧、媒体类型探测和时长读取统一从 `FFMPEG_DIR` 解析 `ffmpeg` 和 `ffprobe`。配置留空时从 `PATH` 查找。Inkscape 静音录屏的 OCR 验收可通过 `TimedChunkBenchmarkTest#freezeNaturalOcrEvidence` 复跑，指定 `viewai.eval.timed.ffmpeg` 为绝对路径可验证工具目录，指定为 `ffmpeg` 可验证 `PATH` 查找。

修复后的完整应用只设 `FFMPEG_DIR`，`PATH` 中两个工具都不可用。相同的 12 秒样片最终为 `COMPLETED`，报告包含 `TOTAL 123` 和画面引用，证据帧被保留。Inkscape 回归在含空格的工具目录环境与配置留空的 `PATH` 环境各通过一次，两次均保留 8 个 OCR 帧。

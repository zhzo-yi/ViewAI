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

《欧洲》的原始 Ogg 在抽轨时触发了当前实现的时间不连续保护。逐帧探测发现 5,182 处超过 1 ms 的相邻时间差，最大为 `10.1875 ms`。从零点累计的 PCM 时长和末帧 PTS 结束位置同为 `1421.5265 s`，抽查第 5、10、15、20 分钟的帧均无累计偏移。本轮评测将它解码为连续的单声道 PCM WAV，再无损压缩成 FLAC，通过临时存储提交 Filetrans。这个准备步骤限定在评测中，原 Ogg 直接使用应用抽轨的情况仍会失败。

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

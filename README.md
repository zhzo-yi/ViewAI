<div align="center">
  <h1>ViewAI</h1>
  
  <p>
    <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square" alt="Java 21">
    <img src="https://img.shields.io/badge/Spring%20Boot-3.5.9-6DB33F?style=flat-square" alt="Spring Boot 3.5.9">
    <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
    <img src="https://img.shields.io/badge/MySQL-8-4479A1?style=flat-square" alt="MySQL 8">
    <img src="https://img.shields.io/badge/Redis-7-DC382D?style=flat-square" alt="Redis 7">
    <img src="https://img.shields.io/badge/RocketMQ-5.3.4-D77310?style=flat-square" alt="RocketMQ 5.3.4">
    <img src="https://img.shields.io/badge/LangChain4j-Agent-20232A?style=flat-square" alt="LangChain4j">
    <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="MIT License"></a>
  </p>
</div>

基于 Java、Spring Boot 和 LangChain4j 的长视频分析工作台。上传视频或音频后，可以用自然语言检索和追问。回答里的语音与画面引用可直接跳到原素材。

**项目来源**　ViewAI 基于 [Xiaoc7r/DOVideo-AI](https://github.com/Xiaoc7r/DOVideo-AI) 迭代，沿用原项目的长视频分析架构。

## ViewAI v1 改了什么

本轮由 **xiangyuhe0217-cyber** 实现，重点是让长视频的语音和画面证据可定位、可检索，长任务可恢复。

| 改动 | 解决的问题 |
| --- | --- |
| **整轨转写与句段时间戳** | 将旧的 60 秒固定音频切片改为整轨 WAV + 百炼 Filetrans。按音轨起始偏移映射模型句段，延迟音轨的语音引用仍能跳回原视频位置。 |
| **按完整句段分块，关联 OCR 显示区间** | chunk 仅在完整 ASR 句段之间切分，默认跨度预算 120 秒。OCR 按显示区间求交，静音画面可独立检索。初次分析与追问都保留原始句段或帧的引用时间。 |
| **分开限制上传和转写，支持重启恢复** | 保存上传截止时间、尝试次数和远端任务 ID。重启后用原预算接手，已提交的任务继续轮询。上传预算耗尽时返回可用 OCR，重分析失败时保留原报告与语音引用。 |
| **处理 LangChain4j 模型结束原因** | 异步分析与追问区分资源不足与生成中止。资源不足按现有上限重试，生成中止直接失败，避免把部分文本写成成功结果。 |

### 实测结果

- **音画引用**：正常和音轨延迟 2 秒的 MP4 均完成分析。开头语音引用从 `4.240 s` 移至 `6.236 s`，画面 `MARK TWO` 仍指向 `32.000 s`。 [项目验收记录](docs/viewai-media-iteration.md#第一版实现验收顺序)
- **检索与上下文**：两份真实素材、12 道标注题的 Qdrant 对照中，120 秒方案与旧 5 分钟基线的必需证据 Recall@3 均为 **95.8%**。同批题的 Top 3 上下文文本由 **49,231** 降至 **20,352** 字符，约减少 **59%**。完整排名、nDCG 与样本限制见 [真实媒体评测](docs/benchmark/natural-chunk-evaluation.md)。
- **长录音与恢复**：23 分 41 秒的公开普通话录音转写得到 **106 个句段**，浏览器实测初次报告和追问的音频引用可跳转。轮询中重启只提交了一次 Filetrans。 [页面端到端实测](docs/benchmark/natural-chunk-evaluation.md#完整录音的页面端到端回归) · [重启实测](docs/benchmark/natural-chunk-evaluation.md#上传中断与服务重启)

此前的个人改动还包括 DeepSeek API 接入与基准测量、百炼 ASR 与 Embedding 适配，以及纯音频上传。 [早期基准与复现](docs/benchmark/README.md)

## 项目预览

**登录与注册**

![DoVideoAI 登录与注册](docs/images/login-register.png)

**视频工作台**

![DoVideoAI 视频工作台](docs/images/video-library.png)

**Agent 目标输入**

![DoVideoAI Agent 目标输入](docs/images/agent-compose.png)

**Agent 分析结果**

<img width="2886" height="1656" alt="b89cf519f7189cf823507d5c17b0d88d" src="https://github.com/user-attachments/assets/8bfeed0e-28df-4527-86bf-e549f5516dcc" />

<img width="1776" height="1708" alt="a52abccc6447591c6f9a66ad948c5709" src="https://github.com/user-attachments/assets/9e04ecca-a2a5-4d59-89d7-8f4329858070" />



用户完成登录后，可以上传视频并在工作台管理解析任务；选择视频并输入分析目标后，可以手动选择分析模式，也可以交给 Agent 自动判断。工作台会展示结构化结论、时间戳证据、执行计划、阶段轨迹与质量评估，并支持基于同一视频继续追问；追问历史会通过 Redis 保存，模型可结合多轮对话上下文作答。

## 核心功能

ViewAI 将大文件上传、异步分析、时序证据检索和多轮追问连成一条工作流。

### 🎬 可靠的视频任务链路

> 文件分片上传，分析任务由后台异步执行。

- **分片上传 + 断点续传** — 前端按 5 MB 分片，Redis 记录已完成分片，MinIO 保存合并后的视频，弱网中断后可从断点续传。
- **异步削峰** — RocketMQ 将视频解析移出请求线程，提交后立即返回任务 ID；Redisson 按「内容指纹 + 分析目标」加锁，拦截并发与重复消费。
- **成本护栏** — 用户级与全局令牌桶限制 AI 请求速率；ASR 与模型调用采用有限次数的指数退避重试，兜底第三方网络抖动。

### 🧩 时序多模态 VideoContext

> 把语音、画面文字与时间戳融合成一份可检索、可校验的统一上下文。

- **双分支抽取** — FFmpeg 导出完整音轨，由 Filetrans 返回带毫秒时间的句段。视觉分支根据画面变化和采样间隔提取关键帧，再做 OCR。
- **并行与容错** — ASR 与 OCR 使用独立有界线程池并行执行；相邻画面通过感知哈希去重，单路失败时仍保留另一条有效信息。
- **统一结构** — 语音区间、OCR 文本、关键帧与时间戳被合并为统一的 `VideoSegment`，后续检索与校验不再依赖底层模型格式。
- **纯音频素材** — 上传 MP3、WAV、M4A 等音频时，用 `ffprobe` 探测不到视频流即跳过抽帧与 OCR，只保留语音分支；
  上下文、Agent 分析、分块检索与追问等后续链路与视频完全共用，不需要单独的处理路径。

```text
ASR  [02:01.240–02:04.620] 接下来讲解二叉树的前序遍历
OCR  [02:00.000] 前序遍历：根节点、左子树、右子树
```

### 🔁 有证据约束的 AgentLoop

> 报告和追问回答附带可在原始视频中核验的时间戳证据。

- **角色分工** — Planner 将用户目标拆成可执行任务，Executor 生成固定结构的结论、证据与建议。
- **闭环校验** — Critic 检查目标覆盖、结构完整性与时间戳证据；不通过时依据缺失内容和时间范围定向重新检索。
- **自动模式路由** — 根据用户目标自动选择通用、学习、审查或创作模式；路由不可用时回退通用模式，不阻断分析任务。
- **四类结构化产物** — 通用模式生成结论与建议，学习模式生成大纲、自测题与易错点，审查模式定位逻辑漏洞与存疑结论，创作模式提取爆点、标题与口播脚本。
- **成本可控** — AgentLoop 最多执行两轮，既允许定向修正，也通过轮次上限约束延迟与 Token 成本。

### 🔍 长视频检索与断点恢复

> 面向数小时长视频的分段检索，以及分阶段可恢复的任务状态机。

- **混合检索** — 对时序 chunk 生成摘要、关键词和 Embedding，通过关键词匹配与 Qdrant 语义召回选出相关句段及画面。
- **优雅降级** — Qdrant 或 Embedding 服务不可用时，退化到本地关键词与已有向量排序，不阻断主分析链路。
- **断点恢复** — Checkpoint 以 MySQL 为恢复真源、Redis 为热缓存，持久化 `VideoContext`、分块、计划、Critic 状态与最终结果。
- **状态可观测** — 前端通过 SSE 接收任务阶段；失败消息写入独立失败主题与失败任务表，可由管理接口重新投递。

## 系统流程

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant Web as Vue 工作台
    participant API as Spring Boot API
    participant MQ as RocketMQ
    participant Worker as 分析消费者
    participant Context as VideoContext
    participant Search as Qdrant 检索
    participant Agent as AgentLoop
    participant State as MySQL + Redis

    User->>Web: 上传视频并填写分析目标
    Web->>API: 分片上传与合并
    API->>MQ: 投递视频分析任务
    API-->>Web: 返回 202 Accepted
    MQ->>Worker: 异步消费
    Worker->>State: 查询幂等结果与 Checkpoint

    alt 已存在可恢复结果
        State-->>Worker: 返回最近成功阶段
    else 首次解析
        par 语音分支
            Worker->>Context: 整轨抽取 + Filetrans 句段
        and 视觉分支
            Worker->>Context: 关键帧抽取 + OCR
        end
        Context->>State: 保存句段、OCR 证据与分块
    end

    Worker->>Search: 摘要、关键词与 Embedding 混合检索
    Search-->>Agent: 返回相关原始证据
    loop Critic 未通过且未达到两轮
        Agent->>Agent: Planner -> Executor -> Critic
        Agent->>Search: 按反馈定向补充证据
    end
    Agent->>State: 保存结构化结果与 Checkpoint
    Worker-->>Web: SSE 推送阶段与最终结果
    Web-->>User: 展示结论、证据与后续追问
```

## 技术栈

| 层次 | 技术 | 用途 |
| :--- | :--- | :--- |
| Web | Vue 3、Vite、SSE、Marked | 上传、Agent 工作台、实时进度与安全 Markdown 展示 |
| API | Java 21、Spring Boot 3.5.9、Undertow、MyBatis-Plus | 鉴权、媒体管理、任务编排与 REST API |
| 异步与缓存 | RocketMQ 5.3.4、Redis 7.4、Redisson | 异步削峰、状态缓存、限流、锁与消费幂等 |
| 数据与存储 | MySQL 8、MinIO、Qdrant | 业务数据、视频对象、Checkpoint 与向量检索 |
| 视频与 AI | FFmpeg、ffprobe、Tesseract、LangChain4j、DeepSeek、Qwen3-ASR Filetrans、text-embedding-v4 | 音视频处理、句段转写、帧 OCR、Agent 推理与 Embedding |
| 部署 | Docker Compose | 本地中间件编排 |

## 本地运行

### 环境要求

| 组件 | 要求 | 说明 |
| :--- | :--- | :--- |
| JDK | 21 | 后端运行环境 |
| Node.js | 22 | Vue 与 Vite 构建环境 |
| Docker | Compose v2 | 启动 MySQL、Redis、MinIO、Qdrant 与 RocketMQ |
| FFmpeg / ffprobe | 可在终端调用，或配置 `FFMPEG_DIR` | 整轨导出、媒体探测和关键帧抽取 |
| Tesseract | 安装 `chi_sim` 与 `eng` | 中英文关键帧 OCR |
| yt-dlp | 可选 | 仅解析在线视频链接时需要 |

建议先确认命令均可用：

```bash
java -version
node --version
docker compose version
ffmpeg -version
ffprobe -version
tesseract --version
```

### 1. 准备配置

```bash
cp .env.example .env
```

编辑 `.env`，至少替换数据库、Redis、MinIO、Qdrant 的示例密码。全新数据库中 `DB_USERNAME` 与 `MYSQL_APP_USER` 应保持一致；`MYSQL_ROOT_PASSWORD` 仅供数据库初始化使用。密钥只保存在本地 `.env`，不要提交到仓库。

本版本默认使用 **DeepSeek 官方 API** 作为 LLM。变量名沿用了历史命名（仍叫 `SILICONFLOW_*`），实际填写 DeepSeek 的值：

```env
SILICONFLOW_API_KEY=sk-xxxxxxxx                  # DeepSeek 的 Key
SILICONFLOW_BASE_URL=https://api.deepseek.com/v1
LLM_MODEL=deepseek-flash                         # 或 deepseek-v4-pro
AGENT_MAX_DURATION_MS=600000                     # V4 系列推理更慢，沿用原 120000 会中途预算耗尽
AGENT_MAX_ESTIMATED_TOKENS=200000
```

配置模板使用 `deepseek-flash`。早期本地对照的模型和耗时见 [基准记录](docs/benchmark/README.md)。

若想继续用硅基流动，把上面三个变量换回 `https://api.siliconflow.cn/v1` 与 `deepseek-ai/DeepSeek-V3.2` 即可，代码无需改动。

#### ASR 与 Embedding 服务商

新版异步分析使用阿里云百炼 Filetrans，需要在本地填写 `ALIYUN_API_KEY`。上传预算涵盖凭证、请求和重试退避，转写预算从首次提交起算。

```env
ALIYUN_API_KEY=sk-xxxxxxxx
ALIYUN_FILETRANS_BASE_URL=https://dashscope.aliyuncs.com/api/v1
ALIYUN_FILETRANS_UPLOAD_TIMEOUT=PT2M
ALIYUN_FILETRANS_TIMEOUT=PT5M
TIMED_CHUNK_SPAN_MS=120000
EMBEDDING_PROVIDER=bailian
ALIYUN_EMBEDDING_MODEL=text-embedding-v4
```

`ASR_PROVIDER` 用于旧版分段转写入口，`EMBEDDING_PROVIDER` 可独立选择 `bailian` 或 `siliconflow`。更换 Embedding 模型时，可设置新的 `QDRANT_COLLECTION` 并重建索引，以便保留原集合。

### 2. 启动中间件

```bash
./scripts/dev-up.sh
```

脚本会检查本机命令与版本、校验 Compose 配置，并等待 MySQL、Redis、MinIO、Qdrant 和 RocketMQ 启动。中间件与后端默认只监听 `127.0.0.1`，不会直接暴露到局域网；远程部署时再显式修改 `SERVER_ADDRESS` 并配置反向代理。

### 3. 启动后端

```bash
set -a
source .env
set +a

cd server
./mvnw spring-boot:run
```

后端默认地址为 `http://localhost:9090`，启动时会初始化项目所需数据表。另开终端确认服务可用：

```bash
curl http://localhost:9090/health
```

成功时返回 `{"code":0,"message":"success","data":"UP"}`。

### 4. 启动前端

```bash
set -a
source .env
set +a

cd client
npm ci
npm run dev
```

浏览器访问 `http://localhost:5173`。开发环境默认通过 Vite 代理访问后端；后端地址不同时修改 `VITE_DEV_PROXY_TARGET`，前后端分开部署时再设置 `VITE_API_BASE_URL`。

Windows PowerShell 命令和页面检查项见 [本地验收清单](docs/viewai-v1-acceptance.md)。

只查看前端 Agent 工作台时，可以打开 `http://localhost:5173/?demo`。Demo 模式使用内置示例数据，不依赖后端服务。

### 常见问题

| 现象 | 处理方式 |
| :--- | :--- |
| 后端无法连接 MySQL 或 Redis | 运行 `docker compose --env-file .env ps`，确认服务健康且 `.env` 密码一致 |
| 页面提示无法连接后端 | 先访问 `/health`；再检查 `VITE_DEV_PROXY_TARGET` 或 `VITE_API_BASE_URL` |
| 视频解析提示命令不存在 | 确认 `ffmpeg`、`ffprobe` 和 `tesseract` 可执行，必要时配置 `FFMPEG_DIR`、`OCR_COMMAND` |
| 链接导入提示 `Cannot run program "yt-dlp"` | 安装 `yt-dlp`，将 `YTDLP_PATH` 设为可执行文件的绝对路径并重启后端。文件上传可直接使用。 |
| AI 接口返回 401 或 `Token is invalid` | LLM 检查 `SILICONFLOW_API_KEY` 与 `SILICONFLOW_BASE_URL` 是否匹配（DeepSeek Key 配硅基流动地址必然 401）；ASR/Embedding 检查对应 provider 的 Key 是否齐全 |
| 启动报「需要配置 ALIYUN_API_KEY」 | `ASR_PROVIDER` 或 `EMBEDDING_PROVIDER` 设成了 `bailian` 但没填 `ALIYUN_API_KEY`；补 Key 或改回 `siliconflow` |
| 分析中途提示「已达到本次任务预算」 | V4 系列模型推理更慢，调大 `AGENT_MAX_DURATION_MS`（建议 600000）与 `AGENT_MAX_ESTIMATED_TOKENS` |
| Maven 提示 `maven-default-http-blocker` | 在 `server` 目录执行 `./mvnw -s .mvn/central-settings.xml spring-boot:run`，临时绕过失效的用户级镜像 |

停止本地中间件：

```bash
docker compose --env-file .env down
```

该命令不会删除 `mysql/data`、`redis/data`、`minio/data`、`qdrant/data` 或 RocketMQ 命名卷。需要完全重置时请先备份，再使用 `docker compose --env-file .env down --volumes` 并手动清理这些数据目录。

## 基准与指标

以下为旧版处理链路的 28 次冷路径基准，用于查看原先的端到端耗时和成本。首版时序分块的对照见 [检索排序与真实媒体评测](docs/benchmark/natural-chunk-evaluation.md)。

| 素材时长 | 样本 | P50 | P95 | Critic 通过率 | 平均成本 |
| :--- | ---: | ---: | ---: | ---: | ---: |
| 35 s | 20 | 157 s | 205 s | 12/20 | $0.0068 |
| 5 min | 5 | 178 s | 样本不足 | 2/5 | $0.0076 |
| 15 min | 3 | 223 s | 样本不足 | 2/3 | $0.0088 |

在这组样片中，固定的模型调用占主要耗时和成本，并发重复提交只触发一次分析。

完整数据、指标定义与复现脚本见 [docs/benchmark](docs/benchmark/README.md)。

## 目录结构

```text
ViewAI
├── client/              # Vue 3 工作台
├── server/              # Spring Boot API 与 Video Agent
├── docs/benchmark/      # 基准测量：脚本、原始数据、指标卡与结论
├── rocketmq/            # Broker 配置
├── docker-compose.yml   # 中间件编排
└── .env.example         # 本地配置模板
```

## License

本项目基于 [MIT License](LICENSE) 开源。

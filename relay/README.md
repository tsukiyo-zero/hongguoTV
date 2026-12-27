# 果映伴机（guoying-relay）

局域网转码伴机：解决电视硬解播不了的剧集。两类输入按供给侧编码自动分派：

- **bytevc2（VVC/H.266）锁定集**：取流解密 → 样本表重组 Annex-B → VVC 软解 → 转 H.264 → HLS（现行管道）
- **单档 1080P 竖屏 bytevc1（标准 hvc1 HEVC，2026-11 起新剧供给形态）**：解密整集缓存 → ffmpeg 直读转 H.264 → HLS（文件模式，短剧全集体积小，缓存成本可忽略）

电视端果映 TV 遇到这类剧集时，把取流信息交给同一局域网内你自己的电脑，转出 H.264 后电视用硬件解码直接播放。

- 伴机**零登录态、零取源业务逻辑**：电视传来的取流信息与密钥仅存于内存，会话结束即清
- 仅监听局域网；接口带令牌鉴权（首启自动生成，防其他设备滥用）
- 需要 **ffmpeg 7+**（含原生 VVC 解码器；`brew install ffmpeg`）；启动时探测 VVC/HEVC 解码能力并经 `/health caps` 上报，电视端据此决定是否发起兜底

## 启动（macOS）

**普通用户（推荐）**：从[固定 Release 页](https://github.com/WingkySky/hongguoTV/releases/tag/relay-stable)下载 `GuoyingRelay-<版本>.dmg` → 拖进「应用程序」→ 双击 `果映伴机`（首次打开需右键 → 打开，或在系统设置允许）。菜单栏出现图标即运行中：

- 菜单显示运行状态与局域网地址；**复制地址 / 复制令牌** 一键拷贝
- **开机自启** 开关（LaunchAgents，默认关）
- 令牌持久化在 `~/Library/Application Support/GuoyingRelay/token`，重启不变

构建（本仓库）：

```sh
scripts/build-relay-macos.sh
# = ffmpeg 下载+sha256 校验 + fatJar + jpackage dmg（需 JDK 17；下载走 osxexperts，需代理时 export https_proxy）
```

**开发调试**：`scripts/run-relay.command`（终端直跑 fat jar，依赖系统 PATH 里的 ffmpeg 7+；令牌存启动目录 `.guoying-relay/token`，与 .app 的状态目录相互独立）。

启动日志/菜单栏会打印两样东西：

- **局域网地址**（如 `http://192.168.6.114:46521`）
- **伴机令牌**（8 位，App 形态持久化在 `~/Library/Application Support/GuoyingRelay/token`）

## 启动（Windows）

**普通用户**：从[固定 Release 页](https://github.com/WingkySky/hongguoTV/releases/tag/relay-stable)获取 `GuoyingRelay-<版本>.msi` → 双击安装（有选择安装目录的向导页）→ 开始菜单「果映伴机」文件夹或桌面快捷方式启动。运行后**驻留任务栏右下角托盘**（Win11 默认收在「^」溢出区，可拖出常显），启动时以气泡通知提示地址，不弹常驻窗口：

- 托盘菜单与 macOS 菜单栏一致（状态/复制地址/复制令牌/退出），「打开状态窗口」可随时唤出地址与令牌面板；「开机自启」暂为 macOS 专属（LaunchAgents），Windows 菜单不显示该项
- 令牌持久化在 `%APPDATA%\GuoyingRelay\token`，重装不变
- 安装包由 CI 自动发布到上述固定 Release 页，每次迭代覆盖更新（页面永远只有当前一版的两平台附件，文件名含版本号）；各版本改了什么见 [CHANGELOG.md](CHANGELOG.md)，发布时全文渲染进 Release 说明的「变更记录」段

**构建（本仓库，Git Bash）**：需 JDK 17 与 WiX 3.x（jpackage 出 msi 依赖 `candle`/`light`；可下载官方 `wix314-binaries.zip` 免安装解压后注入 PATH）：

```sh
export PATH="/path/to/wix314:$PATH"
./kotlin-tv/gradlew -p relay -Prelay.jdk="$JAVA_HOME" -PrelayVersion=1.0.0 :relay:test :relay:jpackageCompanion
# = GyanD ffmpeg 7.1.1 下载+sha256 校验 + fatJar + jpackage msi
# 产物：relay/backend/build/jpackage/GuoyingRelay-<版本>.msi
```

慢网技巧：GyanD zip（约 90MB）直连 GitHub 慢时，可手动下载后放到 `relay/backend/build/ffmpeg-bundle/ffmpeg-7.1.1-essentials_build.zip`，任务检测到文件存在会跳过下载，直接解压并做 sha256 校验（字节不符即构建失败，完整性有兜底）。

**冒烟**（管理员 Git Bash）：`scripts/smoke-relay-windows.sh`（msiexec /a 管理员解包 → 启动 → `/health` 断言 ffmpegOk=true → 清理；加 `--install` 追加带 UI 交互安装确认）。已知限制：CI 上 `msiexec /qn` 静默安装曾挂起、根因未定位，冒烟与 CI 均走 /a 解包路径。

## 电视端配置（一次性）

1. 「设置 → 播放 → 伴机代解码」，或播放器「更多 → 播放设置 → 伴机代解码」
2. 开关打开，填入伴机地址与令牌；或点「搜索伴机」自动发现（mDNS）、用「扫码输入」在手机上填；手机页留空的地址或令牌会沿用电视上已填内容（搜索到地址后只补令牌即可提交）
3. 保存后播放硬解播不了的锁定集（bytevc2 锁定集或单档 1080P 竖屏 bytevc1 剧集）即可，无需再干预

## 行为说明

- 仅「电视硬解播不了的集」走伴机；其他剧集播放行为完全不变，伴机不在线或版本过旧（不支持所选编码）时回落原有错误提示
- 转码档位：bytevc2 集跟随其最高档（多为 720P 竖屏），bytevc1 集取 ladder 最高档（如 1080P 竖屏）
- 输出几何由 `RelayGeometry`（core，TV 与伴机共用）统一决策：竖屏高钳 1080（如 1080×1920
  输出 608×1080，兼容 Sony BRAVIA ATV3 等 AVC 硬解高宽独立限约 1088 的电视）、宽度就近 16
  倍数对齐（平局向下取）、横屏透传；file/pipe 两模式命令同源构建，源尺寸未知时回退自适应
  表达式。码率按输出几何取值。
- 音频统一重编码为标准 AAC-LC 双声道 48kHz、160kbps，关闭 PNS；VVC 管道模式也不再 `-c:a copy` 透传原始音频，避免 HE-AAC/SBR 或多声道触发电视软件 AAC 解码器崩溃。
- 拖进度条：HLS 播放列表实时增长（实测 bytevc1 文件模式整集 88.8s 约 20s 转完 ≈4.4x 实时），seek 到未转码区间会短暂等待
- 最多 **2 路活跃会话**（含准备、启动和转码），额外最多 **4 个请求按 FIFO 排队**；队列满时返回 429 并提示「伴机等待队列已满，请稍后重试」，不再统一显示“被其他播放占用”
- 新 TV 在创建请求发出前预生成会话 ID；伴机后台异步准备，TV 轮询本端会话并显示排队位置、准备和启动状态。`ready=true` 要求 m3u8 播放列表和至少一个 TS 分段均已生成，不能只凭 ffmpeg 已启动起播
- 排队阶段最多等待 120 秒，准备与启动合计最多 60 秒；超时只结束本轮等待，**不删除会话**。同集、同 `maxQuality` 设置且原会话仍有效时，重试可复用原 ID 和已有进度；若已失败、停止、不存在或进入取消墓碑，则改用新 ID。主动切集、退出、切换清晰度及其他非复用重建会删除旧会话
- 主动切集、退出和非复用播放重建均会停止对应会话；新 TV 的异步会话即使尚未创建完成也可取消。停止请求失败后，TV 在内存中保留待删 ID 并进行有限重试，后续播放或退出时继续尝试；该记录不持久化，TV 进程结束后由伴机空闲回收兜底
- 下载、解析、ffmpeg 启停和目录清理在全局管理锁外执行；每路会话独立隔离工作目录、取流和进程，并按自己的状态查询、HLS/音频读取及 seek 续期。连续 **10 分钟无访问**的会话逐路回收，转码完成后已生成的 HLS 仍保留到回收，供播放器读取尾部
- 电视端每 10 秒只查询当前会话，并按**当前播放倍速**判断供给是否不足；连续低速时提示「转码速度低于当前倍速，可能频繁缓冲」，不再把其他会话当成自己的占用
- 多路同时准备或转码会增加 CPU、内存、网络和磁盘占用；bytevc1 文件模式还会缓存整集，请按电脑性能使用
- 旧 TV 不传 `sessionId`/`async` 时仍使用同步创建：有空闲活跃名额时，准备及首个 ffmpeg 启动完成后返回 200；没有名额直接返回 429，不进入无法按 ID 取消的异步队列。旧 TV 不支持新协议的状态轮询、创建中取消和单会话速度提示
- 新 TV 仅在 `/health protocolVersion>=2` 时启用预生成 ID、202 和轮询；遇到老伴机仍接受同步 200。老伴机返回 409 时只提示升级，不会自动 DELETE 其占用会话
- 协议 v3 起，TV 续播/重试时可在创建请求携带 `offsetSec`，伴机直接从目标关键帧附近开始转码，并通过 `startOffsetSec` 告知实际起点；播放列表响应注入 `#EXT-X-START:TIME-OFFSET=0.0`，避免 TV 加载等待期间伴机提前转码导致起播跳秒。旧 TV 与老伴机保持原协议形态
- 当前源码已实现上述多会话、异步协议及停止重试逻辑，并有相应单元与 REST 自动化测试；**尚未完成两台真实 TV/设备同时播放、连续切集/退出及 Mac/Windows 资源占用的人工真机验收**

## 自动升级

- 启动后台静默检查 + 每 24 小时一次 + 托盘菜单「检查更新」手动触发；清单取自固定 Release 的 `relay-update.json`（version/notes + 两平台 fileName/size/sha256）
- 发现新版即后台下载到 `updates/`（状态目录下），size+sha256 双校验；完成后弹「立即升级／下次再说」
- macOS 确认后自动替换应用并重启（退出 → 挂载 dmg → 覆盖 .app → 重启）；Windows 确认后启动 msi 安装向导（用户点两下完成）
- 脚本失败或开发模式（非 .app 启动）时回退：在 Finder 展示已校验安装包 + 文字指引；「下次再说」下次启动重新提示
- 发版配套：`python3 scripts/relay-update-manifest.py <版本> <dmg> <msi> > relay-update.json`（本地生成，`--verify` 可反向核对），人工将 dmg/msi/json 四件上传 relay-stable 覆盖更新
- 已知限制：1.0.0 老伴机无检查更新能力，升级到 1.1.0 需手动一次；真实端到端自升级路径自 1.1.1 发版起生效

## 安全模型

- 令牌仅防局域网内其他设备**借用算力**；伴机不持有任何账号凭据
- TV ↔ 伴机为局域网明文 HTTP（令牌随头传输）；视频密钥由电视端解析并随会话传入，仅存伴机内存
- 计划收紧方向：伴机侧 TLS（自签证书）+ 固定局域网域名后恢复 NSC 白名单严格模式

## REST 接口（自用协议，随版本演进）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/health` | 返回 `ok`、`version`、`encoder`、`ffmpegOk`、`caps`，以及 `activeSessions`、`queuedSessions`、`sessionLimit`（默认 2）、`protocolVersion=3`。**不再返回全局唯一的 `session` 摘要**；`activeSessions` 含准备、启动和运行中的会话，`queuedSessions` 为 FIFO 等待数 |
| POST | `/session` | 原有 body 为 `url`/`keyB64`/`quality`/`codec`（codec 缺省按 bytevc2）；新 TV 另传预生成的 `sessionId`（8–64 位字母、数字或连字符）和 `async=true`，协议 v3 起可传可选 `offsetSec`（Double，缺省 0，必须为有限数且 ≥ 0；会话从该偏移开始转码，HLS 时间轴从 0 重新计时）。异步受理后返回 **202**、`sessionId`、绝对 `hlsUrl`、当前 `state` 与 `queuePosition`；同 ID、同内容指纹的重复 POST 幂等，不同内容复用 ID 返回 **409**，取消墓碑期内迟到创建返回 **410**，队列满或参数/能力检查失败分别返回 **429**/**400**。旧 TV 不传新字段时由伴机生成 ID 并保持同步 **200**；无空闲活跃名额时直接 **429**，不进入排队 |
| GET | `/session/{id}` | 查询本路 `state`、`ready`、`queuePosition`、`preparedBytes`、`totalBytes`、`positionSec`、`startOffsetSec`、`speed`、`failReason` 和 `sessionId`；`startOffsetSec` 为实际吸附后的起始秒，对应 HLS 时间轴 0 的集内位置。`ready=true` 要求 `index.m3u8` 与至少一个 `seg*.ts` 均已存在；未知或已彻底清理的 ID 返回 **404**，取消墓碑返回 **410**。查询会刷新该会话的访问时间，`failReason` 已去除密钥和完整 URL 签名 |
| POST | `/session/{id}/seek` | body 传 `offsetSec`，按新偏移重启**已准备完成**的本路转码并刷新访问时间；未准备完成或已停止返回 **409**，未知 ID 返回 **404**，取消墓碑返回 **410** |
| DELETE | `/session/{id}` | 停止并清理指定 ID；对新 TV 异步会话可覆盖排队、创建中、准备中和运行中状态，不影响其他会话。重复删除及未知 ID 均幂等返回 **200**。取消墓碑保留 5 分钟，期间同 ID 的迟到创建/查询返回 **410** |
| GET | `/hls/{id}/index.m3u8` 及分段 | 按 ID 查找对应会话的播放列表与转码输出；成功读取后只刷新该会话的访问时间，不影响其他会话。返回 `.m3u8` 时在 `#EXTM3U` 行后注入 `#EXT-X-START:TIME-OFFSET=0.0`，让播放器默认从播放列表起点起播，TS 分段字节保持原样 |
| GET | `/a/{id}/audio.mp4` | 指定会话的解密后音频轨（VVC 管道 ffmpeg 第二输入；文件模式不使用），支持 Range 并刷新该会话访问时间 |

会话可能处于 `QUEUED`、`PREPARING`、`STARTING`、`RUNNING`，以及 `COMPLETED`、`FAILED`、`STOPPED`。活跃会话结束、失败或删除后按 FIFO 启动下一个排队项；`COMPLETED`/`FAILED` 会释放活跃名额，但状态和已有 HLS 保留到 DELETE 或空闲回收。`GET /health`、`GET /session/{id}`、HLS 和音频读取不需要变更令牌；创建、seek、DELETE 等会话变更接口仍需 `X-Relay-Token`。

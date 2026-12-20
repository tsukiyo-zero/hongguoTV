# 果映伴机（GuoyingRelay）变更记录

固定发布页 [relay-stable](https://github.com/WingkySky/hongguoTV/releases/tag/relay-stable)
每次迭代自动覆盖附件，页面上只有当前一版的两平台制品；本文件记录各版本内容，
发布 job 会把本文件全文渲染进 Release 说明的「变更记录」段。新版本条目加在最上方。

## 1.1.7（2026-12-20）

- 协议 v3：`POST /session` 支持可选 `offsetSec` 起始偏移，`GET /session/{id}` 返回 `startOffsetSec`；HLS 播放列表响应注入 `#EXT-X-START:TIME-OFFSET=0.0`，避免 TV 加载期间伴机提前转码导致起播跳秒。
- 音频统一重编码为标准 AAC-LC 双声道 48kHz（关闭 PNS），file 与 VVC 管道模式都不再透传原始音频，避免原始 HE-AAC/SBR 或多声道触发电视软件 AAC 解码器兼容问题。

## 1.1.6（2026-12-09）

- 修复 bytevc2 1080P 源（如《美食：哪个大学校花漂亮就去哪里摆摊》EP11/16）伴机双画面：
  pipe 管道补上输出几何钳制，两模式与 TV 标签统一由 core `RelayGeometry` 计算。
- 码率按输出几何取值：竖屏 1080 源 8M→5M；横屏透传维持 8M。
- 修复伴机取流跟随宿主系统代理导致的转码失败（表现为 IOException 连接 127.0.0.1:7897）：
  取流客户端强制直连，不再跟随宿主机 GUI 系统代理；更新检查保留跟随代理（GitHub 直连不稳）。

## 1.1.5（2026-12-05）

- 多会话容量：最多 2 路活跃准备/转码，额外最多 4 个 FIFO 排队；队列满返回 429，不再把其他设备的会话统一报成“被占用”。每路拥有独立取流、工作目录、ffmpeg 进程和访问时间。
- 异步协议 v2：新 TV 在 POST 前预生成会话 ID，伴机返回 202；新增 `GET /session/{id}` 查询 `QUEUED`/`PREPARING`/`STARTING`/`RUNNING`、排队位置、缓存进度、`ready` 和失败原因。`ready` 要求 m3u8 与至少一个 TS 分段均已生成。
- `/health` 增加 `activeSessions`、`queuedSessions`、`sessionLimit=2` 和 `protocolVersion=2`，不再返回全局唯一的 `session` 摘要，避免不同设备互相误判占用或转码速度。
- 生命周期与取消：创建中、排队中和运行中的指定 ID 均可 DELETE；下载、解析、ffmpeg 启停及目录清理移出全局管理锁。TV 停止失败后在内存中保留待删 ID 并有限重试，各会话连续 10 分钟无访问独立回收。
- TV 等待与重试：排队最多 120 秒，准备/启动合计最多 60 秒；超时保留会话，同集、同清晰度且原会话仍有效时重试可复用原 ID 和进度，切集、退出或切换清晰度仍删除旧会话。性能监测只查询当前 ID，并按当前播放倍速提示“转码速度低于当前倍速”。
- 兼容：旧 TV 不传 `sessionId`/`async` 时仍同步创建，成功返回 200；没有空闲活跃名额直接 429，不进入无法按未知 ID 取消的队列。新 TV 遇老伴机仍接受同步 200，老伴机返回 409 时不自动删除其会话。
- 验证边界：实现附带多会话容量、异步就绪、创建中取消、健康检查、等待策略和停止重试等自动化测试；尚未完成两台真实设备同时播放、连续切集/退出以及 Mac/Windows 资源占用的人工真机验收。

## 1.1.4（2026-11-29）

- 修复 h264/hvc1 档误报「伴机版本过旧」：TV 端 caps 判定与伴机会话校验此前按
  编码标签对 caps 词表（仅登记 bytevc2/bytevc1）做等值匹配，h264/avc*（任何
  ffmpeg 均可解、不进词表）与 hvc1/hev1（词表登记名是 bytevc1）一律被误判。
- 改为 core `RelaySourcePicker` 按解码家族映射：VVC 家族需 bytevc2，HEVC 家族
  （hvc1/hev1/bvc1/hevc/h265）需 bytevc1，AVC 家族免查；老伴机（caps 缺失）仍
  仅支持 bytevc2 管线。TV 与伴机两端共用同一映射，防止词表漂移。
- 伴机会话编码白名单扩到三家族（VVC/HEVC/AVC）。

## 1.1.3（2026-11-28）

- seek 吸附关键帧并重编码音频，根治拖动后音画错位。
- 伴机源倍速对齐；TV 端转码标签显示实际输出几何。
- 说明：首个 1.1.3 制品因发布监视器竞态构建了旧代码，已按同版本号重发修正版；
  鉴别以托盘常显版本号与实跑输出为准。

## 1.1.2（2026-11-28）

- 状态栏与状态窗口常显版本号（坏版本当场可见）。
- 升级后自动重启带重试；安装日志落盘。

## 1.1.1（2026-11-28）

- 输出几何钳制 720×1280 并强制宽度 16 对齐，修复竖屏源花屏。
- 测试版与正式版独立包名并存（TV 端 debug 包 applicationId 后缀）。

## 1.1.0（2026-11-28）

- 自动检查更新：启动 8 秒后 + 每 24 小时 + 托盘菜单手动触发；清单
  `relay-update.json`（version/notes/两平台 fileName/size/sha256）。
- 一键升级：静默下载 + size/sha256 双校验 + 确认弹窗；macOS 脚本替换 .app 并
  自动重启，Windows 走 msiexec 图形向导。
- 整文件缓存模式与 caps 能力上报，接管「单档 1080P 竖屏 bytevc1」等
  非 bytevc2 供给形态。

## 1.0.0（2026-11-05）

- 首个产品化版本（PR #62）：macOS dmg——捆绑 ffmpeg（osxexperts 静态构建，
  sha256 清单校验）+ jpackage 自带 JRE。
- 转码全链：取流解密 + bytevc2 样本表→Annex-B→`-f vvc` 管道 + HLS 分段输出，
  音频回环 demux copy；按 seek 位置重启转码。
- 托盘菜单（复制地址/令牌、开机自启、退出）、LaunchAgent 自启、单实例探测
  （二次双击唤出状态窗口）、mDNS 发现、令牌鉴权（变更接口 X-Relay-Token）。
- Windows msi 实验性（jpackage + WiX，托盘驻留，CI matrix 构建冒烟）。

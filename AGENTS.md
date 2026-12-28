# Repository workflow

- 后续 Git 提交标题和提交说明使用中文，清楚描述具体修改内容及必要原因；代码标识符、命令和版本号可保留原文。
- 新增或修改的代码注释统一使用中文；代码标识符、协议字段及原有 GPL/SPDX 声明保持原文。
- 提交标题使用 Conventional Commits 类型前缀，例如 `feat:`、`fix:`、`docs:`、`test:`，前缀后的描述及提交正文继续使用中文。

- The stable branch is `main`. Keep existing upstream history and GPL notices.
- The user prefers flat branch names without grouping prefixes. Use `feature-...` and `fix-...`; `android6-support` records the completed compatibility work.
- `main` supports Android 6+ (minSdk 23), including Android 8+. The user explicitly authorized merging the verified Android 6 compatibility feature as the common baseline. Keep a single APK/version line; check both API 23 and API 26 when changing native compatibility.
- For subsequent features and fixes, branch from the latest `main` using `feature-<short-description>` or `fix-<short-description>`. Implement and validate there, then use a pull request to merge into `main`; do not directly push new feature work to `main` unless the user explicitly authorizes it.
- The initial migration of the existing working features into this repository's `main` is authorized directly by the user.
- The active Android client is `kotlin-tv/`. Keep historical React Native sources unless the task specifically concerns their removal.
- Keep README.md in sync whenever adding, changing, or removing user-facing features. Update platform-specific README and usage/limitations documents when relevant; describe only implemented behavior and distinguish unverified or unavailable capabilities. Include documentation updates in the same change.
- 本地检查通过后交付测试包并推送 PR，不等待 GitHub Actions 编译结束；远端检查如有问题，单独排查处理。
- Run relevant checks. Native changes normally require `:core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`; documentation-only changes do not need Android builds.
- APKs, build output, account sessions, phone numbers, verification codes, passwords, and signing keys must not be committed. Credentials must not appear in logs or documentation.
- 用户已授权将 TV 客户端更名为「果映 TV」，applicationId 从 `com.hongguotv.nativeapp` 改为 `io.github.tsukiyo_zero.guoyingtv`。新包是独立应用，旧版不能覆盖升级，本机数据与登录态不自动迁移；保留旧包历史发布记录和签名基线。后续保持新包名和原签名连续性。
- Preserve package identity and signing continuity for updates. Increase `versionCode` for each formal release; keep versionName/versionCode unchanged during debugging and distinguish debug APKs by filename. Current TV release is 0.1.49 (versionCode 90); increase versions only for the next formal release.
- App updates use only `tsukiyo-zero/hongguoTV` Releases. A source push or CI artifact is not a release. Follow `kotlin-tv/AUTO_UPDATES.md`; do not reintroduce the upstream cross-repository publishing workflow.
- 用户无需每次指定 TV 版本。发布时使用统一入口 `python3 scripts/release-tv.py --publish`，自动核对两平台正式版本、实际 versionCode、已有标签和草稿；默认递增补丁版本，versionCode 超过源码及已发布包的最大值。默认无参数仅预演，只有用户明确要求正式发布时才使用 `--publish`，不为脚本内部步骤重复要求确认。
- 功能仍先走 PR 和用户验收；统一入口会自动准备版本提交／PR、合并、一次构建检查、校验原签名与 v1、同步两平台源码标签，并调用现有上传脚本发布和验证 Latest。若有中断任务，使用 `--publish --resume <版本>` 继续，不另分配版本、不覆盖旧标签或附件。脚本创建 PR 后读取 `outputs/release-jobs/<版本>/state.json` 中的 `prUrl` 并附加到当前聊天。

- The user prefers to install APKs and perform manual emulator/TV tests themselves, then send screenshots. Run automated checks and package locally; do not operate the emulator or install test builds unless explicitly requested again.

- The native Mac client lives in `desktop-mac/`. The user authorized merging the tested Mac client into `main`; continue future Mac development on the long-lived `feature-mac-client` branch, retaining it after PR merges. Sync from `main` as needed. TV remains the priority; Mac has independent version/build numbers and a fixed `mac-stable` GitCode Release with `mac-update.json`, never marked Latest.

## 日常协作与额度控制

以下是默认工作方式。用户明确指定的范围优先，原有分支、验收、测试和发布规则继续适用。

- 先确认当前分支和已有改动。熟悉项目时按需查阅[项目架构索引](docs/ARCHITECTURE.md)，按任务搜索相关入口、调用方和测试。复用本轮已核实的结论，分支、代码或外部接口变化时重新核对。
- 从电视用户的实际操作出发，先判断功能能否减少按键、改善找剧或观看体验。避免重复入口、遮挡画面和无关重构。检查方向键路径、焦点恢复、返回层级和异常回退。
- 播放相关改动优先保障老电视内存、高清播放、首帧、切集和缓冲。评估新增请求、解码与后台任务的触发和取消时机。区分代码推断、自动化测试和实机测量。
- 开发中先跑针对性测试，交付前按上文完成相关检查。相同代码和环境下复用有效结果。纯文档改动核对内容、路径和差异即可。
- 默认简短汇报结论、关键风险、验证结果和交付链接。日志仅摘取定位问题所需的脱敏片段。入口迁移时同步修正索引，避免写入临时分支状态。

### 常用短指令

| 用户说 | 默认处理 |
|---|---|
| 探讨一下 | 先讲用户价值、取舍和建议，默认不读代码、不修改 |
| 验证一下 | 围绕具体问题核对实现、测试或接口，说明证据与局限，默认不改代码。操作模拟器仍需明确要求 |
| 开始做吧 | 按已商定方案实现、自查、补充回归测试和文档，按上文交付测试包与 PR，等待验收 |
| 增量检查 | 从上次已审查的提交开始看差异和受影响路径。缺少可靠基线时检查完整 PR |
| 最终检查 | 对照目标分支审查完整 PR，按风险列出问题、验证缺口和合并建议，默认不修改、不合并 |
| 打个包 | 默认生成当前版本的调试测试包，注明分支和文件位置，不发布 |
| 发布吧 | 明确要求 TV 正式发布时执行上文统一发布流程 |

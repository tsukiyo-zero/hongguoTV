# 果映 TV 项目架构索引

从任务所在行找入口，再查调用方和对应测试。分支、验收、签名及发布规则见 [AGENTS.md](../AGENTS.md)。

## TV 源码

- [app](../kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp) 负责 Android 界面、遥控器、播放器和设备状态。
- [core](../kotlin-tv/core/src/main/kotlin/com/hongguotv/core) 负责内容接口、数据解析、播放资源和业务规则。
- 表中省略 `.kt`。页面衔接集中在 app 的 `MainActivity`，优先按方法名定位。

| 要查的问题 | app 入口 | 相关实现 |
|---|---|---|
| 首页、找剧、榜单 | `HomeFeedScreen`、`DiscoveryScreen`、`RankingScreen` | core 的 `ContentRepository`、`RankBrowser` |
| 顶栏焦点、返回、旧请求覆盖新页面 | `CatalogNavigation`、`MainActivity.goBack` | app 的 `PageWork` 和 core 的 `RequestScope` |
| 详情、简介、演员与角色 | `MainActivity.openDetail`、`showDetail`、`DetailSynopsis` | core 的 `ContentRepository.detail`、`Cast` |
| 历史、收藏、账户、续播 | `Library`、`AccountController`、`DetailResume` | core 的 `CloudAccount`、`Watching.kt` 中的 `ResumePlayback` |
| 首播、清晰度、解码 | `MainActivity.playEpisode`、`PlaybackSources`、`PlaybackLifecycle` | core 的 `PlaybackRoutes`、`PlaybackShapes`、`RemoteVideo` |
| 缓冲、预加载、切集 | `MainActivity.maybePrefetch`、`EpisodePrefetch`、`PrefetchSchedule` | app 的 `RelayClient`、`NextRelaySlot` 负责伴机路径 |
| 播放按键、选集、评论弹幕 | `PlaybackKeys`、`PlaybackComfortControls`、`EpisodePanel` | app 的 `TvSocial`、`DanmakuLayout` |
| 相关作品、跨季连播 | `RelatedWorksView`、`MainActivity.finishSeason` | core 的 `RelatedWorks`，另见[匹配规则](../kotlin-tv/RELATED_WORKS.md) |
| 海报、渐变、缓存 | `DetailVisual`、`ArtworkLoader`、`ArtworkCache` | app 的 `TvVisual`、`TvStyle` |
| 应用更新 | `AppUpdater`、`UpdateApkSignatures` | [更新与发布说明](../kotlin-tv/AUTO_UPDATES.md) |

## 验证与平台边界

- 在 [app 测试](../kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp) 和 [core 测试](../kotlin-tv/core/src/test/kotlin/com/hongguotv/core) 搜索对应类名。切集优先看 `PlaybackQueueTest`，遥控器看 `PlaybackKeysTest` 和 `TvUsabilityTest`。
- 在 `kotlin-tv/` 执行常规检查 `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`。调试包位于 `app/build/outputs/apk/debug/`。
- [Mac 客户端](../desktop-mac/README.md) 独立开发和发布。[伴机服务](../relay) 与 TV 客户端分开运行。根目录的 `App.tsx`、`src/` 和 `android/` 保留历史 React Native 实现。

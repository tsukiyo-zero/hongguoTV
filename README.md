# 果映 TV

为 Android 电视和电视盒子设计的非官方红果短剧客户端。支持 **Android 6.0 及以上**，用遥控器就能找剧、选集、接着看。

**[下载最新 TV 安装包](https://github.com/tsukiyo-zero/hongguoTV/releases/latest)** · [GitCode 下载](https://gitcode.com/tsukiyo-zero/hongguoTV/releases) · [遥控器操作](#遥控器操作)

## 界面预览

点击截图查看大图。

| 首页试播 | 分类找剧 | 热播榜 |
| :---: | :---: | :---: |
| [![首页试播](docs/screenshots/guoying/home.jpg)](docs/screenshots/guoying/home.jpg) | [![分类找剧](docs/screenshots/guoying/discover.jpg)](docs/screenshots/guoying/discover.jpg) | [![热播榜](docs/screenshots/guoying/ranking.jpg)](docs/screenshots/guoying/ranking.jpg) |
| **遥控器搜索** | **剧集详情** | **相关作品** |
| [![遥控器搜索](docs/screenshots/guoying/search.jpg)](docs/screenshots/guoying/search.jpg) | [![剧集详情](docs/screenshots/guoying/detail.jpg)](docs/screenshots/guoying/detail.jpg) | [![相关作品](docs/screenshots/guoying/related.jpg)](docs/screenshots/guoying/related.jpg) |
| **播放控制** | **播放选集** | **弹幕效果** |
| [![播放控制](docs/screenshots/guoying/player.jpg)](docs/screenshots/guoying/player.jpg) | [![播放选集](docs/screenshots/guoying/episodes.jpg)](docs/screenshots/guoying/episodes.jpg) | [![弹幕效果](docs/screenshots/guoying/danmaku.jpg)](docs/screenshots/guoying/danmaku.jpg) |
| **账户收藏** | **观看历史** | **账户预约** |
| [![账户收藏](docs/screenshots/guoying/favorites.jpg)](docs/screenshots/guoying/favorites.jpg) | [![观看历史](docs/screenshots/guoying/history.jpg)](docs/screenshots/guoying/history.jpg) | [![账户预约](docs/screenshots/guoying/reservations.jpg)](docs/screenshots/guoying/reservations.jpg) |
| **榜单题材筛选** | **本集评论** | **播放设置** |
| [![榜单题材筛选](docs/screenshots/guoying/filter.jpg)](docs/screenshots/guoying/filter.jpg) | [![本集评论](docs/screenshots/guoying/comments.jpg)](docs/screenshots/guoying/comments.jpg) | [![播放设置](docs/screenshots/guoying/settings.jpg)](docs/screenshots/guoying/settings.jpg) |

## 安装与更新

1. 从上方发布页下载 `.apk` 文件，传到电视或盒子上，打开并确认安装。无需另搭服务器。
2. 打开果映 TV 即可观看。想使用账户收藏、云端续播和预约时，再用手机扫码登录。[本机与账户记录的区别](docs/ACCOUNT_SYNC.md)
3. 后续在 **设置 → 应用与更新** 检查更新，下载完成后按系统提示确认安装。

如果电视上已装「红果 TV」，请单独安装「果映 TV」。两者可以共存，本机记录和登录状态不会自动迁移。

## 遥控器操作

| 播放时按键 | 操作 |
| --- | --- |
| 确认 | 暂停或继续播放 |
| ← / → | 快退或快进，默认每次 10 秒 |
| ↓ | 打开选集面板 |
| ↑ | 打开更多播放选项 |
| 返回 | 先收起面板，再退出播放 |

- **找剧**　首页按上下键切换试播作品，也可以按题材筛选，或用手机扫码输入剧名。
- **追剧**　在观看历史里筛选未看完的剧集，从上次的位置继续播放。本机收藏可以检查有没有更新集数。
- **跨季连播**　在「设置 → 播放」同时开启「自动连播」和「跨季自动连播」。能确定下一季时，当前季播完会从下一季第 1 集开始。
- **定时停止**　可以设定观看时长，也可以选择看完本集或指定集数后停止。
- **播放兼容**　电视无法解码部分剧集时，可用同一局域网内的电脑辅助转码。详见[果映伴机](relay/README.md)。

## 项目资料

[TV 构建](kotlin-tv/README.md) · [更新与发布](kotlin-tv/AUTO_UPDATES.md) · [开发指南](CONTRIBUTING.md) · [问题排查](docs/DEVELOPMENT_NOTES.md) · [Mac 客户端](desktop-mac/README.md)

本项目与红果官方无关联，部分功能可能因平台接口变化而失效。项目采用 [GPL-3.0](LICENSE) 许可证，保留原作者版权及第三方声明（[TV 客户端](kotlin-tv/NOTICE.md) · [服务端](server/vendor/NOTICE.md)）。

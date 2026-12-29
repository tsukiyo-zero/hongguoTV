# 果映 TV · 红果短剧 TV 版

为 Android 电视和电视盒子设计的非官方红果短剧客户端。支持 **Android 6.0 及以上**，用遥控器就能找剧、选集、接着看。

**[下载最新 TV 安装包](https://github.com/tsukiyo-zero/hongguoTV/releases/latest)** · [GitCode 下载](https://gitcode.com/tsukiyo-zero/hongguoTV/releases) · [遥控器操作](#遥控器操作) · [果映伴机](#果映伴机) · [常见问题](#常见问题)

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

## 核心功能

| 功能 | 使用方式 |
| --- | --- |
| 首页试播 | 按 ↑ / ↓ 换一部，切换推荐、漫剧或真人剧，也能直接续看上次的作品 |
| 搜索与筛选 | 用遥控器输入拼音或用手机输入剧名，按题材、背景、受众等条件筛选 |
| 热播榜 | 查看综合、真人剧、漫剧和 AI 剧榜单，在榜内按题材找剧 |
| [剧集详情](kotlin-tv/README.md#剧集详情) | 渐变背景优先取海报边缘色，选集区显示续播位置，左右切换选集和相关作品。有资料时可浏览真人剧演员及参演作品，或查看漫剧角色图鉴，角色简介默认收起，确认展开或收起，左右切换角色，返回直接离开详情页。从参演作品返回时优先定位到原作品。演员作品中的「当前剧集」可直接回到选集。「完整简介」按确认展开或收起，按返回直接离开详情页。账户收藏和本机收藏分别显示，加入和取消账户收藏均无需二次确认 |
| 多季追剧 | 支持[跨季连播](#常见问题)。末集播完后可查看匹配的下一季或预约待上线作品。想换剧时，选择「看看其他剧」浏览最多三部推荐，确认后先看详情 |
| 收藏与续播 | 检查本机收藏是否有新集，在观看历史里筛选未看完的剧集 |
| 播放与弹幕 | 优先获取完整清晰度档位，连续失败时短暂优先使用可用备用源。调整清晰度、倍速和画面模式，设置弹幕，阅读本集评论和整剧剧评。弹幕与评论共用 53 个内置表情，未知标签保留原文。Debug 和 Release 包均提供[画质诊断](kotlin-tv/README.md#画质诊断) |
| 定时停止 | 设定观看时长，或在本集结束、看完指定集数后停止播放 |
| 兼容播放 | 部分剧集无法在电视上解码时，可借助[果映伴机](#果映伴机)转码 |

## 安装与更新

1. 从上方发布页下载 `.apk` 文件，传到电视或盒子上，打开并确认安装。无需另搭服务器。
2. 打开果映 TV 即可观看。需要云端记录时，进入「设置 → 账户」，用手机红果 App 扫码确认登录。
3. 后续在 **设置 → 应用与更新** 检查更新，下载完成后按系统提示确认安装。

## 遥控器操作

| 播放时按键 | 操作 |
| --- | --- |
| 短按确认 | 暂停或继续播放 |
| 正片播放时长按确认 | 临时快放，默认 2×，松开恢复。键盘回车会合并短间隔连发 |
| 播放进度条 | 橙色表示实际播放进度，白色短线标记拖动目标。正片在内存预算内尽量缓冲到片尾，最多向前约 5 分钟，并尽量保留最近 60 秒供快退（低内存或小堆设备 15 秒）。浅灰条和缓冲提示显示当前位置往后连续可播放的范围，跳出该范围后可能暂时没有浅灰条。 |
| ← / → | 短按按设置步长快退或快进，默认 10 秒。松键立即更新目标时间，短按优先显示缓存图，缓冲充足时可直接获取目标缩略图，无需先长按，停按约 200 毫秒后统一跳转。按住约 400 毫秒从当前位置逐步加速，到达片头或片尾后保持控制栏可见，松开定位，按返回取消。无图也能按时间拖动 |
| ↓ | 打开选集面板 |
| ↑ | 打开更多播放选项 |
| 返回 | 先收起面板，再退出播放 |

播放中调整倍速和画面模式会在本机按剧记忆，可选「跟随全局」。误入较早集数后，在前 15 秒内退出会保留原续播位置。[播放操作说明](kotlin-tv/README.md#播放操作与续播保护)

## 账号与数据同步

可用红果 App 扫码登录，也可在「设置 → 账户」选择手机号和验证码登录。短信入口按手机端列表提供 [14 个国家和地区](kotlin-tv/README.md#短信登录)，各地区实际收码和登录情况仍待验证。调试包可在发码后打开 「查看脱敏诊断」（D2），请只分享诊断页截图。

| 功能 | 未登录 | 已登录 |
| --- | :---: | :---: |
| 搜索、播放、本机收藏与本机历史 | 支持 | 支持 |
| 账户收藏、账户历史与云端续播 | — | 支持 |
| 账户预约 | — | 支持 |

想接着电视上的进度看，选「观看历史 → 本机历史」。想从账号记录的位置继续，选「账户历史」。两套记录分开保存，退出账号会保留本机记录。

电视会尝试上传播放进度，手机和电视之间的进度可能有差异。

## 果映伴机

**正常播放无需安装。** 如果电视或盒子不支持某些剧集的视频编码，可以让同一局域网内的电脑把视频转成电视能播放的 H.264 格式。

伴机由上游 **WingkySky** 维护和发布。[下载伴机](https://github.com/WingkySky/hongguoTV/releases/tag/relay-stable) · [上游使用说明](https://github.com/WingkySky/hongguoTV/blob/main/relay/README.md)

1. **电脑端**　macOS 下载 `.dmg`，Windows 下载 `.msi`。安装并启动果映伴机，从菜单栏或系统托盘查看地址和令牌。
2. **电视端**　播放时按 ↑，进入「播放设置 → 伴机代解码」，打开开关。
3. **连接**　选择「搜索伴机」，找到电脑后填入令牌。也可选「扫码输入」，用手机填写地址和令牌。
4. **确认**　选择「测试连接」，成功后保存。之后遇到支持转码的剧集时，电视会按需调用伴机。

转码期间请保持电脑和伴机运行。播放是否流畅取决于电脑性能和局域网状况。

## 常见问题

<details>
<summary>为什么开了自动连播，播完一季还是停了？</summary>

在「设置 → 播放」同时开启「自动连播」和「跨季自动连播」。只有能确定同系列的下一季且已上线时，才会从下一季第 1 集开始播放。

</details>

<details>
<summary>怎样用手机输入剧名？</summary>

在电视「找剧」页选择「手机输入」，用同一局域网内的手机扫描屏幕上的二维码，输入剧名并提交。

</details>

<details>
<summary>电视搜索不到伴机怎么办？</summary>

确认电脑已启动伴机，且电视和电脑在同一局域网。若仍搜不到，可手动填写电脑上显示的地址和令牌，再选「测试连接」。

</details>

<details>
<summary>安装过「红果 TV」，可以直接覆盖升级吗？</summary>

请单独安装「果映 TV」。两者可以共存，本机记录和登录状态不会自动迁移。以后可在果映 TV 内检查更新。

</details>

---

<details>
<summary>开发者文档</summary>

[TV 构建环境](kotlin-tv/README.md#构建环境) · [贡献指南](CONTRIBUTING.md) · [应用内更新与发布](kotlin-tv/AUTO_UPDATES.md)

</details>

## 许可证与声明

本项目与红果官方无关联，部分功能可能因平台接口变化而失效。

项目采用 [GPL-3.0](LICENSE) 许可证，保留原作者版权及第三方声明（[TV 客户端](kotlin-tv/NOTICE.md) · [历史服务端](server/vendor/NOTICE.md)）。

[独立电视解码诊断包](kotlin-tv/README.md#电视解码诊断包)支持系统和软件解码连续对比、疑似花屏统计及 1080P 同播。普通安装包不包含该页面和测试素材。

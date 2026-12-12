# Shadow Media

一个私有库优先、用户自带源的 Android 全媒介客户端，整合影视、直播、小说、音乐、漫画与听书。
它保留原生播放、封面墙和刷片体验，并为图书服务、网络存储与本地文件建立专用阅读和音频入口。项目不登录网盘、不刮削媒体，
也不会预置或分发公开内容源。

支持 Emby 原生播放，也可从独立网络媒体库、MDC 或自行导入的片源开始观看。刷片支持随机、未看、收藏和跳过已刷影片，普通视频支持以半秒为单位调整字幕时间。
漫画支持条漫、双页右开与自动裁白边。通勤听和 Android Auto 的「Shadow 小说朗读」入口可从已保存的阅读位置继续。

当前开发分支采用右上角模块切换：**影视 / 小说 / 音乐 / 漫画 / 听书 / 直播**，底部导航随模块实际功能变化，每个模块都有独立设置页；继续记录仅显示当前模块内容。
小说提供书架、书城、发现、书源；音乐、漫画和听书各有两个入口；直播保留单一频道页。
阅读支持 EPUB/TXT、PDF 基础翻页、CBZ/ZIP 与图片目录；听书使用独立后台音频服务；来源支持 OPDS、Komga 和
Audiobookshelf，多 Emby 与已导入书库可渐进搜索和继续翻页。界面采用黑白灰层次，
提供深色、浅色与跟随系统选项。新增体验尚待真机验收，不等同于已经发布的新版本。
设计参考、菜单分工与验证范围见 [模块导航与黑白界面](docs/MODULE_NAVIGATION_2026_10_28.md)。

Shadow Novel 提供原生书城、书单、排行榜、作家、个人书架与历史，使用 Legado 原生排版按需获取章节阅读，
支持离线位置和进度冲突选择。追更动态、阅读日历、手记与片库版本续播见[小说与片库体验](docs/NOVEL_AND_MDC_2026_12_12.md)。接入与验收范围见 [Novel 原生接入](docs/SHADOW_NOVEL_INTEGRATION.md)。
书城、榜单和阅读交互说明见 [小说原生体验](docs/NOVEL_NATIVE_EXPERIENCE.md)。
新版书架筛选、封面网格与全书目录检索见 [Novel 接口与书库体验](docs/NOVEL_LIBRARY_ADAPTATION_2026_10_22.md)。
在线搜索、原生预览、书源分组、订阅与文件工具见 [Novel 客户端适配](docs/NOVEL_CLIENT_ADAPTATION_2026_10_23.md)。
阅读中换源、自动预取和本机全本/范围下载见 [阅读与缓存](docs/NOVEL_READING_CACHE_2026_10_24.md)。
阅读手势、菜单稳定性与排版设置见 [阅读交互与排版](docs/NATIVE_READING_INTERACTIONS_2026_10_24.md)。
顶部换源、固定续搜、全局替换净化及书城删除恢复见 [阅读与管理优化](docs/READING_INTERACTIONS_2026_11_07.md)。
书架书城的固定批量操作、直接删除、书源删除及栏目和榜单查找见 [批量操作与发现优化](docs/BULK_AND_SOURCE_DISCOVERY_2026_11_09.md)。
书架排序记忆、三列布局、来源发现及换源排版稳定性见 [书架与发现细节](docs/LIBRARY_DISCOVERY_POLISH_2026_11_07.md)。
状态栏、章节切换、目录滚动、深羊皮纸与页面连续性见 [Novel 阅读体验优化](docs/NOVEL_READING_POLISH_2026_11_02.md)。

接入方法、支持范围及未完成项见 [全媒介实施说明](docs/MULTIMEDIA_IMPLEMENTATION.md)。
后续设计与本轮队列恢复、进度隔离改动见 [vNext 补充研究](docs/VNEXT_RESEARCH_2026_09_10.md)。

```text
选择或添加多个 Emby 登录
  → 媒体中心：继续观看 / 最近新增 / 我的收藏
  → 媒体库：服务端分页封面墙 / 搜索 / 筛选 / 排序 / 剧集详情
  → 从封面墙进入播放，或分批读取媒体库视频进入 VerticalPager Feed
  → 请求 PlaybackInfo
  → Direct Play / DirectStream / 302，失败后回退 HLS 转码
  → 普通媒体由 Media3 播放，ISO 由内置 libmpv 光盘引擎播放
  → Playing / Progress / Stopped 回写

用户自带 TVBox JSON / M3U / TXT
  → HTTPS/局域网 HTTP 策略与 2 MiB 上限检查
  → 支持 URL 或系统文件选择器导入
  → 兼容 JSONC 注释、伪装 Content-Type 与多仓 urls 目录
  → 自动限时展开 lives 二级 M3U/TXT，失效子源不阻塞整体导入
  → 配置正文使用 Android Keystore + AES-GCM 加密保存
  → M3U/TXT 解析为视频列表并由独立 Media3 播放
  → TVBox JSON 读取站点、直播和运行时需求等元数据
  → 未知 JAR / QuickJS / Python / WebView 代码绝不在主进程执行

统一发现
  → Emby、直播频道和安全 HTTP CMS 站点注册为 MediaProvider
  → 聚合搜索允许单个 Provider 失败，结果按标题相关性和评分排序
  → 统一详情、选集、线路与播放解析
```

MDC 作品目录、影视仓跨站找片、播放失败换线和手机电视接力的接入说明见 [MDC 接入说明](docs/MDC_INTEGRATION.md)。

## 已包含

- Kotlin 2.2、Jetpack Compose、Media3 1.11 和 OkHttp 的多模块 Android 工程；
- Emby 用户登录、媒体库、视频列表、`PlaybackInfo` 和播放状态上报接口；
- 多 Emby 服务器/用户管理：加密保存、快速切换和单独移除登录；
- 可完全不登录 Emby：直接添加多个 OpenList、WebDAV 或 SMB2/SMB3 媒体库并独立浏览、搜索和播放；
- 媒体中心首页：继续观看、最近新增、我的收藏和媒体库/影视仓入口；
- 统一发现页：跨 Emby、直播和已导入 HTTP CMS Provider 搜索，展示源级故障而不中断其余结果；
- Android TV 启动入口与 D-pad 焦点反馈；遥控器支持 Feed 切换、10 秒 Seek 和播放/暂停；
- 离开播放页自动进入画中画，详情页可分享 `shadowmedia://` 接力链接到已配置相同 Provider 的设备；
- 加密服务连接中心：MoviePilot/Seerr 健康检查与管理入口、Seerr 想看请求、Tunarr/Dispatcharr
  M3U/XMLTV 导入直播中心；
- Emby 封面墙：每页 60 条的服务端分页、库内搜索、已看/未看/续播/收藏筛选、名称/日期/评分/
  随机排序；
- 在电视剧与合集详情选集后，Emby 在线视频、下载副本和内置光盘播放均可顺播，末集结束后停播。
- 收藏状态直接写回 Emby，海报缓存键随服务器、媒体 ID、图片 Tag 和尺寸自然失效；
- 影视仓视频源：从 URL 或本地文件导入 TVBox JSON/JSONC、多仓目录、M3U 和 TXT，并安全展开
  `lives` 中最多 8 个二级列表；M3U/TXT 支持分组、相对地址、
  `tvg-logo` 以及受限的 User-Agent/Referer/Origin 播放头；
- 外部视频列表与 Media3 播放页使用无 Cookie、无 Emby 拦截器的独立 OkHttp 客户端，不向外部地址
  发送 Emby Token，也不把外部播放进度回写 Emby；
- 网络媒体库读取 Kodi/Jellyfin/Emby 风格 NFO、同目录 poster/folder 图片和 STRM，播放历史与续播位置
  保存在本地；SMB 使用随机读取数据源，WebDAV 支持 Range，OpenList 使用稳定 `/d/` 入口刷新后端 302；
- 按服务器、用户、媒体库和筛选条件保存当前页顺序与刷片位置。
- 刷片在起播后才标记已刷，接近末尾自动加载下一页。追加失败时可在末页重试。
- 全屏垂直刷片 Feed：从任意条目进入，上下滑动时按需解析并切换播放器；
- Media3 Material 3 原生播放器与续播位置恢复；
- Emby 只返回媒体源能力、不返回 `DirectStreamUrl` 时构造标准静态流地址，直连失败再回退转码；
- 循环播放、系统音频焦点、拔出耳机暂停、后台暂停与前台恢复；
- 播放地址重新解析，以及不包含 Token 的播放诊断信息；
- 播放候选全部失败时自动刷新一次 `PlaybackInfo`，并从失败位置继续；
- 每个 Emby MediaSource 优先采用反代在 PlaybackInfo 中通告的地址，内网绝对播放路由自动重建到
  当前 origin；标准静态流仅作回退，多版本使用实际 `MediaSourceId` 上报；
- OpenList/115 冷缓存 302 采用更长解析窗口、每 host 受控并发和临时 CDN 失败后回源获取新签名；
- 播放诊断展示最终跳转 host、HTTP 状态、跳转次数、尝试次数和响应头耗时，不显示完整 URL；
- 持久化播放进度 Outbox：网络失败后保留并在该服务器下次连接时补报；
- ISO/DVD/Blu-ray 镜像由内置 libmpv + libbluray/libdvdnav 光盘引擎直接读取，支持应用内续播、
  拖动、章节、音轨/字幕切换和 Emby 进度同步；
- ISO 远程读取采用严格 HTTP Range、容量受控的内存分页缓存和 302 后逐跳凭据隔离；VLC 仅保留
  为显式兜底；
- 直连 OpenList/WebDAV 的 ISO 复用严格 HTTP Range，SMB ISO 则通过不暴露凭据的随机读桥接到
  同一套 libmpv 光盘引擎；
- 独立可拖动进度条；转码链路通过 `StartTimeTicks` 实现服务端 Seek；
- 列表和 Feed 均支持经二次确认后从 Emby 媒体库及服务器文件系统永久删除条目；
- 精确 origin 鉴权隔离：Emby Token 不会跟随 302 请求发送到第三方 CDN；
- Android Keystore + AES-GCM 加密保存多账号会话 Token，并兼容旧版单账号数据迁移；
- HTTPS 默认策略，以及用户明确确认后的局域网 HTTP；
- 核心 URL、时间单位和请求头安全策略单元测试。
- 统一 `MediaProvider`、跨源 `MediaKey`、统一详情/分页/播放请求模型与运行时能力声明；
- Room 2.8 本地状态库：历史、收藏、搜索、播放指标、线路健康、媒体时刻、用户档案与功能开关；
- 普通视频音轨与内嵌字幕循环选择、MediaSession 元数据和应用内画中画入口；
- 播放首帧、缓冲、候选链和失败原因自动写入本地遥测，并聚合线路健康度；
- 首页生成基于续播、收藏、已看状态和评分的可解释推荐，不上传个人观看数据；
- 普通视频与 ISO 都可保存媒体时刻、标记片头/片尾并在命中片段时一键跳过；
- 媒体记忆页统一展示可续播时刻、当前片段地图、首帧/缓冲/失败统计和线路健康度，并可导出不含
  地址、片名、Token 或完整线路标识的脱敏诊断；
- 可关闭的功能控制台，以及统一的灰阶表面层次和 Material Icons 视觉系统；
- 界面沿用 Material Icons，采用黑白灰主色、细分隔线及克制的语义色阶；阅读纸色独立设置；

本机视频、文件夹与单条链接入口位于「影视 → 媒体库 → 本机视频」。普通视频新增播放手势、
外挂字幕显示与选择、睡眠定时和控制锁定；网络媒体库支持局域网服务发现。
功能核对、权限范围与真机验收见 [视频播放器功能](docs/VIDEO_PLAYER_FEATURES.md)。
普通视频新增有限重试、断网等待恢复和原位重试，近期参考项目与实现取舍见
[播放可靠性研究与方案](docs/RESEARCH_AND_PLAYBACK_RECOVERY_2026_10_15.md)。
本轮还加入继续观看与下一集、混合库目录、本机视频队列、解码器与字幕偏好、直播线路健康切换，
以及带进度和通知控制的 DLNA 投屏；使用范围与验证见上述方案和
[设备验收记录](docs/VIDEO_COMPLETION_ACCEPTANCE_2026_10_15.md)。

## 工程结构

```text
app/             应用入口、手动依赖注入、端到端验证 UI
core/model/      与 Android 无关的领域模型
core/provider/   统一媒体 Provider 协议与注册表
core/database/   Room 本地状态、Paging 数据源和播放质量数据
core/network/    Emby、OpenList、WebDAV、SMB、NFO/STRM 与 Keystore 凭据存储
core/playback/   Media3、libmpv ISO 引擎、302 请求头隔离、回退与播放上报
core/library/    本地书库、出版物安全、图书协议、资源获取与进度写入
experience/audio/   MediaSessionService、听书队列与按需资源解析
experience/reading/ Legado 原生 TXT/Novel、Readium EPUB、离线朗读与漫画/PDF
docs/            架构决策、播放安全与迭代路线
```

## 本地运行

要求 JDK 17、Android SDK 36 和 Build Tools 35.0.0：

```bash
./gradlew test
./gradlew assembleDebug
```

打开应用后输入自己的 Emby 地址和用户凭据。仓库不包含真实服务地址、Token 或签名材料。
应用包名统一使用 `com.shadow.media`，与服务域名分开；服务地址在应用内配置，部署环境与凭据只保存在仓库外或被 Git 忽略的本地配置中。

也可以在登录页选择“打开 OpenList / WebDAV / SMB”，完全跳过 Emby。OpenList 填站点根地址，
WebDAV 填完整 DAV 根地址，SMB 填主机和共享名；配置细节见 [网络媒体库](docs/NETWORK_LIBRARIES.md)。
HTTP 只应在受信任局域网内临时启用。

ISO 是光盘镜像而不是普通视频容器。Emby Server 不支持 ISO 转码，Media3 也不能解析光盘结构，
所以 ISO 页面使用内置的 GPL-3.0 libmpv 光盘后端，通过 libbluray/libdvdnav 对 Emby/MediaWarp/
115 返回的远程镜像执行随机 Range 读取。当前自动选择最长标题，支持 DVD 与无 DRM 的 Blu-ray；
加密商业光盘、BD-J 菜单、完整菜单导航和 x86/x86_64 设备不在支持范围。详见
[ISO 播放说明](docs/ISO_PLAYBACK.md)。

## 安装包

本地执行 `./gradlew assembleDebug` 会生成一个使用 Android Debug Key 签名、可直接安装测试的
`app/build/outputs/apk/debug/app-debug.apk`。正式发布前需要配置项目专用签名，仓库不会保存私钥。

删除功能调用 Emby 的文件删除接口，不是仅从 Feed 隐藏。执行前务必确认服务端备份和 Emby
用户的删除权限。

## 外部源边界

当前影视仓页面已能导入并播放用户自带 M3U/TXT，也能从 TVBox JSON/多仓目录自动提取直播列表，
直播中心会合并同名频道线路，提供搜索、分组、收藏和线路切换，并在订阅提供 XMLTV 时展示当前/
下一节目、直播进度及标准 catch-up 回看入口。EPG 会缓存到 Room，网络更新失败时仍可使用有效缓存。
但还不是完整 CatVod 执行器。TVBox JSON 中的
远程 HTTP API、统一搜索和换源会逐步接入统一 Provider；需要 JAR、QuickJS 或 Python 的站点只会标记为“需要隔离
运行时”，不会在包含 Emby Token 的主应用进程内执行。完整边界见
[媒体中心与外部源](docs/MEDIA_HUB.md)。

跨设备进度与设备接力见[播放与续读改进](docs/PLAYBACK_AND_RESUME_2026_12_12.md)。
离线顺播、刷片预载、音频队列和朗读续读见[连续播放、缓存与大歌单](docs/PLAYBACK_AND_CACHE_2026_12_12.md)。
电视遥控与无凭据接力协议见 [Android TV 与播放接力](docs/TV_AND_HANDOFF.md)。
外部服务能力与凭据边界见 [服务连接](docs/INTEGRATIONS.md)。
媒体时刻、用户片段与脱敏统计见 [媒体记忆与洞察](docs/MEMORY_AND_INSIGHTS.md)。

小说连接支持系统浏览器统一账号登录、凭据自动续期与退出，使用说明见[小说 OIDC 登录](docs/NOVEL_OIDC.md)。

本项目整体以 GPL-3.0 发布。详见 [架构说明](docs/ARCHITECTURE.md)、
[全媒介实施说明](docs/MULTIMEDIA_IMPLEMENTATION.md)、
[ISO 播放说明](docs/ISO_PLAYBACK.md)、[第三方来源](third_party/webhtv-mpv/NOTICE.md)、
[参考实现与取舍](docs/REFERENCES.md) 与 [路线图](docs/ROADMAP.md)。

- [vNext 实现与验收账本](docs/VNEXT_IMPLEMENTATION_STATUS.md)
- [性能工程与发布检查](docs/PERFORMANCE_AND_RELEASE.md)
- [原生阅读换章等待优化](docs/CHAPTER_TRANSITIONS_2026_11_08.md)
- [来源扩展与音质评估](docs/SOURCE_AND_AUDIO_EVALUATION.md)
- [音频队列隔离与睡眠定时](docs/AUDIO_QUEUE_RELIABILITY_2026_10_28.md)

# 媒体中心与外部源

## 当前实现

`1.1.1` 在原有“媒体库列表 → Feed”基础上提供相互隔离的媒体入口：

```text
媒体中心
├── Emby 首页：继续观看 / 最近新增 / 我的收藏
├── 媒体库：分页封面墙 / 搜索 / 筛选 / 排序 / 剧集详情
├── 刷片：分批加载可播放视频，记录当前页顺序与播放位置
├── 网络媒体库：OpenList / WebDAV / SMB、NFO、海报与 STRM
└── 影视仓：URL/本地文件导入、视频列表与隔离播放
```

封面墙每次向 Emby 请求 60 条，继续滚动时使用 `StartIndex` 加载下一页。搜索、收藏、已看、未看、
续播和排序全部委托 Emby `/Users/{userId}/Items`，客户端不复制一套媒体数据库。电视媒体库首先展示
Series，进入详情后再读取 Episode；电影和家庭视频可直接进入播放器。

## 影视仓安全子集

当前接受：

- TVBox/FongMi 风格 JSON；
- 带 `//` 或 `/* */` 注释的 JSONC，以及顶层 `urls` 多仓目录；
- M3U；
- 包含 `#genre#` 的 TVBox TXT 直播列表。
- XMLTV 节目单、节目进度、当前/下一节目与标准 catch-up 回看。
- 同名频道多线路合并、线路切换、频道分组、搜索与本地收藏。

导入器只读取最多 2 MiB 的配置正文，远程地址要求 HTTPS；局域网 HTTP 必须由用户明确允许。
HTTPS 重定向不得降级为 HTTP。URL 与配置正文均使用 Android Keystore + AES-GCM 加密保存，本地
文件通过系统文件选择器读取后不依赖持续文件权限。旧版只保存摘要的订阅会提示重新导入。

网络正文采用真正的限长流式读取，短响应不会因未达到 2 MiB 上限而触发 EOF。TVBox 配置中的
`lives` 与多仓目录引用会并发限时展开，单个失效、超时或格式不兼容的二级源不会导致整个导入失败；
每组最多读取 8 个二级入口，拒绝 loopback 地址、HTTPS 降级重定向、图片、HTML 落地页和专用加密正文。
多仓目录的每个子配置只请求一次，直播线路和点播站点取自同一份响应。返回直播页面会复用同一版本订阅已经分组的频道。统一发现按请求页大小返回频道，翻页从下一个符合条件的频道开始。

M3U 与 TXT 会转换为最多 5000 个标准视频条目，支持 `#EXTINF`、`group-title`、`tvg-logo`、
TVBox `#genre#` 分组、相对播放地址，以及播放地址 `|` 后的 User-Agent/Referer/Origin。点击条目后
使用独立 Media3 + OkHttp 播放链路；该客户端没有 Emby 拦截器、Cookie Jar、会话存储或进度上报，
因此不会向视频源或跳转 CDN 泄露 Emby 凭据。

`api` 为 HTTP(S) 的站点会计入远程 API；其他站点标记为“需要隔离运行时”。当前不会执行：

- 动态 JAR / DexClassLoader；
- QuickJS；
- Python / Chaquopy；
- WebView 嗅探；
- 配置中的解析器、代理、Hosts 或任意脚本。

## 直播节目单与回看

- 从直播首页进入订阅后，按频道、分组或节目名称查找。节目搜索保留当前分组和收藏条件。一个频道有多次播出时，优先提示正在播出或即将播出的场次，也能查看全部日期的匹配结果。
- 在频道卡片选择线路后，点「节目单」按本地日期浏览。点节目介绍可展开，点「回到当前」返回直播时段。频道卡片与节目单每分钟刷新进度，按开始时间包含、结束时间排除来判定直播状态。播放返回保留节目单搜索与日期。
- 点刷新按钮可手动同步。按订阅和频道标识隔离节目。某个节目源失败时，其他频道照常更新，失败的频道沿用时间范围内的本机记录。窗口为过去七天至未来十四天，实际内容取决于订阅。
- 每次刷新最多同时读取两个 XMLTV 地址。解析时先筛选订阅频道，无关节目不占每份节目单的十万条限额。同一频道同一时刻的节目按订阅顺序取第一条。新节目单只覆盖部分日期时，保留覆盖范围之前的回看与之后的预告。数据库仅替换发生变化的频道，同时清理失效频道和过期记录。
- XMLTV 支持精确到分钟或秒的时间，省略时区时采用 UTC。对缺失结束时间的节目，只使用同一频道十二小时内的下一档开始时间推算。找不到相邻节目、明确提供的时间损坏或时段无效时跳过该条。
- 回看只向已结束、仍在所选线路回看期限内且模板可解析的节目开放。支持完整地址、追加查询参数、`shift` 和旧式 `timeshift`。保留已有查询参数，分别计算节目起止、当前时间、时长和偏移。支持 `{duration:60}` 与 `{offset:60}` 等正整数单位换算。兼容历史模板，`{timestamp}` 指节目开始，`${timestamp}` 和 `{lutc}` 指当前时间。
- 回看不启用远程解析脚本或录制服务。没有回看模板、回看已过期或地址不可用时仍可看节目表。实际可播放性以订阅服务为准。

按天浏览和刷新参考 [LiteTV](https://github.com/hertn/LiteTV)，节目名检索参考 [StreamVault](https://github.com/Davidona/StreamVault-IPTV)，频道与回看入口对照 [IPTVnator](https://github.com/4gray/iptvnator)。时间边界依据 [XMLTV 格式定义](https://github.com/XMLTV/xmltv/blob/master/xmltv.dtd)，模板对照 [Kodi IPTV Simple](https://github.com/kodi-pvr/pvr.iptvsimple#catchup-format-specifiers)。只采用适用于本地订阅的交互和格式约定。

## 后续 Provider 边界

下一阶段在现有直播 Provider 上继续实现不执行代码的声明式 Provider：

```text
ExternalSourceSubscription
        │
        ├── DeclarativeHttpProvider ── 分类 / 搜索 / 详情 / resolve
        └── LivePlaylistProvider ───── M3U / TXT（已实现）/ XMLTV
```

需要完整 CatVod 兼容时，运行时必须位于独立 APK 或 NAS 服务中。主应用只接收标准化的 home、search、
detail 和 resolve 结果；运行时永远拿不到 Emby Token、用户密码、会话存储或播放进度数据库。

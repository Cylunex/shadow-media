# 从书架回看到片库续播

对照 [Shadow Novel 的书库与阅读界面](https://github.com/Cylunex/shadow-novel/blob/e82b97d/docs/library-interface-2026-12.md) 和 [Shadow MDC 移动接口](https://github.com/Cylunex/shadow-mdc/blob/99da972/src/shadow_mdc/media_api.py)。本轮沿用已有连接、进度同步和播放器，未增加数据库表。

## 书城、书架与作品

- 书城并行加载推荐、主题书单和最近阅读。推荐请求失败时仍可查看最近阅读。最近六条历史中可读的书支持横向切换，进度以当前章为准。阅读历史保留完整列表。
- 真实封面优先。缺图或图片加载失败时，用书名的 Unicode 码点选取本地插画。十二张 WebP 原图来自 [Shadow Novel 自制插画](https://github.com/Cylunex/shadow-novel/tree/e82b97d/app/web/art)，选图顺序与 [Web 封面算法](https://github.com/Cylunex/shadow-novel/blob/e82b97d/app/web/js/cover.js) 一致。短中文书名可竖排，列表仍保留可访问的书名和作者。
- 书架按实际返回行数翻页，再按作品 ID 去重。追加时复用筛选统计。已经加载多页时，从阅读器返回保留列表，手动刷新可重新取第一页。
- 作品简介下预览五条目录记录，优先定位本机待同步进度所在的版本。切换版本后不会把其他版本的同名章节标为当前章。完整目录支持回到当前、检索、翻页、缓存和下载。换源、日历、手记、本机摘录和编辑等操作收在更多菜单。
- 正文底部同排放置上一章、目录、排版、听读、更多和下一章。回到章首后可从跳转记录返回。

## 追更动态、日历与手记

| 入口 | 读取范围 | 行为与边界 |
| --- | --- | --- |
| 追更动态 | `GET /me/updates` | 按全部、有新章、需处理分别筛选。只有同时取得确定的版本和首个新章 ID 才提供跳转。检查更新只提交对应绑定，查询任务中断时优先继续查询已收到的任务编号。 |
| 阅读日历 | `GET /me/reading-calendar` | 按北京时间展示服务端成功保存进度的日期。可按月、日、关键词和单书查看。月度统计不推算阅读时长或读完章数。 |
| 阅读手记 | `GET /me/reading` | 支持笔记、书签、短评、喜欢与不感兴趣。笔记与评价各自分页，全部视图按两者较大的页数翻页。剧透默认收起。 |
| 导出 Markdown | `GET /me/reading/export.md` | 把已应用的类型、作品和关键词传给服务，省略分页，流式写入用户选择的文件。保留本机书签与摘录的单独入口。 |

以上路径均相对于 `/api/v1`。这些个人记录只在页面内存中展示，不写入目录响应缓存。导出仅包含服务端手记，不会自动上传本机摘录。旧服务缺少相应接口时显示更新提示，本机摘录仍可进入。

日历使用当前作品、版本、章节与保存时间查询 `/works/{id}/open`。核对服务返回的 `saved_position`、时间和章节后，用校验过的本机阅读包或按需获取的章节恢复位置。手记有原文位置时也能打开回看。恢复顺序沿用原生阅读器的正文散列、字符锚点和章内比例。

回看范围是所选章节。滚动、选中段落、关闭预览均不改进度。「返回原进度」沿用正常续读。「从此处续读」才把选择写入进度和同步队列。打开期间若本机记录或阅读包已更换，拒绝覆盖。历史回执里的旧版本号不会替代进度同步的比较基线。服务端契约见 [阅读日历](https://github.com/Cylunex/shadow-novel/blob/e82b97d/docs/reading-calendar-and-cache.md) 和 [追更与手记](https://github.com/Cylunex/shadow-novel/blob/e82b97d/docs/updates-and-journal-2026-12.md)。

## MDC 片库、详情与投屏

- 海报和列表可切换。作品、演员与片单分别保留导航位置。返回同一查询沿用已经加载的条目和游标，切换连接隔离记录。随机排序翻页沿用原种子，「换一批」才更换种子。游标过期从第一页重取，一般网络错误可用原游标重试。
- 片库可组合可用性、想看状态、标签包含和排除、分类、年份、时长与资料缺项。演员独立检索、排序、分页。点常合作演员限定共同出演，追加演员的搜索结果也可翻页。片单列表先取摘要，打开后按服务端顺序读取成员。
- 作品详情可放大封面、复制番号、按演员或同类作品跳转。默认播放优先使用已匹配的 Emby。在线历史按连接、作品、版本匹配，支持续播、从头播放及分享接力。原版本不可用时重新选线，其他版本使用各自的记录。
- [MDC 的播放解析修复](https://github.com/Cylunex/shadow-mdc/commit/99da972) 让探测通过及跳过探测的线路均保留版本、来源和媒体类型。旧服务若只返回无版本线路，客户端提示更新服务。旧服务仍可按原顺序浏览片单，新服务的编辑与分页能力见下文。
- 投屏使用原始来源和条目标识获取远端时间。切回本机只消费一次返回位置，避免暂停的手机覆盖电视进度。外部无后缀 HLS 优先使用明确媒体类型。代理只为声明为播放列表且响应类型泛化的根资源纠正类型，不改变分片或明确标注的其他格式。

## 跨端续读和追更任务

- 书架、历史、书城和作品详情比较云端修订号与本机记录。待同步或存在冲突时优先显示本机位置，点击当前章保留字符锚点。已损坏的待同步章节按原版本与章节重新下载，不采用云端另一章的进度或修订号。离线且缺少对应章节时可以在目录选择本机已有章节。
- 服务端在当前绑定的目录检查尚未结束时返回 `active_job_id`。再次进入追更动态可点「查看检查结果」查询同一任务，旧服仍可在当前页面保留已取得的任务编号。
- 书架首次加载前恢复上次排序。书城「最近阅读」将本机和服务端的记录按实际阅读时间合并，同一本书只出现一次，最多显示六本。
- 「阅读历史」默认视图单列本机仍能打开的待同步作品，最多三十本。服务端不可用或返回缓存时，也补上已同步的本机记录。仅下载、预取、没有实际阅读的书不会出现。切换账号后只查当前账号的章节和位置。
- 翻页出现同一作品后移除重复的本机卡片。筛选、搜索、其他排序和批量管理沿用服务端列表，页码、总数与选择范围保持一致。

## 片单和版本选择

- 支持 `playlist_pages_v1` 的服务可以在「我的片单」新建手选片单，从作品详情点「加入片单」勾选或移出。筛选结果旁点「保存为动态片单」，保留搜索、排序、随机种子和筛选条件。
- 统一账号用户可在「我的片单」填入网页端片单标识，切换时清空已有片单页面数据。切换片单空间不改变登录凭证和播放接力身份。手动连接仍从连接编辑页设置。
- 成员按每页 48 部读取，可在片单内搜索或切换海报、列表。片单被另一端编辑时，续页冲突会刷新首屏。网络异常保留上一页和重试位置。动态片单的作品变化以刷新后结果为准。
- 从作品库、演员作品或片单进入详情，可以点左右箭头逐部浏览，点序号预览已加载作品。浏览顺序沿用筛选与随机种子，末项按需取下一页。游标或片单修订过期时保留当前详情，提示返回更新后的列表。
- 评分同时显示来源满分。在线续播、接力及地址失效重取时指定原版本，旧版服务返回多条线路时仍核对标识。相同标签且无稳定标识的线路在签名变更后可能需要重新选择。单条外挂字幕失败时只移除对应字幕，保留进度和其它轨道。

## 音乐歌单

- 加入歌曲时可以检索歌单，未找到合适的歌单可直接新建并加入。编辑列表按需读取，保留来源失效的条目，便于单独移除。
- 同一首歌多次加入时按具体条目移动。支持上移、下移和指定位置。移动区间在一次事务中更新，不必读取全量歌曲或重新写入整张歌单。
- 点歌单标题旁的搜索图标，可按歌名、艺人或专辑跳转。上下箭头循环定位匹配项，重复歌曲按各自的条目标识高亮，移动时保留原始序号的含义。分页列表的长度和键取自同一快照，避免删除最后一项后读取旧位置。
- 回归用一个含重复歌曲与已失效来源的 601 项歌单，直接在 Room 驱动的编辑界面搜索、跳至末尾、删除、再将第 40 项移动至第 2 项。测试核对自动刷新后的可见顺序和数据库中的条目标识。

## 对照项目与验证范围

[Book Tracker](https://github.com/ankile/book-tracker/blob/master/README.md#L55) 的活动日历和连续记录用于组织月度信息。[Marginalia](https://github.com/R0N1n-dev/marginalia/blob/main/README.md#L18) 的搜索和 Markdown 导出提供了手记筛选的参考。[Komikku](https://github.com/komikku-app/komikku/blob/master/README.md#L44-L59) 的来源辨识和书库浏览用于对照追更来源与快捷操作。接口语义以 Shadow 两个配套项目为准。

[Kavita 的智能筛选](https://wiki.kavitareader.com/guides/features/filtering/) 用于对照可随入库自动更新的片单。[Spotify 的片单版本](https://developer.spotify.com/business/documentation/web-api/concepts/playlists) 用于对照并发编辑和版本冲突。[Findroid](https://github.com/jarnedemeulemeester/findroid) 用于对照原生播放和字幕体验。[Symfonium 的歌单交互](https://support.symfonium.app/t/version-5-6-0-released/2291) 用于对照长列表检索。[Android Paging](https://developer.android.com/reference/kotlin/androidx/paging/PagingConfig) 用于核对远距离跳页配置。

本机历史参考 [OpenComic 的阅读时间记录](https://github.com/ollm/OpenComic/blob/abbc0a1b47167be92874bb463e6f3fcb65abe53a/scripts/reading/progress.js#L71-L88) 和 [SumatraPDF 的历史去重](https://github.com/sumatrapdfreader/sumatrapdf/blob/a88bbc00d7f447a959e165368e569cd895e9bc17/src/shared/FileHistory.cpp#L84-L101)。详情切换对照 [Flix 的筛选顺序](https://github.com/FlixLabs/flix_webapp#media-sheet-navigation) 与 [MediaBrowser 的相邻结果预览](https://github.com/fangornsrealm/media-browser#navigate-nearby-files--results)。歌单定位对照 [Audacious 的原序号](https://github.com/audacious-media-player/audacious/blob/master/src/libaudqt/song-window-qt.cc#L143-L178) 及 [MPD 的队列条目标识与窗口查询](https://mpd.readthedocs.io/en/stable/protocol.html#the-queue)。

回归采用本机 JVM、Robolectric、Compose 与隔离的 HTTP 服务。重点覆盖窄屏、分页回退、跨版本进度、书架状态、剧透折叠、追更任务复查、探测字段、投屏返回与无后缀 HLS。未在真实书库、片库、电视或手机上执行写操作、安装或部署。

## 隔离联调

使用 JDK 17 和按 Shadow Novel 当前 `requirements.txt` 安装好依赖的 Python 环境，脚本与服务共用 `httpx2`。在 Media 根目录执行以下命令。两个仓库默认放在同一父目录，也可传入 `--novel` 指定源码目录。

```sh
../shadow-novel/.venv/bin/python scripts/verify-novel-integration.py
```

脚本为 Novel 单独创建临时配置、书库和数据目录，只监听本机回环地址。用十章合成文本生成阅读包，先保存第二章的位置，再保存第一章的位置。Media 在 Debug 与 Release 下验证目录、阅读包、原生排版、手记导出和历史回看。最后复查服务端进度并清理临时目录。Gradle 依赖已缓存时可附加 `--offline`。附加 `--full` 会同时执行全项目单元测试、Lint 和编译检查。

### 联合验证片库与书库

从 Media 根目录使用相邻 MDC 检出的 Python 环境。完整检查默认使用相邻 Novel 检出中的 `.venv/bin/python`。若 Novel 使用独立虚拟环境，可通过 `--novel-python` 传入该环境的 Python 可执行文件路径。两个环境均需预先安装各自的项目依赖。

```sh
../shadow-mdc/.venv/bin/python scripts/verify-mdc-integration.py --offline --full
```

MDC 在临时目录启动，仅监听本机回环地址。它使用测试参考数据、独立数据库和两条合成作品，关闭 Redis、翻译与自动播种。客户端验证能力发现、分页、搜索、详情、片单重复提交和成员变更。完整检查会核对 `:app` 的 Debug、Release 和 Benchmark 三份 MDC 单测报告。去掉 `--full` 仅运行 MDC 的 Debug 联调。可以通过 `--mdc` 和 `--novel` 指定两个项目目录。`--offline` 仅限制 Gradle 从本地缓存取依赖。

共享账号按身份分别缓存服务发现结果。失败账号可单独重试，退出登录会移除相关来源。影视仓按站点记录下一页和失败批次，恢复的站点从失败页继续。Novel 实时榜单和书单按服务端实际返回的条数推进，展示时按标识去重。采用云端阅读位置后，同一阅读窗口内的后续翻页仍可保存。

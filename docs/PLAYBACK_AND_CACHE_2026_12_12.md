# 连续播放、缓存与大歌单

2026-12-12 · 第二轮改进

从[上一轮播放与续读改进](PLAYBACK_AND_RESUME_2026_12_12.md)继续，重点检查换集、滑动、暂停和恢复时能否复用已有数据。本轮沿用现有服务端协议。以下项目用于对照设计和边界行为，未引入新的播放器或在线服务。

## 回归测试中的具体变化

| 场景 | 原有路径 | 改进后 |
| --- | --- | --- |
| 小说连续预取 3 个可读章节 | 取一次范围清单，每章再取一次 | 复用同次已校验的清单，样本从 4 次清单请求降至 1 次。缓存齐全时不发 HTTP 请求 |
| 恢复 2,000 个不同音频条目 | 按原代码推算需要 4,005 次元数据查询，逐首读取章节和歌曲信息 | 每批最多 400 个不同资源，只取播放所需字段，测试计数为 10 次批量查询。重复同一资源 2,000 次只需 2 次 |
| 刷片记录 | 选中影片就标记已刷，每次复制整份 ID 集合 | 起播后按影片写一行，筛选时只查询当前页。旧版两份记录合并导入，测试覆盖 2,002 个不同 ID |
| 封面墙的同一页先后收到缓存和网络数据 | 缓存中的旧条目可能留在列表中，重复行也会影响下一页起点 | 联网成功后替换本页预览，保留前页的收藏变化。服务端发 3 行、其中 1 行重复时，显示 2 项，游标推进 3 行 |
| 大歌单点播第 4,002 项 | 从头逐批读取每组 2,000 个条目 | 位置准确时只查最后一组。位置过期会按条目标识重新查找，同一首歌出现多次也能分清 |
| 慢速上报期间连续拖动 1,000 次 | 每次拖动都留下待发进度 | 在途进度继续发送，同一会话、媒体和播放方式下连续待发的进度仅保留最新值。暂停、恢复和停止仍按顺序发送 |
| 小说下载重试 | 局部缺章可能重复获取整组 20 行目录的阅读包 | 校验本机目录和阅读包后按缺失范围获取。含卷标题的 25 行测试目录只缺一章时，仅请求该章的阅读包 |

在主机内存 SQLite 中，使用 v13 导出的建表语句写入 10 万条已刷记录，再查询 120 个候选 ID。查询计划使用复合主键覆盖索引，得到预期的 100 个命中，切换账号后命中 0 条。以上数据来自模拟服务、数据库测试和查询计数，实际设备上的启动耗时、内存与流畅度仍需测量。

## 连续播放

- Emby 详情进入的在线条目、已下载条目和内置光盘播放器共用选集顺序。下载副本留在原来的翻页界面，保留上下滑动与返回位置。仅离线模式下下一集没有副本时停留在当前集。独立打开本机文件或外部播放器时不接管其他队列。
- Media3 收到结束事件后，检查播放实例、当前页、手动滑动、删除操作和休眠状态。光盘播放还检查内核结束原因、是否实际起播及前后台状态。时长已知时沿用观看完成度 92% 的门槛，降低异常截断引起误切集的概率。时长未知时只能结合内核事件判断。自动切页后，当前光盘的停止上报可以独立完成。
- 本机副本从后台恢复时继续使用本机资源，不自动刷新成在线地址。

借鉴了 [Just Player 的片尾控制](https://github.com/moneytoo/Player/blob/master/app/src/main/java/com/brouken/player/PlayerActivity.java#L1576)、[mpv-android 的结束事件处理](https://github.com/mpv-android/mpv-android/blob/master/app/src/main/java/is/xyz/mpv/MPVActivity.kt#L2007-L2016)。[libmpv 对 EOF 的说明](https://github.com/mpv-player/mpv/blob/master/include/mpv/client.h#L1465-L1476)指出，网络中断或损坏文件也可能触发文件结束事件。

## 刷片与网络

- 本地数据库从 v12 增量升级到 v13。新增 `feed_seen`，主键由账号范围、媒体库和影片标识组成。首次访问相应记录时，在后台合并旧位置文件与旧队列文件中的已刷 ID。数据库写入成功后才移除相应旧集合，重复导入不产生重复行。筛选时也纳入尚未落库的播放记录。若数据库暂时无法写入，会尝试把这次播放留在原位置文件，下次访问时重试导入。若整个设备存储都不可写，退出应用后这条记录可能丢失。
- 跳过已刷影片时先从上次所在页继续，末尾后再扫描开头。大库中已加载的精简条目仍保留在内存中供向上回看。目录缓存和联网结果使用同一个服务端行数推进游标，兼容缺少该字段的旧缓存。
- 刷片预载仍默认关闭。启用时，仅在前台、网络非计费且资源策略允许时准备相邻内容。滑动时保留已准备的内容，停稳后复用有效期内的计划。离线模式、当前或下一条已有下载时不做对应网络预载。16 MiB 是预载缓冲分配器的目标值，播放器总内存还包括解码器、画面和当前播放缓冲。
- Emby 普通文件打开失败时避免 HTTP 层与播放器加载器重复消耗重试次数。切换页面或转入仅离线状态时中止等待中的重试。读取中断以及 HLS 分片短暂缺失仍允许 Media3 恢复。

| 对照项目 | 采用的做法 |
| --- | --- |
| [NewPipe 播放历史](https://github.com/TeamNewPipe/NewPipe/blob/dev/app/src/main/java/org/schabi/newpipe/database/history/dao/StreamHistoryDAO.kt)、[Now in Android 查询](https://github.com/android/nowinandroid/blob/main/core/database/src/main/kotlin/com/google/samples/apps/nowinandroid/core/database/dao/NewsResourceDao.kt#L35-L91) | 单独保存条目历史，按当前待显示的 ID 集合查询 |
| [Android 分页示例](https://github.com/android/architecture-components-samples/blob/main/PagingWithNetworkSample/app/src/main/java/com/android/example/paging/pagingwithnetwork/reddit/repository/inDb/PageKeyedRemoteMediator.kt)、[GithubBrowserSample](https://github.com/android/architecture-components-samples/blob/main/GithubBrowserSample/app/src/main/java/com/android/example/github/repository/NetworkBoundResource.kt#L47-L93) | 分离服务端游标和展示列表，用联网结果更新预览 |
| [Media3 短视频示例](https://github.com/androidx/media/blob/8c6678b657ede1e7883fc164ef73ed483c7796c3/demos/compose/src/main/java/androidx/media3/demo/compose/shortform/ShortFormState.kt)、[android-reels-media3](https://github.com/usman-mobo/android-reels-media3/blob/c3886bdf50447ea8712ac094958cb0afd486572d/app/src/main/java/com/reelssystem/reelsapp/player/ReelsPreloadManager.kt) | 划分当前播放、相邻预备与窗口外释放的状态 |
| [react-native-video](https://github.com/TheWidlarzGroup/react-native-video/blob/340365093aba42e9a882704539d3b85d2eadd2da/packages/react-native-video/android/src/main/java/com/twg/video/core/player/MediaSourceUtils.kt)、[Media3 缓冲控制](https://github.com/androidx/media/blob/1.11.0/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/DefaultLoadControl.java) | 分开处理不同来源的加载错误与缓冲预算 |

## 音频队列

点选专辑、收藏、最近播放或搜索结果中的歌曲，会按当前排序和筛选结果继续播放。多个相同资源只查一次元数据，各次出现仍有单独的条目标识和位置。车载歌单先排除失效条目再分页。单次队列仍以 2,000 项为上限，达到上限后继续添加会提示。

队列条目与顺序不变时，只保存当前条目、播放位置等变化。首次保存或队列结构变更时仍校验完整快照。持久化写入成功后才更新缓存，写入失败时下一次仍可重试。

对照了 [AOSP Music](https://android.googlesource.com/platform/packages/apps/Music/+/jb-mr1-dev-plus-aosp/src/com/android/music/MediaPlaybackService.java#374) 与 [Retro Music](https://github.com/RetroMusicPlayer/RetroMusicPlayer/blob/dev/app/src/main/java/code/name/monkey/retromusic/service/MusicService.kt#L1094-L1116) 对位置和全队列的分别保存，以及 [AntennaPod 批量读取条目](https://github.com/AntennaPod/AntennaPod/blob/develop/storage/database/src/main/java/de/danoeh/antennapod/storage/database/DBReader.java#L146-L198) 的方式。

## 小说预取与暂停续读

预取前检查连接身份、作品、版本、实际目录位置和文件有效性。跨卷的目录行包含卷标题，不能按章节显示编号猜测下载范围。局部文件损坏时只修复对应的章节包。支持字词时间回调的系统朗读引擎会在暂停时保存最近的词级位置，正常播放时继续按片段写入。没有字词时间信息时仍按片段续读。本机 TXT、EPUB 的朗读不再触发远端小说同步。

参考了 [LNReader 的章节缓存](https://github.com/lnreader/lnreader/blob/9857b408744c077bb18c83bbd74fa2e438ec0f23/src/screens/reader/hooks/useChapter.ts#L228-L281)、[FnReader 的目录索引](https://github.com/TZYLXS/FnReader/blob/d51494bc8e9b6ef65c30182dafa83fbcda3ac26a/legado-web/app/server/src/server.js#L164-L180)、[Readest 的有界预取](https://github.com/readest/readest/blob/29ef99a38f244b461dc8e11a14b14b5e37572e8c/apps/readest-app/src/services/tts/BufferedTTSClient.ts#L363-L402) 和 [Pixiv-Shaft 的朗读续读](https://github.com/CeuiLiSA/Pixiv-Shaft/blob/ce269a7804b8731d15550de55f50c2099200d8c0/app/src/main/java/ceui/pixiv/ui/novel/reader/tts/NovelTtsService.kt#L263-L293)。字词精度取决于 [Android 语音引擎的范围回调](https://developer.android.com/reference/android/speech/tts/UtteranceProgressListener#onRangeStart(java.lang.String,int,int,int))。

## 验证入口

[源码验证命令](PERFORMANCE_AND_RELEASE.md)覆盖单测、Lint、Benchmark 与设备测试源编译、数据库逐段迁移和发布前检查。主要场景可从以下测试回查。

- 直播订阅、分页和缓存覆盖 `ExternalSourcesTest`、`LiveMediaProviderTest`、`XmlTvParserTest` 和 `LiveGuideControllerTest`。
- 视频与目录覆盖 `OrderedPlaybackReporterTest`、`FeedPaginationTest`、`DevicePlaybackFeatureTest`、`WallPaginationTest`、`EmbyCatalogCacheTest`、`DefaultEmbyRepositoryTest` 和 `MpvIsoCompletionTest`。
- 预载与网络覆盖 `FeedPreloadWindowTest`、`VideoLoadErrorPolicyTest` 和 `ResilientPlaybackHttpTest`。
- 音频覆盖 `AudioLyricsPanelTest`、`MusicPlaylistTest`、`AudioQueueMetadataTest`、`AudioQueuePersistenceTest` 和 `AudioServiceQueueTest`。
- 小说覆盖 `NovelReadingCacheTest`、`NovelReaderToolsUiTest` 和 `ReaderNarrationServiceTest`。

真机仍需确认连续播放时在线和下载副本交替的首帧与音频焦点、内置光盘引擎片尾、滑动撤回时的流量、低内存设备的峰值占用、旧版本安装升级和不同系统语音的停顿位置。

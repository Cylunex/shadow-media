# 播放与续读改进

2026-12-12 · 第一轮改进

后续的本地表升级、已下载剧集和内置 ISO 顺播见[连续播放、缓存与大歌单](PLAYBACK_AND_CACHE_2026_12_12.md)。

本轮沿用现有 Emby、MDC 和小说服务协议，不需要迁移用户数据。参考下列项目的公开行为和接口，代码在 Shadow Media 内独立实现。

## 阅读和朗读

**切章时保留本次阅读采用的进度版本。** 假设手机上次同步的是版本 7，电视或另一台手机已把进度推进到版本 8。手机明确翻到下一章时，即使需要回源取正文，下一次保存仍基于版本 7。服务端可以发现冲突，用户仍可选择保留本机重读的位置。正常在线续读会采用服务端位置，写入前再次检查读请求发出后是否有新的本地修改。参考 [KOReader 的进度冲突处理](https://github.com/koreader/koreader/blob/master/plugins/kosync.koplugin/main.lua#L333-L399)。

**下载的多章 EPUB 可以直接续读。** 先向服务端核对进度，再按账号、作品、版本和章节检查已下载的有效文件。模拟服务中，下载 20 章后先后续读第 8、14 章，各只请求一次 `open`，没有重复请求清单和 EPUB。通勤听和 Android Auto 共用同一次查找得到的文件与定位信息。已存位置所在的文件丢失时停止启动朗读，避免旧文件的朗读进度覆盖原位置。参考 [Mihon 的本地章节查找](https://github.com/mihonapp/mihon/blob/main/app/src/main/java/eu/kanade/tachiyomi/ui/reader/loader/ChapterLoader.kt#L86-L111) 和 [Readium 从阅读位置开始朗读](https://github.com/readium/kotlin-toolkit/blob/develop/docs/guides/tts.md#starting-the-tts-from-the-visible-page)。

**条漫加载慢图时可以直接滑动。** 图片尺寸就绪后才能准确还原页内偏移。用户主动滑动或目标已离开可见范围时，结束等待并跟踪当前视口。参考 [Mihon 长条阅读器](https://github.com/mihonapp/mihon/blob/main/app/src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/webtoon/WebtoonViewer.kt#L104-L115)。

## 视频

| 场景 | 行为与边界 | 参考实现 |
| --- | --- | --- |
| 在线设备接力 | 每次解析关联独立标记。Media3 报告正在播放，或内置光盘引擎收到播放重启事件且已开始播放后，才确认对应命令。同一命令重复到达不会重复开播放器。 | [Jellyfin Android TV 播放会话](https://github.com/jellyfin/jellyfin-androidtv/blob/master/playback/jellyfin/src/main/kotlin/playsession/PlaySessionService.kt)、[Media3 播放事件](https://developer.android.com/media/media3/exoplayer/listening-to-player-events) |
| 解析失败 | 单次最多等待 30 秒。短暂失败后，分别在至少 3 秒、6 秒后的同步轮次重试，总计最多三次。播放器接管后由播放器处理重连。终止或主动退出的命令只在本机记录放弃。 | [Now in Android 同步结果处理](https://github.com/android/nowinandroid/blob/main/sync/work/src/main/kotlin/com/google/samples/apps/nowinandroid/sync/workers/SyncWorker.kt#L67-L84) |
| Emby 剧集和合集详情 | 在线 Media3 播放自然结束后，先结算当前条目，再由现有翻页逻辑切到下一项。末项停播。旧播放实例、正在滑动、删除确认和单条接力都不能推进队列。刷片保留单条循环。ISO 和离线播放沿用原有切集方式。 | [Jellyfin Android TV 的队列结束处理](https://github.com/jellyfin/jellyfin-androidtv/blob/master/app/src/main/java/org/jellyfin/androidtv/ui/playback/PlaybackController.java)、[Media3 播放列表](https://developer.android.com/media/media3/exoplayer/playlists) |
| 刷片 | 每次最多请求 120 项，距末项不超过 5 项时追加。选择跳过已刷时，可能需要请求多页才能找到可播项。追加失败可重试。恢复时优先从上次所在页加载，到末尾后再补前面各页。随机首批使用服务器抽样，后续依稳定顺序扫描、去重并在页内打乱。 | [Android Paging 网络与缓存示例](https://github.com/android/architecture-components-samples/blob/main/PagingWithNetworkSample/app/src/main/java/com/android/example/paging/pagingwithnetwork/reddit/repository/inDb/PageKeyedRemoteMediator.kt)、[Findroid 播放列表](https://github.com/jarnedemeulemeester/findroid/releases/tag/v1.0.0) |
| 影视仓跨站找片 | 每个连接下的站点独立保存下一页和失败页。最多同时请求四个站点，每次等待 12 秒。重试保留已有结果，按媒体身份去重，切换搜索词重新开始。 | [Mihon 的分来源搜索](https://github.com/mihonapp/mihon/blob/main/app/src/main/java/eu/kanade/tachiyomi/ui/browse/source/globalsearch/SearchViewModel.kt#L146-L184)、[NewPipe 搜索续页](https://github.com/TeamNewPipe/NewPipe/blob/dev/app/src/main/java/org/schabi/newpipe/fragments/list/search/SearchFragment.java#L923-L946) |

刷片的 2,001 项模拟样本首批发出一次目录请求，遍历到最后一项共 17 次。播放中只持久化当前页顺序，同页移动时单独写位置和已刷记录。目录缓存受容量限制，离线时只能访问仍在缓存的页面。为了能向上回看，已加载的精简条目和去重索引仍会随浏览量增长，退出刷片后释放。上述数字是请求次数，真机首帧耗时和滑动流畅度仍需独立测量。

## 音乐

歌单用条目 ID 区分同一首歌的多次出现，展示和播放共用筛选与排序。歌单 A、B、A 搜索 B 时只播放 B，清空后点击第二个 A 会从第三项开始。单次队列沿用 2,000 项上限，点击更后面的条目会定位到包含它的那一段。暂停时只结算最后一段实际收听时间，空闲采样和仅恢复队列不会更新最近收听。

参考 [Navidrome 歌单条目标识](https://github.com/navidrome/navidrome/blob/master/server/jellyfin/README.md#playlist-management)、[NewPipe 有序歌单查询](https://github.com/TeamNewPipe/NewPipe/blob/dev/app/src/main/java/org/schabi/newpipe/database/playlist/dao/PlaylistStreamDAO.kt#L56-L112) 和 [Finamp 播放上报](https://github.com/finamp-app/finamp/blob/redesign/CONTRIBUTING.md#playback-reporting)。

## 验证

- 阅读与朗读覆盖 `NovelReadingCacheTest`、`ReaderNarrationServiceTest` 和 `ComicProgressTest`。模拟服务会检查进度版本、冲突结果及正文请求次数。
- 视频覆盖 `HandoffDeliveryTest`、`FeedPaginationTest`、`FeedSessionSnapshotTest`、`DevicePlaybackFeatureTest`、`DefaultEmbyRepositoryTest` 和 `CrossSiteResultsTest`。接力测试通过虚拟时钟推进超时和重试。
- 歌单和收听统计覆盖 `MusicPlaylistTest` 和 `AudioServiceQueueTest`。数据库查询在内存 Room 中验证。
- Robolectric 在测试环境注册 Compose 宿主，保留 Release 和 Benchmark 的界面单测。阅读工具的界面测试显式指定标准测试调度器，与 [Compose v2 的默认行为](https://github.com/androidx/androidx/blob/androidx-main/compose/ui/ui-test-junit4/src/androidMain/kotlin/androidx/compose/ui/test/junit4/v2/AndroidComposeTestRule.android.kt#L39-L60)一致。迁移检查从 v3 逐段运行到最新导出的 schema，命令见[性能工程与发布门禁](PERFORMANCE_AND_RELEASE.md)。

真机复核时，可以在手机和电视之间连续发送两条不同视频的接力命令，断网再恢复，并在起播前退出一次。确认最终只播放最后选择的内容。另需检查剧集片尾和末集、车载朗读的首句和首次保存位置、条漫慢图滑动后退出重开，以及大型媒体库首次播放与连续滑动的帧耗时。

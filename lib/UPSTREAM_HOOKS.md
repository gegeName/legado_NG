# NG 接入点

核对基线：NG `7b6087410f287511080f2a93b82795231f4b72fd`，2026-11-09。

以下路径仅承载委托、输入/返回值映射或平台调用，业务实现归属 lib。

| 宿主文件 | 职责与默认行为 | 回归 |
| --- | --- | --- |
| `settings.gradle` | 引入 lib/settings.gradle；集中模块清单 | Gradle 配置 |
| `build.gradle` | JVM 插件与边界检查入口 | verifyFeatureBoundaries |
| `app/build.gradle` | 依赖 feature-api 和 adapter；列表封面及视频直达逻辑位于 app integration 包，不增加额外 sourceSet | app Kotlin 编译 |
| `app/proguard-rules.pro` | 保留脚本响应对象的反射成员 | 仅规则登记，未做 release 打包 |
| `app/src/main/assets/web/help/md/jsHelp.md` | 新增异次元 JS 兼容 API 帮助 | 与实际签名核对 |
| `app/src/main/java/io/legado/app/ui/association/BookSourceImportReader.kt` | 文件/URL/文本逐条转换；普通 JSON 保留原导入与预览/保存流程 | 导入回归 |
| `app/src/main/java/io/legado/app/ui/book/source/edit/BookSourceEditViewModel.kt` | 编辑导入经同一转换入口 | 普通 JSON / 异次元 |
| `app/src/main/java/io/legado/app/model/analyzeRule/AnalyzeByJSoup.kt` | HTML 取值候选的分隔符兼容委托给 lib，对所有书源生效 | HTML 规则回归 |
| `app/src/main/java/io/legado/app/model/analyzeRule/AnalyzeRule.kt` | 标记源的内容/规则/结果兼容；默认策略原值；getStringSafe 保留取消 | 规则与取消 |
| `app/src/main/java/io/legado/app/model/analyzeRule/AnalyzeUrl.kt` | 标记源显式 webJs 时交给已有 WebView；视频解析读取请求头/脚本/延迟，重定向保留规则上下文，兼容百分号编码 URL 选项 | 编码选项/源签名上下文 |
| `app/src/main/java/io/legado/app/help/http/BackstageWebView.kt` | 按来源实现增加资源请求拦截及大小写无关匹配，原规则脚本/延迟/HTML 回退继续复用；单次完成与取消清理 | 视频嗅探/正常规则网页 |
| `app/src/main/java/io/legado/app/help/JsExtensions.kt` | fetch/aJax/match/get 委托，网络仍走 NG 源作用域；视频解析期间捕获 startBrowser/Await、openUrl 和嵌套播放器请求 | HTTP 状态与取消/视频跳转拦截 |
| `app/src/main/java/io/legado/app/help/source/SourceVerificationHelp.kt` | 视频规则解析期间将浏览器请求交给当前解析会话，避免显示网页或等待前台验证页 | 规则跳转/正常验证隔离 |
| `app/src/main/java/io/legado/app/ui/login/SourceLoginJsExtensions.kt` | 视频规则内 showBrowser 记录播放网页，其他调用沿用原对话框 | 视频规则/正常网页隔离 |
| `app/src/main/java/io/legado/app/help/JsEncodeUtils.kt` | ES/AES 解密委托 | 字节/流/Base64/hex |
| `app/src/main/java/io/legado/app/model/webBook/BookList.kt` | 空列表、书籍地址修复委托 | 空响应/非法 URL |
| `app/src/main/java/io/legado/app/model/webBook/BookChapterList.kt` | 目录 URL 规则/结果委托 | 目录规则 |
| `app/src/main/java/io/legado/app/model/webBook/BookContent.kt` | 标记的图片源正文转 img | 普通文本/音频/视频默认不变 |
| `app/src/main/java/io/legado/app/utils/ImageUtils.kt` | 标记源脚本清洗/执行和返回值解包；普通源原路径 | 原图/封面 |
| `modules/rhino/src/main/java/com/script/rhino/RhinoClassShutter.kt` | 新迁移包沿用 App 类直接导入默认拒绝；宿主返回对象沿用现有包装通道 | 直接导入与注入响应回归 |
| `app/src/main/java/io/legado/app/data/entities/BaseSource.kt` | 显式带 Job 的 evalJS 重载，旧签名仍传 null | 原书源类策略/取消 |
| `app/src/main/java/io/legado/app/help/tts/TtsScriptEngineClient.kt` | 准备/签名/音频传同一取消上下文；可选固定路径 JSON 业务校验委托，缺省保留旧行为 | 旧脚本/取消/火山响应 |
| `app/src/main/java/io/legado/app/ui/config/TtsEngineConfigFragment.kt` | 本地 ZIP 文件读取/预览委托，同一 JSON 导入及冲突流程 | 原 JSON 文件/ZIP 取消预览 |

后续接入条目随代码同时登记。该检查不代表 APK 中 ABI、混淆和 merged Manifest 已验证。

| 配置备份宿主文件 | 职责与默认行为 | 回归 |
| --- | --- | --- |
| `app/src/main/java/io/legado/app/help/storage/Backup.kt` | 其它设置分类增加版本化功能配置加密条目；加密沿用 NG 备份密码 | 格式/模块缺失 |
| `app/src/main/java/io/legado/app/help/storage/Restore.kt` | 写数据前校验条目，最终恢复配置并重建源运行时；旧备份缺失条目时原行为 | 旧备份/未来条目 |

| 视频宿主文件 | 职责与默认行为 | 回归 |
| `app/src/main/java/io/legado/app/integration/listresult/` | 集中承载发现/搜索缺图补全、请求去重与退避、视频列表直达；详情页和直达播放器可接用补封面已发起的同一次详情解析，仅点击后加载缺失的剧集，首集解析与目录保存并行；页面保持薄调用 | 封面规则/网络限制/默认图/视频开关/普通结果回退 |
| --- | --- | --- |
| `app/src/main/java/io/legado/app/ui/book/search/SearchScreen.kt`、`app/src/main/java/io/legado/app/ui/book/explore/ExploreShowScreen.kt` | 列表和网格各一处接入可见项预加载；页面离开或快速滚动时取消未点开的请求 | 关闭开关/快速滚动/切分类/正在解析时点击 |
| `app/src/main/java/io/legado/app/ui/book/search/SearchResultCard.kt` | 发现和搜索共用封面卡片；仅缺地址时委托详情取图 | 已有封面/默认图/缓存/列表滚动 |
| `app/src/main/java/io/legado/app/ui/book/search/SearchActivity.kt` | 搜索结果点击委托视频直达策略；书架结果和长按不变 | 开关关闭/视频/普通书籍 |
| `app/src/main/java/io/legado/app/ui/book/explore/ExploreShowActivity.kt` | 发现结果打开入口委托视频直达策略 | 开关关闭/视频/普通书籍 |
| `app/src/main/java/io/legado/app/ui/config/GeneralConfigScreen.kt` | 通用视频设置挂载发现和搜索直接播放视频开关 | 默认关闭与持久化 |
| `app/src/main/java/io/legado/app/ui/book/info/BookInfoActivity.kt` | 详情页目录发布后委托预加载，播放时传递一次性交接标识，离页取消未交接任务 | 首集/续播/离页取消 |
| `app/src/main/java/io/legado/app/ui/association/ImportBookSourceViewModel.kt` | 汇总书源规则导入异常并记录跳过原因 | 部分书源被拒时继续导入 |
| `app/src/main/java/io/legado/app/model/VideoPlay.kt` | 每次解析捕获会话版本；单链接、订阅、选集在独立规则拦截上下文中解析；选集解析委托共用入口，接手详情页解析任务或预开的下一集；新源清理旧任务；视频直达无目录时委托列表接入补齐 | 迟到回调/清晰度位置恢复/规则禁止网页跳转/预加载接管 |
| `app/src/main/java/io/legado/app/integration/video/NgVideoEpisodeResolver.kt` | 共用剧集解析入口传播扩展错误，避免对内部章节地址继续通用嗅探；普通规则源保留章节地址回退，直达强刷时不读旧正文和扩展资源 | 过期地址、扩展原始错误/应用 Kotlin 编译 |
| `app/src/main/java/io/legado/app/integration/video/NgVideoLoadControl.kt` | 显式转发 Media3 LoadControl 生命周期、回退缓冲与起播方法，仅加载决策叠加备用预算 | 真实 ExoPlayer 初始化/生命周期/备用预算与接管 |
| `app/src/main/java/io/legado/app/help/exoplayer/PlaybackResources.kt` | 为音频播放与视频缓存提供应用上下文和网络客户端，按进程共享 | 音频下载/播放缓存/预览复用 |
| `app/src/main/java/io/legado/app/help/video/Media3VideoEngine.kt` | 接入 video-playback 共享缓存、平台播放器、显式媒体请求、字幕/音轨/画面效果；按 lib/video-preload 预算暂停准备备用实例，接管后扩展缓冲；备用实例不绑定字幕/当前 Surface；读取当前点播播放列表用于广告识别；转发播放器报告的 seek 位置与 HTTP 响应码 | data HLS/请求头/密钥/原画/备用实例回调隔离 |
| `app/src/main/java/io/legado/app/help/video/VideoPlaybackBridge.kt` | 接入 video-playback 的时间轴预览、广告采样和预览播放器，委托 video-support 监测停滞/恢复预算，video-preload 管理下一集和加载提示防闪烁；video-ad-skip 合并点播广告标记、画面倒计时和手动标记，支持跳过、提示和撤销；只读转发现有广告证据给库内诊断；直达地址被拒时保留进度并重新解析一次 | 起播/断流/连续播放/广告区间/换线隔离/播放器接管 |
| `app/src/main/java/io/legado/app/ui/video/VideoRenderHost.kt` | 使用 video-playback 的弹幕解析和绘制适配 | 弹幕加载与释放 |
| `app/src/main/java/io/legado/app/ui/video/VideoSettings.kt` | NG 设置入口委托清晰度、效果和预开下一集和详情页预加载开关；点播广告识别开关和手动标记；打开库内本地文字规则管理 | NG 主题/设置/广告时间标记 |
| `app/src/main/java/io/legado/app/ui/video/VideoPlayerActivity.kt` | 接收详情页交接标识或列表直达标识；首次组合前确定页面模式；显式竖屏／横屏入口锁定对应方向，窗口全屏键按已知视频比例选方向；全屏使用黑色窗口底色、透明系统栏与浅色图标，退出恢复窗口方向、主题背景、系统栏对比度和分隔线配置 | 初始化/手动切换/全屏/横竖屏/返回窗口 |
| `app/src/main/java/io/legado/app/ui/video/VideoPlayerScreen.kt` | 窗口控件容器固定 16:9；竖屏全屏下竖屏视频对齐屏幕宽度并按原比例计算高度，只裁切超出屏幕的上下部分；横屏片段等比完整显示，字幕留在可见区；广告跳过提示和限时撤销入口 | 初始化/切集/字幕/全屏/安全区/缓冲提示/广告跳过 |
| `app/src/main/java/io/legado/app/ui/video/VideoFloatingContent.kt` | 小窗显示加载提示、疑似广告和撤销入口；字幕/恢复保留原始缓冲状态 | 小窗/后台移交 |

| 扩展接入宿主文件 | 职责与默认行为 | 回归 |
| --- | --- | --- |
| `app/src/main/java/io/legado/app/App.kt` | 主进程初始化本地扩展运行时；沙盒进程跳过；启动不刷新仓库 | 应用 Kotlin 编译 |
| `app/src/main/java/io/legado/app/ui/browser/WebViewModel.kt` | 扩展验证会话直接使用挑战 URL/请求头，普通 NG 网页沿用原规则解析 | 验证会话/应用 Kotlin 编译 |
| `app/src/main/java/io/legado/app/ui/browser/WebViewActivity.kt` | 委托 integration 复用可见验证页、Cookie 与结束通知；普通书源验证沿用原流程 | 取消/超时/新 clearance/应用 Kotlin 编译 |
| `app/src/main/java/io/legado/app/lib/cronet/CronetHelper.kt` | 发出每个带扩展 Cookie 上下文的请求前，委托模块按当前 URL 附加 Cookie；普通请求原样返回 | 短路传输/域与路径隔离 |
| `app/src/main/java/io/legado/app/lib/cronet/AbsCallBack.kt` | 扩展请求的重定向和最终响应 Cookie 委托回写共享 Jar；普通 NG 请求沿用原 Cookie 流程 | 响应 Cookie/后续请求复用 |
| `app/src/main/java/io/legado/app/model/webBook/WebBook.kt` | 仅扩展协议源委托搜索/发现/详情/目录/正文 | 普通源原分支、来源类型隔离 |
| `app/src/main/java/io/legado/app/help/glide/LegadoGlideModule.kt` | 注册扩展图片租约加载器 | 普通 URL 仍走原加载器 |
| `app/src/main/java/io/legado/app/help/glide/ImageLoader.kt` | 扩展图片协议交给已注册的加载器 | 普通文件、HTTP、content URI 原分支 |
| `app/src/main/java/io/legado/app/help/book/BookHelp.kt` | 扩展图片下载委托并复用 NG 严格缓存校验与发布 | 普通图片解密路径、取消 |
| `app/src/main/java/io/legado/app/ui/book/source/manage/BookSourceManageScreen.kt` | 现有书源菜单增加扩展管理动作 | NG 主题/菜单 |
| `app/src/main/java/io/legado/app/ui/book/source/manage/BookSourceActivity.kt` | 管理动作打开 integration 的扩展管理 Activity；仓库、TVBox、来源设置为独立页面 | 应用 Kotlin 编译 |

| 漫画资源宿主文件 | 职责与默认行为 | 回归 |
| --- | --- | --- |
| `app/src/main/java/io/legado/app/model/BookCover.kt` | 捕获书籍/源/资源会话，显示 HIGH、预取 LOW；本地漫画保持原加载 | 原图共享/预加载取消 |
| `app/src/main/java/io/legado/app/model/ImageProvider.kt` | 普通正文原图经同一 resolver；文件尺寸/位图读取持有租约；本地书原有提取路径 | 普通正文缓存与清理 |
| `app/src/main/java/io/legado/app/model/localBook/PdfFile.kt` | 本地图片流委托独立 PDF 模块，关闭输入流释放文件租约 | 文档版本/原图流 |
| `app/src/main/java/io/legado/app/help/glide/OkHttpModelLoader.kt` | 有书籍请求快照时使用共享原图 fetcher；普通封面仍用原 fetcher | 缓存/配置版本 |
| `app/src/main/java/io/legado/app/model/ReadManga.kt` | 重置/退出使资源会话失效，目录重排等待原图任务退出 | 迟到发布/重排屏障 |
| `app/src/main/java/io/legado/app/ui/book/manga/MangaImages.kt` | 视口候选委托模块，24 张预算；尺寸只读规范缓存并持有租约 | 零网络预取/反向取消 |
| `app/src/main/java/io/legado/app/ui/book/manga/MangaTranslationStatus.kt` | 模块译图结果与前台加载状态映射 | 翻译中/译图加载/补译/重试 |
| `app/src/main/java/io/legado/app/ui/book/manga/MangaContinuousPosition.kt` | Compose 列表按完整显示窗口中的页面标识和测量偏移保位；恢复进度逐帧确认目标，确认前暂停跨章 | 长章节双向窗口重排、尾部追加、恢复进度期间前插 |
| `app/src/main/java/io/legado/app/ui/book/manga/MangaFlipController.kt` | 连续阅读翻章状态调用模块跨章策略，原始页映射和手势门控由宿主管理 | 跨章等待/手势门控 |
| `app/src/main/java/io/legado/app/ui/book/manga/MangaPagedImages.kt` | 模块双页布局映射、原始跳页到显示槽、双图独立加载/翻译 | 原始页码/RTL/翻页版本 |
| `app/src/main/java/io/legado/app/ui/book/manga/MangaReaderState.kt` | 独立漫画章节/原图设置映射 | 一次迁移、设置隔离 |
| `app/src/main/java/io/legado/app/ui/book/manga/ReadMangaActivity.kt` | 设置动作写入模块配置并更新预取窗口 | 设置映射 |
| `app/src/main/java/io/legado/app/ui/book/manga/MangaReaderScreen.kt` | NG 数值组件显示独立预取设置 | NG 主题/输入 |
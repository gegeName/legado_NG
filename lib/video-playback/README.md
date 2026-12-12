# video-playback

基础视频播放组件，独立于可选的 `video-player-media3` 画面效果。提供音频播放和下载缓存、播放目标、缓冲策略、视频磁盘缓存、时间轴缩略图、拖动预览播放器和弹幕适配。广告采样和 HLS 标记转换在这里完成，广告判断由 `video-ad-skip` 负责。

宿主负责播放器和会话生命周期，提供应用上下文、网络客户端、偏好存储和日志回调。主播放器、预加载与时间轴须共用同一个 `VideoDiskCache` 实例，避免重复打开同一缓存目录。

运行 `./gradlew :lib:video-playback:testDebugUnitTest` 可验证音频请求头和缓存键、广告采样复用、时间轴预览和缓存预算。

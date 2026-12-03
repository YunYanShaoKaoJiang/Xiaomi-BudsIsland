# Xiaomi-BudsIsland

澎湃 OS「超级岛」里的耳机图标是一段**不带 alpha 的 H.264 视频**，播出来四角是黑的，挂在胶囊里像贴了张黑底贴纸。这个 LSPosed 模块在播放前把亮度重算成透明度，再用一张逐帧覆盖图盖上去。

An LSPosed module that restores transparency for the earbud icon in the HyperOS Super Island.

## 起因

超级岛用的耳机素材是：

```
content://com.xiaomi.bluetooth.fileprovider/internal_files/target/<设备ID>/<设备ID>/ldi_<设备ID>_tws_earphone_left_inear.mp4
```

110×110（少数机型 132×132），H.264 / yuv420p，**没有 alpha 通道**，背景是纯黑 `(0,0,0)`。系统用 `miui.systemui.widget.TextureVideoView`（继承自 `SurfaceView`）播放，而 `SurfaceView` 本身不透明，SystemUI 里全局也没有调用 `setOpaque(false)`——所谓「透明」从一开始就没被处理，只是黑底在深色主题下不太显眼。

## 做法

1. hook `android.view.View#onVisibilityAggregated`。这个类在 framework 层，插件自己的 ClassLoader 里 `findClass` 会 `ClassNotFoundException`，所以不能用 `XposedHelpers.findAndHookMethod` 直接指定，只能按类名过滤后从 framework 的 ClassLoader 拿。
2. 找到正在播放耳机素材的 `TextureVideoView`（按资源 URI 判定），用 `MediaMetadataRetriever` 把它逐帧解码出来。解码放在单独的线程里，解完再回主线程挂图——主线程里调 `getFrameAtIndex` 是 binder 同步调用，后台有应用占满 CPU 时能卡住十几秒，直接 ANR。
3. 每帧算出亮度当 alpha：`0.299R + 0.587G + 0.114B`，套 `ColorMatrixColorFilter`，得到带透明边缘的位图。
4. 在原 view 的父容器里 `indexOfChild(v) + 1` 插入一个 `ImageView`，用 `AnimationDrawable` 按原视频帧序播放。
5. 原 view `setAlpha(0)` 并反射调用 `pause()`，这样它不再绘制，但播放状态还在。

几个不能改的地方：

- **不能用 `setVisibility(INVISIBLE)`**。父容器里父与子 visibility 是联动的，藏掉原 view 会把刚插进去的覆盖层一起藏掉。
- 覆盖层按 `WeakHashMap<View, ImageView>` 一对一绑定，`View` 回收后自动失效，不会无限增长。
- 帧缓存上限 6 段素材，LRU；同一段素材只解码一次，解码失败后一分钟内不再重试。

## 安装

预编译包见 [Releases](https://github.com/YunYanShaoKaoJiang/Xiaomi-BudsIsland/releases)。

- 包名 `com.kernel.xiaomibudsisland`，Xposed 作用域 `com.android.systemui`，min API 93，版本 1.2。
- LSPosed 里启用模块，作用域只勾「系统界面」，然后 `am force-stop com.android.systemui`（或直接重启手机）。
- 1.2 起换了签名密钥，与 1.1 及更早的包不通用。已经装了旧版的先卸载再装，否则报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。
- 播放耳机动画时切换设备/重新打开胶囊即可看到效果，不需要重启。

## 构建

```sh
./build.sh <r8.jar> <aapt2> <framework-res.apk> [输出目录]
```

需要 JDK 8+、Android build-tools 里的 `d8`/`aapt2`/`zipalign`/`apksigner`，以及一份 `framework-res.apk`（从设备 `/system/framework/` 拉）供 `aapt2 link` 用。签名读 `KEYSTORE` / `KS_PASS` / `KEY_ALIAS` 三个环境变量，默认是当前目录下的 `debug.keystore`。

## 已知问题

- **`BLASTBufferQueue::acquireNextBufferLocked failed ... status=-24 (ENOSPC)` 崩溃**：图形 buffer 被耗尽，常见于同时装了抓屏、实时模糊、玻璃效果类模块。跟本模块没有直接关系，但会让「改了没用 / 一开就崩」的锅落到这里。
- 目前只处理 `tws_earphone` 系列素材。头戴、音箱等品类如果也有同样问题，素材路径规则相同，改一下匹配即可。
- 首次遇到某段素材要实时解码 45 帧，低端机约 1–3 秒。这段时间界面不会被卡住（解码在后台线程），但耳机图标会晚一点变成透明版本；此后同素材走缓存，瞬间出来。
- 缓存的是解码后的位图，6 段素材约 13MB，占用随素材尺寸浮动。

## 更新记录

- **1.2**（2026-12-03）修复 SystemUI ANR：视频帧解码从主线程挪到独立线程，同素材结果复用，失败后一分钟内不重试。
- **1.1** 首个 Release 版本。
- **1.0** 初版。

## 许可

MIT

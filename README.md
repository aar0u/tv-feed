# TV Feed

给 TVBox 兼容播放器用的订阅服务，按需合并两个订阅。

## Android

1. 在 Android 8.0+ 设备上安装 TV Feed。
2. 确认主、副订阅 URL 和筛选词，点 **Start service**。**Reset URLs to defaults** 只填回默认地址，不会自动保存；筛选栏留空则不过滤。
3. 点 **Copy URL**，把地址填到播放器的「点播」。同一台电视也可用 `http://127.0.0.1:18788/`；其他设备用电视的局域网 IPv4。只在可信局域网使用，电视 IP 变化后重启服务。

同一按钮启停服务；**Start on boot** 独立设置，默认关闭。默认 URL、站点清单和 JS 优先从本仓库的 GitHub 获取，失败时读上次下载成功的副本，从没下载成功过才读 APK 内置副本。加载 JS 时，播放器需支持 QuickJS，TV Feed 也需保持运行。

服务运行时改地址或筛选词，点 **Apply URLs and filters** 保存更改，再重载播放器里的订阅，不用重启服务。

## JAR

从 Release 下载 `tv-feed.jar`，用 Java 8 或更新版本运行：

```sh
java -jar tv-feed.jar
```

当前目录没有 `config.json` 时，首次启动优先用 GitHub 上的默认订阅，失败时用上次下载的副本或 JAR 内置副本，并生成 `config.json`。之后可以编辑 `primary` 和 `secondary`。也可以用 `java -jar tv-feed.jar /path/to/config.json` 指定已有文件。

- 把终端打印的 `Feed` 地址填到播放器；`Web` 地址用浏览器打开。JAR 和 APK 都默认监听 `127.0.0.1` 和检测到的局域网 IPv4，优先选默认路由的私有 IPv4；没有局域网地址时只监听本机。JAR 的 `listen` 可替换自动检测的地址，仍保留回环；设为 `127.0.0.1` 则只监听本机。`port` 默认 `18788`。只在可信局域网使用。
- `include`、`exclude` 用逗号分隔，省略用默认词，留空不过滤。每次拉订阅时重读文件，无效时沿用上次设置。改监听地址或端口后需重启。

订阅按需更新并缓存 5 分钟；上游失败时只用同一组地址和筛选规则的缓存，没有则返回 `503`。

## 历史备份

在浏览器打开订阅地址加上 `/history`，进入 OKTV。管理局域网内其他设备时，请用服务的局域网地址打开网页。

在网页底部粘贴原版 `runtime.json`（`upstashURL`、`upstashToken`）并保存，立即生效。JAR 也可直接读取与 `config.json` 同目录的 `runtime.json`。点 **Scan** 查找同网段设备，或手动添加。设备列表、设置和历史备份沿用 OKTV 的 Upstash 数据。

选中设备后用 **Capture** 备份、**Forward** 恢复。恢复用目标当前的点播 URL，先清空设备在该 URL 下的历史，再写入备份。备份里的片子如果在设备上看得更新（按片名和时间判断），写回设备上的那条进度；备份里没有的片子，即使还没 **Capture** 也会丢失。读不到当前 URL 或备份为空就停止，不清空。FongMi 设备须能回连服务端口。

设备地址可用私有 IPv4，或 `https://` 域名（如远端的 tvbox-web，它在响应里直接返回历史，无需回连）。域名设备只支持历史同步，不支持推送字幕。

云端只维护一份共享历史，不按订阅 URL 拆分。换设备或订阅 URL 时先在原设备 **Capture**，再对新设备 **Forward**，然后才开始观看；看完再 **Capture**。**Capture** 以本次导出中最旧一条记录的时间为界：云端独有的记录早于界线就保留，等于或晚于界线就视为已删除。空历史不会覆盖备份。不要用同一份备份同步彼此独立的片库。

选中播放设备后，在 **Subtitle** 选择发送方式：

- **Find and send**：在 **Browser Fetch address** 填 `browser-fetch` 服务地址，再填季集号（如 `s06e04`）、索引和格式。旧代理不兼容。冷缓存时先渲染搜索页，再下载 ZIP；每一步最多等待 45 秒。
- **Send local subtitle**：直接发送本地 `.srt` 或 `.ass`（最多 4 MiB），不需要 Browser Fetch。

推给另一台设备时，请用 TV Feed 的局域网地址打开 OKTV。TV Feed 重启后需重新推送字幕。

历史页没有登录认证，HTTP 不加密。只在可信局域网使用；能访问该服务的人也能修改设置、备份或恢复。

## 日志

JAR 默认在终端输出详细请求和业务日志；APK 用 `adb logcat -s TvFeed` 查看。字幕日志中，`device refresh accepted` 表示设备接受了通知，`Dump served` 表示文件已发出，不代表播放器已加载。分享日志前注意脱敏局域网地址和字幕文件名。

## 构建

用 JDK 17 或更新版本运行 `bash build-jar.sh` 构建 JAR。构建 APK 还需要 Android SDK（API 34+）、Build Tools 和 `ANDROID_HOME`，使用 `bash build.sh`；输出的 APK 需签名后安装。

构建直接打包本仓库维护的 `assets/` 和 `defaults.json`，不下载脚本或站点清单。

移植参考：[OKTV 原版 Go 实现](archive/oktv-go/README.md)，不参与 APK 或 JAR 构建。

## 发布

在 GitHub 仓库的 Actions secrets 中新增 `SIGNING_KEY`，值是 JSON：

```json
{"keystore":"PKCS#12 密钥库的 Base64","password":"密钥库密码"}
```

密钥库应只有一个签名密钥，且密钥与密钥库使用同一密码。推送到默认分支后，Actions 自动递增补丁版本和 APK 的 `versionCode`，在同一个 [`rolling` Release](https://github.com/aar0u/tv-feed/releases/tag/rolling) 更新标题并覆盖 [`tv-feed.apk`](https://github.com/aar0u/tv-feed/releases/download/rolling/tv-feed.apk) 和 [`tv-feed.jar`](https://github.com/aar0u/tv-feed/releases/download/rolling/tv-feed.jar)。切换主版本或次版本时，在 `AndroidManifest.xml` 设置起始版本，并确保 `versionCode` 高于上一版 APK。

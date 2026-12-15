# TV Feed

给 FongMi TV 用的订阅服务，按需合并两个 TVBox 兼容订阅。

## Android

1. 在运行 FongMi 的同一台设备上安装 TV Feed（Android 8.0+）。
2. 确认主、副订阅 URL 和筛选词，点 **Start service**。**Reset URLs to defaults** 只填回默认地址，不会自动保存；筛选栏留空则不过滤。
3. 在 FongMi 的「点播」中填 `http://127.0.0.1:18788/`。

同一按钮启停服务；**Start on boot** 独立设置，默认关闭。默认 URL、站点清单和 JS 优先从 GitHub 获取，失败时读 APK 内置副本。要加载 JS，需安装 FongMi 的 QuickJS 模块并保持 TV Feed 运行。

服务运行时改地址或筛选词，点 **Apply URLs and filters** 保存更改，再重载 FongMi，不用重启服务。

## JAR

从 Release 下载 JAR 和 `defaults.json`，分别保存为 `tv-feed.jar` 和 `config.json`。编辑 `primary` 和 `secondary` 后运行：

```sh
java -jar tv-feed.jar config.json
```

需要 Java 8 或更新版本；电脑、NAS 和装了 Java 的 Termux 都可运行。

- 把终端打印的 URL 填到 FongMi。JAR 默认绑定局域网 IPv4，检测不到就用 `127.0.0.1`。可用 `listen` 和 `port` 指定地址和端口（默认 `18788`）。只在可信局域网使用。
- `include`、`exclude` 用逗号分隔，省略用默认词，留空不过滤。每次拉订阅时重读文件，无效时沿用上次设置。改监听地址或端口后需重启。

订阅按需更新并缓存 5 分钟；上游失败时只用同一组地址和筛选规则的缓存，没有则返回 `503`。

## 构建

用 JDK 17 或更新版本运行 `bash build-jar.sh` 构建 JAR。构建 APK 还需要 Android SDK（API 34+）、Build Tools 和 `ANDROID_HOME`，使用 `bash build.sh`；输出的 APK 需签名后安装。

构建时会下载并校验固定版本的 [CatVodSpiderJS 脚本及站点配置](https://github.com/aar0u/CatVodSpiderJS/tree/15024e6dcbeab440743e389f3a3f01d844638e01)（GPL-3.0）。已有同版本源码时，可设置 `CATVOD_SOURCE_DIR` 从本地读取。

## 发布

在 GitHub 仓库的 Actions secrets 中新增 `SIGNING_KEY`，值是 JSON：

```json
{"keystore":"PKCS#12 密钥库的 Base64","password":"密钥库密码"}
```

密钥库应只有一个签名密钥，且密钥与密钥库使用同一密码。把 `AndroidManifest.xml` 的 `versionCode` 和 `versionName` 递增后推送到默认分支。Actions 会构建 APK 和 JAR，签名并验签 APK，按 `versionName` 创建 `vX.Y.Z` tag 和 GitHub Release，附上两个包及 `defaults.json`。已有同名 tag 时跳过。

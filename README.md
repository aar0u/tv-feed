# TV Feed

给 FongMi TV 用的 Android 本地订阅服务。按需合并两个 TVBox 兼容订阅。

## 使用

1. 在运行 FongMi 的同一台设备上安装 TV Feed（Android 8.0+）。
2. 确认主、副订阅 URL 和筛选词，点 **Start service**。**Load default URLs** 可重新加载默认地址；筛选栏留空则不过滤。
3. 在 FongMi 的「点播」中填 `http://127.0.0.1:18788/`。

同一按钮启停服务；**Start on boot** 独立设置，默认关闭。默认 URL、站点清单和 JS 优先从 GitHub 获取，失败时读 APK 内置副本。要加载 JS，需安装 FongMi 的 QuickJS 模块并保持 TV Feed 运行。

改地址或筛选词后，点 **Save sources** 再重载 FongMi，不用重启服务。订阅按需更新并缓存 5 分钟；上游失败时只用同一组地址和筛选规则的缓存，没有则返回 `503`。

## 构建

准备 JDK、Android SDK（API 34+）和 Build Tools，设置 `JAVA_HOME`、`ANDROID_HOME` 后运行 `bash build.sh`。脚本输出未签名 APK 的路径，签名后即可安装。

构建时会下载并校验固定版本的 [CatVodSpiderJS 脚本及站点配置](https://github.com/aar0u/CatVodSpiderJS/tree/15024e6dcbeab440743e389f3a3f01d844638e01)（GPL-3.0）。已有同版本源码时，可设置 `CATVOD_SOURCE_DIR` 从本地读取。

## 发布

在 GitHub 仓库的 Actions secrets 中新增 `SIGNING_KEY`，值是 JSON：

```json
{"keystore":"PKCS#12 密钥库的 Base64","password":"密钥库密码"}
```

密钥库应只有一个签名密钥，且密钥与密钥库使用同一密码。把 `AndroidManifest.xml` 的 `versionCode` 和 `versionName` 递增后推送到默认分支。Actions 会签名并验签，按 `versionName` 创建 `vX.Y.Z` tag 和 GitHub Release，上传 `tv-feed-X.Y.Z.apk`。已有同名 tag 时跳过。

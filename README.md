# 人教 PEP 英语单词卡片

四至九年级上下册英语单词翻卡网页应用。

## 下载 Android APK

**[点击直接下载 PepWordCards-Android7.apk](https://github.com/cxcc012/pep-word-cards-html/releases/download/v1.11.0/PepWordCards-Android7.apk)**

最低支持 Android 7.0（API 24），已内置 1631 个单词的 MP3 发音，断网也可朗读。也可以前往 [v1.11.0 发布页面](https://github.com/cxcc012/pep-word-cards-html/releases/tag/v1.11.0) 下载。

国内访问更快的下载页：https://37p7p8zqcrvgy7lqiis.traesite.cn/

右下角提供圆形“设置”按钮，可开启或关闭启动时自动检查更新，也可手动检查更新、访问国内下载页、访问 GitHub 仓库、打开安装应用权限。有新版本时弹窗提示并可自动下载安装，下载过程中显示进度条、实时速度与剩余时间，下载完成后直接打开安装界面。

注意：v1.11.0 使用了新的固定签名，从 v1.10.0 及更早版本升级需先卸载再安装（卸载会清除本地学习记录）。自 v1.11.0 起请一直使用仓库内的同一把签名密钥，后续版本即可正常覆盖更新。

- 在线版：https://dcnv0wzwfi7u.doubao.link/app/app_17ke9m8w19e
- 多文件版入口为 index.html，各年级为独立卡片页。

## 构建与签名

签名密钥已随源码放在 `.signing/` 目录（`pepwordcards-release.p12` 与 `keystore.properties`），构建脚本自动读取，接管仓库后可直接出包：

```bash
cd PepWordCards
ANDROID_HOME=<Android SDK 路径> gradle :app:assembleRelease
```

产物：`PepWordCards/app/build/outputs/apk/release/app-release.apk`。

发布新版本时需同步修改：

1. `PepWordCards/app/build.gradle` 的 `versionCode` 与 `versionName`；
2. `traesite/update-v2.json` 的版本号与 APK 地址（`apkUrlCn` 为国内 CDN，`apkUrl` 为 GitHub 兜底）；
3. `PepWordCards-download.html` 的版本号、更新说明与下载链接。

## 更新源

App 检查更新读取 `https://37p7p8zqcrvgy7lqiis.traesite.cn/update-v2.json`，下载更新包时优先使用其中的 `apkUrlCn`（国内 CDN），失败时自动回退 `apkUrl`（GitHub Releases）。

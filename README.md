# 抖音收藏一键下载（LSPosed 模块）

一个 LSPosed 模块：在抖音 App 内一键收集并批量下载自己收藏夹里的视频，
也可以刷到喜欢的视频时直接下载当前这一条。无需网页登录，借用抖音 App
已登录、已加载到内存的数据。

- 包名：`com.gege.douyinfav`
- 作用域：只勾主抖音 `com.ss.android.ugc.aweme`
- 主线版本：libxposed Modern API 102（LSPosed 2.x）；另保留经典
  Xposed API 82 入口共用同一核心逻辑
- 实测环境：抖音 39.4.0、LSPosed 2.2.2 (7956) / API 102、Android 16

## 功能

- **收藏收集**：进收藏标签页点「开始收集」，慢慢往下刷，模块只扫描
  收藏列表（白名单 Adapter）里真正可见的条目，提取作品 ID、标题、
  视频地址并去重；离开收藏页自动暂停，防止误收推荐/详情页内容。
- **选择下载**：勾选列表逐条选择，支持全选 / 全不选 / 反选，
  已下载条目有标注；也可以一键「下载全部」。
- **去水印优先**：优先尝试无水印播放地址（play_addr 直链、vid 播放
  端点、playwm→play），下不了才带水印兜底，结果汇总如实区分
  无水印 / 带水印条数。
- **下载当前**：刷到喜欢的视频停住，点「下载当前」下载正在播放的
  这一条，下载前弹出标题供核对。
- **面板拖动收起**：悬浮面板可按住把手拖到任意位置，可收起成
  小按钮，不挡抖音按钮。
- 下载并发 5、大文件分片并行、面板显示速度；保存到
  `Download/抖音收藏`；同 ID / 同 vid 已存在跳过；下载后校验文件
  含视频轨，黑屏只有声音的文件会被删掉换地址重下。
- 长按面板可把诊断信息写到 `Download/抖音收藏/诊断.txt`，方便排查。

## 使用方法

1. 手机已 root 并装好 LSPosed，安装本模块 APK。
2. 在 LSPosed 里启用模块，作用域勾选抖音，强行停止抖音后重开。
3. 进「我 → 收藏」标签页，点面板「开始收集」，慢慢刷到底，
   再点「停止收集」。
4. 点「选择下载」勾选要下的条目（「去水印优先」默认开），
   点「下载选中」；或点「下载全部」。
5. 刷视频时停在喜欢的那条，点「下载当前」即可单条下载。
6. 文件保存在 `Download/抖音收藏`。播放地址会过期，收集后请尽快下载。

## 构建方法

前置：JDK 17、Android SDK（platform 34 / build-tools 34.0.0）。

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
export KEYSTORE_PASSWORD='你自己的签名密码'
bash build-api102.sh
```

产物：`build/douyin-fav-v1.12-api102.apk`。

说明：

- 签名 keystore 不在仓库里。首次构建时脚本会在项目目录自动生成
  `douyinfav.keystore`（密码取环境变量 `KEYSTORE_PASSWORD`），
  请妥善保管：后续升级必须用同一个 keystore 签名才能覆盖安装。
  keystore 和密码切勿提交到任何仓库。
- 仓库不含二进制依赖 jar。`libs/libxposed-api-102.jar` 缺失时，
  `build-api102.sh` 会自动从 Maven 中央仓库下载
  `io.github.libxposed:api:102.0.0` 的 AAR 并提取 classes.jar；
  经典版 `build.sh` 同理自动从 api.xposed.info 下载
  `de.robv.android.xposed:api:82` 到 `libs/xposed-api-82.jar`。
  两个 jar 仅 compileOnly，不打进 APK。自动下载需要 curl 与 python3。
- 构建链为手工 aapt2 + javac + d8 + zipalign + apksigner，
  不依赖 Gradle。

## 原理简述

用户在收藏夹里往下刷时，抖音已把收藏数据加载进内存。模块在用户点
「开始收集」后扫描收藏列表 Adapter 的数据，递归反射对象图提取
aweme id、标题和播放地址并去重；不伪造请求、不碰签名算法。
点「下载」后才联网下载。所有 hook / 反射均有异常保护，
不点收集不扫描，不点下载不联网。

## 免责声明

- 本项目仅供学习与个人备份自己收藏的内容使用，请尊重原作者版权，
  下载内容不得用于商业用途或二次传播。
- 使用 LSPosed 模块注入抖音存在被平台检测、账号风控甚至封号的
  风险，风险自负；建议低频使用、连 WiFi 下载。
- 抖音版本更新后内部结构可能变化，模块可能失效；作者不对
  任何使用后果负责。

## License

[MIT](LICENSE)

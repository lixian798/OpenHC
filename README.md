# OpenHC · 安卓4 融合定制版

**OpenHC 是运行在安卓车机上的开源 HiCar 接收端。** 华为 / 荣耀手机可通过 USB 有线或无线方式连接车机并投屏。

> 本项目是基于 [GGBondLab/OpenHC](https://github.com/GGBondLab/OpenHC) 及其安卓4衍生分支 [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) `android4-support`、[hollisafk/OpenHC-android4-usbbt](https://github.com/hollisafk/OpenHC-android4-usbbt) 的车机适配二创改版，遵循 GPL-3.0-only 协议。改动说明与来源声明见 [NOTICE](NOTICE)、[FORK_NOTES.md](FORK_NOTES.md) 和 [CHANGELOG.md](CHANGELOG.md)。
>
> 本版本为二创改版，非原作者官方版本。HiCar 为华为技术有限公司商标；本项目与华为或任何车企无关，仅供学习与研究使用。

[下载本仓库版本](https://github.com/lixian798/OpenHC/releases/latest) · [更新记录](CHANGELOG.md) · [报告问题](https://github.com/lixian798/OpenHC/issues)

## 当前版本

- 版本：`0.3.29-fusion-dashboard`（versionCode `375`）
- 安装包：`io.github.gcbond.openhc.usb`
- 下载包：`OpenHC-0.3.29-fusion-dashboard.apk`（发布页同时提供 `.sha256` 校验文件）

## 二创定制内容

### 三栏仪表盘首页

- 首页采用三栏卡片布局：左侧连接状态与控制、中间连接/投屏信息与 6 位连接码、右侧连接自检；支持浅色与深色主题。
- 连接中、蓝牙扫描等状态变化改为局部刷新，不再整页重建，底部「自动连接」块与页脚保持稳定。
- 「正在连接」时按中间卡片内部实际宽度计算 6 位连接码方框尺寸与间距，连接码完整居中显示、不超出卡片。

### 界面与显示设置

- 设置页改为横排布局：左侧标题与说明，右侧分段选项 / 开关；窄屏自动换行。
- 「连接方式」置顶，进入设置即可看到「无线方式」三选卡片（车机开热点 / 5 GHz 直连 / 车机自带热点）。
- 画面设置支持帧率（自动 / 30 帧 / 60 帧）、分辨率（标准 / 75% / 50%）、界面大小、清晰度、全屏显示与解码方式。
- 自动分辨率按可用窗口与投屏区域计算，分屏变化后重新测量；支持自动主题与车机昼夜同步。

### 声音与通话

- 挂断后关闭通话 / 铃声音轨，并拦截迟到的通话 / 铃声数据包，避免车机媒体持续静音。
- 修复导航或语音播报结束后音量键仍调节播报音量的问题：按焦点释放时机释放音频焦点。
- 新增通话声道选择（带试听）、通话时对方声音衰减（0 / -4 / -8 / -12 / -16 dB）和可调导航增益（0～+24 dB）。
- 保留小艺音量修复、虚拟 Modem 通话音频和无线连接首次申请录音权限等改进。

### 连接与性能

- 支持外置 USB 蓝牙（重点适配 CSR8510 A10），应用层实现 USB HCI / L2CAP / RFCOMM / SDP；无线支持扫码直连、快速回连、优先有线或优先无线、自动回连最近手机。
- 修复部分车机无法再次有线连接的问题；精简诊断日志与冗余资源，减少安装包体积和内存占用。
- 完整历史和实现细节见 [CHANGELOG.md](CHANGELOG.md) 与 [FORK_NOTES.md](FORK_NOTES.md)。

## 适用范围与安装

应用安装在**安卓车机**上，不需要 root、ADB、系统签名、车机自带 HiCar、账号或云端服务；车机需要允许安装 APK。手机需为支持 HiCar 的华为或荣耀手机。

1. 从[本仓库 Releases](https://github.com/lixian798/OpenHC/releases/latest)下载 `OpenHC-0.3.29-fusion-dashboard.apk`，并用同页 `.sha256` 校验文件核对。
2. **签名说明**：本包使用独立签名 `CN=OpenHC USB`，不能直接覆盖安装官方版或其他作者签名的版本；如需切换，请先卸载旧版本（卸载会清除配对记录，需要重新扫码）。
3. 有线连接：使用 USB 数据线连接手机和车机，手机需关闭「USB 调试」；在首页点击「开始」并按提示完成首次配对。
4. 无线连接：在首页点击「开始连接」并扫描车机显示的二维码；使用外置 USB 蓝牙时，请先在手机系统蓝牙设置中手动与外置蓝牙适配器配对，再连接适配器并允许 OpenHC 的 USB 访问。
5. 测试环境：Android 4.4.3 车机、1920×720 横屏；其他车机、手机或蓝牙适配器不保证完全兼容。

## 功能

- 投屏画面支持全屏、清晰度选择和多指触摸；横屏地图卡片支持双指缩放。
- 音乐、导航与通话音频可分别设置车机音频声道；支持方向盘上一首、下一首和播放 / 暂停按键。
- 支持首次配对后免码回连、自动连接手机，以及无线连接结束后恢复车机 Wi-Fi 等选项。
- 外置 USB 蓝牙：将 CSR8510 A10 适配器接入车机 USB 主机接口，并在系统弹窗中允许 OpenHC 访问；首次初始化可能未及时就绪，连接失败可退出并重新打开应用后再试。

## 已知限制

- 本项目主要在 Android 4.4 车机与华为手机上开发、测试；不能据此保证其他车机、手机或蓝牙适配器均可用。
- 外置 USB 蓝牙当前以 CSR8510 A10 为适配目标，不代表任意 USB 蓝牙棒都受支持。
- 使用过车机自带 HiCar 或类似应用的手机，首次连接失败时，可先在手机 HiCar 设置中删除旧车机记录，再重新扫码配对。
- 无线连接时车机热点可能使车机自身 Wi-Fi 暂时断开；连接结束后部分系统需要手动重新开启 Wi-Fi，或启用应用内相应恢复选项。
- 通话和车机麦克风功能尚未完成全面验证。

## 报告问题

请在[本仓库 Issues](https://github.com/lixian798/OpenHC/issues)中说明车机型号与 Android 版本、手机型号与系统版本、连接方式（有线 / 无线 / 外置蓝牙），并附上复现步骤和相关日志（可使用 ADB 的 `logcat` 获取）。

## 从源码构建

需要 JDK 17 和 Android SDK 36。仓库不包含签名密钥、身份资产和本机 SDK 配置。

1. 在 `local.properties` 中配置本机 SDK、身份资产目录与签名配置路径（不要提交到仓库）：

   ```properties
   sdk.dir=/path/to/android-sdk
   openhc.identity.dir=/path/to/openhc-identity
   openhc.signing=/path/to/signing.properties
   ```

2. 使用 Android Studio 打开项目，或使用 Gradle 构建 Android 4 分支的 release 包：

   ```sh
   gradle :app:assembleRelease
   ```

   安装包输出在 `app/build/outputs/apk/release/`。如使用 Gradle Wrapper，请先在本机生成 `gradle/wrapper/gradle-wrapper.jar`，或直接用 Android Studio / 已安装的 Gradle 导入项目。

更多实现说明见 [架构文档](docs/ARCHITECTURE.md)、[衍生版修改说明](FORK_NOTES.md) 与 [第三方声明](docs/THIRD_PARTY_NOTICES.md)。

## 许可证与致谢

本项目采用 [GPL-3.0-only](LICENSE)。HiCar 是华为技术有限公司的商标；本项目与华为及任何车企无关，未获得其授权或认可，按现状提供，使用风险自负。

- 感谢原作者 [GGBondLab/OpenHC](https://github.com/GGBondLab/OpenHC) 的开源工作。
- 感谢安卓4分支与衍生参考：[LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC)、[hollisafk/OpenHC-android4-usbbt](https://github.com/hollisafk/OpenHC-android4-usbbt)。
- 感谢 [DiPlay](https://github.com/shihabal3amri/DiPlay) 的开源分享；配对认证部分移植自 OpenHarmony `security_device_auth`，第三方组件许可见[第三方声明](docs/THIRD_PARTY_NOTICES.md)。

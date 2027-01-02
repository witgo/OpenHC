# 第三方声明

## 打包进应用的依赖

| 组件 | 作者 | 许可 |
|---|---|---|
| Kotlin 标准库 | JetBrains | Apache-2.0 |
| kotlinx.serialization | JetBrains | Apache-2.0 |
| AndroidX、Jetpack Compose | Android 开源项目 | Apache-2.0 |
| Bouncy Castle（bcprov-jdk18on，只用轻量级 API 做 X25519、Ed25519） | The Legion of the Bouncy Castle Inc. | MIT 风格的 Bouncy Castle 许可，原文见 [licenses/BouncyCastle.txt](licenses/BouncyCastle.txt) |
| ZXing core（com.google.zxing:core，无线连接页生成配对二维码） | ZXing authors | Apache-2.0，原文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt) |

## 只在构建或测试时使用（不进安装包）

| 组件 | 用途 | 许可 |
|---|---|---|
| Gradle、Android Gradle 插件 | 构建 | Apache-2.0 |
| Animal Sniffer Gradle 插件、安卓 API 签名 | 检查协议核心没有用到老安卓上不存在的接口 | MIT |
| JUnit 4 | 单元测试 | EPL-1.0 |

## 移植的代码

| 来源 | 版本 | 许可 | 移植到 |
|---|---|---|---|
| OpenHarmony security_device_auth（deviceauth_lite） | OpenHarmony-v4.0-Release，提交 d7f9169 | Apache-2.0，原文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt) | `core/auth`：`HcError.kt`、`KotlinAccessoryAuthenticator.kt`、`hichain/HiChainMessages.kt`、`hichain/KeyAgreement.kt`（改写为 Kotlin，文件头保留原版权与许可声明并注明改动） |
| [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC)（作者 LinkeZhang） | [4ff30bd](https://github.com/LinkeZhang/OpenHC/commit/4ff30bd28f0cc439ddfbdae02f48aa8de7e8b9a8), [bb700f9](https://github.com/LinkeZhang/OpenHC/commit/bb700f976895ccea92f1bdbe88ca927b057b185e), [39f0df4](https://github.com/LinkeZhang/OpenHC/commit/39f0df43fc242d99263b470881eebad401eed655) | GPL-3.0，见 [LICENSE](../LICENSE) | 选取无线麦克风、小艺音频焦点与旧版安卓音量处理、虚拟 Modem 通话及相关测试。按本项目会话接口改写，增加权限、UDP 端口和资源释放检查。 |
| [HiPlay](https://github.com/anye1998/HiPlay)（作者 anye1998） | [ad18b814](https://github.com/anye1998/HiPlay/commit/ad18b814) | GPL-3.0，见 [LICENSE](../LICENSE) | `platform/media/PcmGain.kt` 的软限幅曲线、`platform/media/SpeedGain.kt` 的车速曲线/平滑/保持逻辑、麦克风自检、比亚迪轮速读取以及 Android 13 热点/BUSY 判定的思路；按 OpenHC 的模块和线程边界改写，未照搬其车机控制层。 |
| [asd45183/OpenHC](https://github.com/asd45183/OpenHC) | [cd40594](https://github.com/asd45183/OpenHC/commit/cd40594a41319e4430315bff0d74189145c9a18f) | GPL-3.0，见 [LICENSE](../LICENSE) | `platform/media/MicCapture.kt` 开始录音失败后继续试下一个音源、回声消除与降噪延后到开始录音之后的处理；按本项目的三音源顺序和自检口径改写，没有采用其单声道改双声道和无 WiFi Direct 服务时的 wpa_supplicant 方案。 |
| [OtakuLoveTravel/OpenHC](https://github.com/OtakuLoveTravel/OpenHC) | [c8b290b](https://github.com/OtakuLoveTravel/OpenHC/commit/c8b290bc327ca7e1e287f0288a1a62bc968542fc) | GPL-3.0，见 [LICENSE](../LICENSE) | USB 授权按厂商号、产品号和阶段记录、等待系统自动授权 3 秒以及每个阶段只请求一次的实现和测试；按当前有线会话结构接入。 |
| [YANGYBoom/OpenHC](https://github.com/YANGYBoom/OpenHC) | [9445803](https://github.com/YANGYBoom/OpenHC/commit/9445803df437c3e250b274c1e7e878a9f5b90c8d) | GPL-3.0，见 [LICENSE](../LICENSE) | 5 GHz 直连把音乐、导航垫底从 300ms 降为 100ms 的做法；本项目改成了设置项并保留其它无线方式的 300ms，没有移植其日志与自动化导出。 |
| [cw628310/OpenHC](https://github.com/cw628310/OpenHC) | [a791b2f](https://github.com/cw628310/OpenHC/commit/a791b2f58f24945682a3f31997487cf7da818288) | GPL-3.0，见 [LICENSE](../LICENSE) | 媒体焦点长期丢失后有限次自动恢复的思路；按本项目 `AudioFocusPolicy` 的状态机重写为仅媒体、最多四次的规则。 |

以后移植宽松许可的代码时，在上表登记来源、版本、许可，并在移植后的文件头保留原版权与许可声明、注明改动。

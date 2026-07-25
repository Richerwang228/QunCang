<div align="center">

# QunCang · 群藏

**在 Android 手机上保存可访问的 Telegram 消息与媒体：任务可恢复、结果可校验，不依赖项目自建服务器。**

[English](README.md) · [架构](docs/ARCHITECTURE.md) ·
[源码构建](docs/BUILDING.md) · [隐私说明](PRIVACY.md)

[![CI](https://github.com/Richerwang228/QunCang/actions/workflows/ci.yml/badge.svg)](https://github.com/Richerwang228/QunCang/actions/workflows/ci.yml)
[![CodeQL](https://github.com/Richerwang228/QunCang/actions/workflows/codeql.yml/badge.svg)](https://github.com/Richerwang228/QunCang/actions/workflows/codeql.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)](docs/COMPATIBILITY.md)

</div>

群藏是一款本地优先的 Android 工具，用于保存你能够访问的 Telegram 消息和媒体。它既支持从
Android 分享菜单保存一条消息，也支持按群聊、发送者、日期和内容类型建立批量任务。

它不只是一个下载按钮。群藏把长时间保存设计成可恢复的数据流水线：任务状态持久化、输出对账、
文件哈希校验、清单生成；无法确认结果完整时，不会把任务伪装成“全部成功”。

> **非官方项目。** 群藏使用 Telegram API 与 TDLib，但不隶属于 Telegram，也没有获得
> Telegram 的官方认可或赞助。Telegram 是 Telegram Messenger Inc. 的商标。

## 应用截图

<p align="center">
  <img src="docs/images/screenshots/01-welcome.png" width="30%" alt="群藏欢迎页" />
  <img src="docs/images/screenshots/02-home.png" width="30%" alt="群藏首页" />
  <img src="docs/images/screenshots/03-complete.png" width="30%" alt="群藏保存完成页" />
</p>

截图来自全新 Android 15 模拟器中实际运行的应用。完成页使用虚构的作品集演示数据，不含真实
Telegram 账号、群聊、手机号或凭据。

## 工程亮点

- **本地优先：** 没有群藏自建后端、账号服务、统计 SDK 或云端媒体中转。
- **两种简单用法：** 在 Telegram 分享一条消息给群藏，或者在应用里创建筛选后的批量任务。
- **保持 Telegram 提供的文件：** 支持的文件不会被主动转码或二次压缩。
- **后台任务可恢复：** 状态持久化、幂等状态转换、明确的重试边界；Android 14+ 使用用户发起的数据传输任务，Android 10–13 使用前台服务兼容路径。
- **结果可以验证：** SHA-256 对账、JSON/HTML 清单、Zip64、输出提交日志和部分完成报告。
- **供应链可审计：** 固定 TDLib/OpenSSL 来源、依赖校验、原生库哈希、CycloneDX SBOM、Release 证书固定和 APK 自动核验。

## 当前能力

| 能力 | 状态 |
| --- | --- |
| 文字、照片、视频、普通文件 | 已实现 |
| 通过 Android 分享保存一条消息 | 已实现 |
| 按群聊、发送者、日期和内容类型筛选 | 已实现 |
| 保存前浏览并选择照片/视频 | 已实现 |
| 文件夹及 ZIP/Zip64 输出与清单 | 已实现 |
| 继续任务、重试失败项、查看最近进度 | 已实现 |
| 语音、音乐、GIF、圆形视频和贴纸 | 规划中 |
| 服务器端直接发送到其他群聊 | 尚未实现 |
| HarmonyOS NEXT 原生应用 | 不在范围内 |

群藏保存的是 Telegram 当前提供的文件版本。以“照片”方式发送的图片可能已经被 Telegram 处理；
以“文件”方式发送更有可能保留原始容器与元数据。最终可用性仍取决于 Telegram/TDLib、消息属性、
账号访问权限、网络状态和手机空间。

## 支持范围

- Android 10（API 29）及以上。
- 对外 Release APK 只支持 64 位 ARM（`arm64-v8a`）。
- 保留 64 位 Android APK 兼容层的 HarmonyOS 2–4 设备可能可以运行；这不是 HarmonyOS NEXT 支持。
- 不同厂商的后台策略可能影响超长任务，详见
  [兼容性与验证证据](docs/COMPATIBILITY.md)。

## 最快上手

1. 从 [GitHub Releases](https://github.com/Richerwang228/QunCang/releases) 安装签名 APK。
2. 使用 Telegram 手机号、验证码，以及可能需要的两步验证密码登录。
3. 保存一条消息：在 Telegram 点“分享”，选择“群藏”。
4. 批量保存：在群藏中选择群聊、发送者/日期/内容筛选及输出文件夹。
5. 在“最近进度”查看任务，完成后打开经过校验的结果。

安装前应核对对应 GitHub Release 中的 APK SHA-256 与签名证书指纹。

## 架构

```mermaid
flowchart LR
    UI["Jetpack Compose 界面"] --> APP["应用编排层"]
    APP --> API["与传输实现无关的 Telegram API"]
    API --> TD["TDLib 适配器 + 固定版本 JNI"]
    APP --> JOBS["Room 任务状态机"]
    JOBS --> EXEC["UIDT / 前台执行"]
    EXEC --> STORE["MediaStore + SAF"]
    EXEC --> VERIFY["SHA-256 + 清单 + Zip64"]
```

工程拆成八个 Android 模块，使 Telegram 传输、任务状态、存储、完整性与导出格式可以独立测试。
模块职责与失败恢复见 [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)。

## 从源码构建

需要 JDK 17、Android SDK 35、Build Tools 35.0.0，以及你自己申请的 Telegram
`api_id/api_hash`。

```bash
cp telegram-secrets.properties.example telegram-secrets.properties
# 填入你在 my.telegram.org 为自己应用创建的凭据。
./gradlew verifyAll
./gradlew :app:assembleDebug
```

真实凭据和签名材料不会进入 Git。正式 Release 还需要放在仓库外的永久 keystore。完整说明：
[`docs/BUILDING.md`](docs/BUILDING.md) 与
[`docs/telegram-api-credentials.md`](docs/telegram-api-credentials.md)。

## 测试与证据

`./gradlew verifyAll` 会运行 JVM/Android 单元测试、Android Lint、Debug APK 构建、
TDLib 许可证打包检查和核心模块验证。Instrumentation 测试在 CI 中编译，并在模拟器或设备上单独运行。
这些自动化测试不会被夸大成真实 Telegram、厂商后台策略或鸿蒙设备的完整实证。

详见 [`docs/TESTING.md`](docs/TESTING.md) 与带日期的
[公开测试状态](docs/TEST_STATUS.md)。

## 隐私与安全

Telegram 会话、任务数据和下载媒体保存在设备本地，除非用户主动导出或分享结果。Android 系统备份
已关闭，适合的敏感本地字段使用 Android Keystore 支持的加密。

请阅读 [`PRIVACY.md`](PRIVACY.md) 与
[`docs/SECURITY_MODEL.md`](docs/SECURITY_MODEL.md)。安全问题请按
[`SECURITY.md`](SECURITY.md) 私下报告，不要在公开 Issue 中粘贴账号、聊天或导出数据。

## 参与贡献

欢迎提交聚焦的问题与 PR。请先阅读 [`CONTRIBUTING.md`](CONTRIBUTING.md) 和
[`ROADMAP.md`](ROADMAP.md)，报告中只能使用测试或虚构的 Telegram 数据。提交贡献即表示你同意按
Apache-2.0 许可该贡献。

## 许可证与鸣谢

群藏原创代码采用 [Apache License 2.0](LICENSE)。TDLib、OpenSSL 及其他依赖保留各自许可证，
详见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 与随包许可证原文。

早期产品调研参考过 [SaveAny-Bot](https://github.com/krau/SaveAny-Bot) 等项目，但本仓库没有
再分发它们的源代码或素材。

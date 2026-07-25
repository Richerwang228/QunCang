# 群藏 Android 发布清单

这份清单用于生成和验收试点 Release APK。Debug APK、临时包名、测试凭据或模拟器结果不能替代以下项目。

> **设备范围硬限制：正式 Release 只支持 64 位 ARM (`arm64-v8a`)。32-bit-only Android 设备、32-bit-only HarmonyOS APK 兼容层、x86/x86_64 设备和 HarmonyOS NEXT 均不在支持范围；不得用 x86_64 Debug 模拟器结果宣称正式包兼容。**

## 0. 本机构建方法

1. 复制 `telegram-secrets.properties.example` 为 `telegram-secrets.properties`，填入开发者自己的 `api_id/api_hash`。
2. 在仓库外创建并永久保存 Release keystore。本项目不会自动创建永久密钥。
3. 复制 `keystore.properties.example` 为 `keystore.properties`，填入 keystore 绝对路径、alias 和密码。相对路径会被 Release 门禁拒绝。
4. 用 `apksigner verify --print-certs` 取得永久证书 SHA-256，复制 `release-certificate.sha256.example` 为 `release-certificate.sha256` 并只填入 64 位指纹。该指纹不是秘密，应纳入 Git。
5. 运行唯一聚合入口 `./gradlew :app:prepareLocalRelease`。该命令会构建经 R8 压缩的已签名 APK，并执行 `apksigner --Werr`、`zipalign -P16`、预期证书、精确 ABI、`minSdk=29`、`targetSdk=35`、无 `maxSdkVersion` 限制的 UIDT/dataSync FGS 权限、application/关键 service 可用性与组件安全属性、每个 `lib/<abi>/*.so` 的完整 ELF32/ELF64 `PT_LOAD` 结构、文件范围与 `p_align >= 16 KiB`、逐文件哈希与唯一锁定来源、许可证、包名、版本和最终 metadata SHA-256 复核。任何无法归因到 TDLib 可复现本地构建或 SBOM + Gradle verification 固定 Maven AAR 的 `.so` 都会被拒绝。
6. 内部发布档案一并保存 `release-bundle-manifest.json`、`release-bundle-manifest.signed.jar` 及清单列出的文件。签名 JAR 内嵌清单，并由与 APK 相同的永久 Release keystore 签名；正式本机流程会直接从该永久 keystore 导出证书，并与 `release-certificate.sha256` 及签名 JAR 证书三方核对。攻击者即使同时替换 JAR 与仓库 pin，没有永久 keystore 也不能通过。
7. 对外只交付 APK、必要 SBOM/许可证和 `outputs/release/public/r8-configuration-redacted.txt`。原始 R8 `mapping.txt`、`configuration.txt`、`usage.txt` 及完整内部 manifest 档案含实现细节，应访问受控保存，不上传公开 Release。

本机发布验证需要 Java 17+（含 `jarsigner`/`keytool`）、Android build-tools、`unzip` 和 `python3`。Gradle 仅在签名/验证调用期间创建权限为 `0600` 的密码文件，JDK 工具通过 `-storepass:file`/`-keypass:file` 读取，`finally` 删除；密码不进入 argv、子进程环境、产物或日志。构建进程本身仍持有由本地属性/CI secret 注入的密码，这是执行签名不可消除的边界。

- 当仓库已有 `release-certificate.sha256` 时，`-PreleaseCertificateSha256` 或 `RELEASE_CERTIFICATE_SHA256` 只能提供同一指纹，不能覆盖仓库固定值。
- 仓库 pin 必须在后续 Git 提交中固定和审查；公共 APK 分发还必须通过独立可信渠道（例如固定官网 HTTPS 页面、应用商店开发者资料或离线交接单）发布同一证书指纹，不能让与 APK 同包的 pin 自己证明自己。
- 仓库指纹尚未建立时，property/环境变量可用于首次或临时本机验证。
- 所有 Release `preReleaseBuild`/assemble/bundle/package 任务都会先删除旧 metadata 并检查证书固定；不存在绕过路径。Debug 不需要这些配置。
- App 和验证器共同固定 Android build-tools `35.0.0`，验证器不会偷用 SDK 中的更高版本。
- packaged supply-chain verifier 会独立调用固定版本 `apksigner --Werr --print-certs` 并核对证书；metadata 只用于交叉核对，不能为未签名 ZIP 背书。
- 可运行 `./gradlew :app:testReleaseVerifierContract :app:testSupplyChainEvidenceContract :app:testReleaseBundleManifestContract` 重复执行未签名 ZIP、任意输出路径、错误证书、包名、版本、ABI、build-tools、SDK 漂移、缺失 UIDT/FGS 权限或错误组件属性、4 KiB/损坏 ELF、额外/篡改 native 库、路径 symlink 逃逸、错误 SBOM checksum 语义、同时替换签名 JAR 与仓库 pin、以及旧 metadata 清理的反向合同测试。双签名 APK 需在持有可控双签名 fixture 的 CI/设备环境补测。

密钥库、密码、`api_hash`、验证码和 2FA 密码不得粘贴到聊天、Issue、日志、构建报告或 Git。`api_hash` 必然编译进 Android 客户端，能够拆包的人可以取得它；它不是客户端可保密的密钥，也不能保护用户数据。这里的目标是避免额外泄露到仓库、日志和报告，而不是承诺 APK 内保密。Release 构建缺少任一配置都必须失败，不得使用 debug 签名回退。

完整性边界：生成器对每个文件使用打开后的文件描述符核对 inode/大小/mtime，并在结束前复核；路径以 `resolve(strict=True)` 解析并限制在项目根目录，拒绝 symlink 逃逸。签名锚防止事后离线篡改，但普通路径 API 无法对一个具有同机写权限、在检查期间持续替换父目录的恶意进程提供无条件 TOCTOU 保证。正式出包应在仅构建进程可写的本地工作区完成，生成后立即复制到只读/受控存储并重新运行独立验证。

### 密钥备份

- 密钥库至少保存两份加密离线备份，放在不同物理位置。
- 密码存入可恢复的密码管理器，不要只保存在 `keystore.properties`。
- 每次发布记录证书 SHA-256；升级包必须与旧版使用同一密钥。
- 给用户的 APK 不能用临时测试 keystore 签名。

## 1. 发布身份

- [ ] 确认永久应用名称和 `applicationId`；发布后不再随意更换。
- [ ] 设置递增的 `versionCode` 和面向用户的 `versionName`。
- [ ] 在开发者本机创建永久 release keystore；密钥、密码和属性文件不进入 Git。
- [ ] 将 keystore 至少离线备份两份。丢失密钥后无法为原应用提供可升级 APK。
- [ ] Release 构建失败时不得回退到 debug 签名。
- [ ] 用 `apksigner verify --verbose --print-certs` 核验 APK 和证书摘要。

## 2. Telegram 与隐私

- [ ] 使用开发方自己的 `api_id/api_hash`，通过本机 `telegram-secrets.properties` 或 CI secret 注入。
- [ ] 确认最终用户界面、日志、崩溃信息和导出报告都不显示 API hash、验证码、2FA、TDLib file/remote ID、私有路径或 SAF URI。
- [ ] Release 缺少 Telegram 凭据时构建必须失败。
- [ ] `android:allowBackup="false"`，数据提取规则不允许备份 Telegram 会话、Room、密钥或临时媒体。
- [ ] 退出和清理只删除 App 私有数据，不调用 SAF 删除用户成果。

## 3. 构建与供应链

- [ ] 锁定 Gradle wrapper、AGP、Kotlin、Compose、Room、WorkManager、TDLib、OpenSSL 和所有直接依赖版本。
- [ ] 保存依赖清单/SBOM、TDLib 与 OpenSSL 构建来源、补丁和 SHA-256。
- [ ] 开启 Gradle dependency verification，拒绝校验和不匹配的依赖。
- [ ] 开启 R8/资源压缩；为 TDLib JNI/反射边界添加最小 keep 规则。
- [ ] 运行 Release 单测、Lint、assemble、R8 mapping 检查和 APK ABI 检查。
- [ ] 检查 `packaged-native-libraries.json`：APK 中每一个 `.so` 都有逐文件 SHA-256 和唯一来源，且没有未列出的 native 库。
- [ ] 独立复核 `release-bundle-manifest.signed.jar`：`jarsigner -verify` 的加密签名成功、内嵌 JSON 与外部 manifest 逐字节相同，证书 SHA-256 等于 `release-certificate.sha256`。永久 Android Release 证书通常是自签名证书，因此不能把 `jarsigner -strict` 的公共 CA 信任链语义当作此处的验收条件；可信锚是仓库外审核过的固定证书指纹。
- [ ] 原始 R8 mapping/configuration/usage 只进入受控内部档案；公开交付只使用自动生成的脱敏 configuration 副本。
- [ ] APK 只包含 `arm64-v8a`；32-bit-only 与 x86/x86_64 设备不受支持。若测试包保留 `x86_64`，必须明确标为 Debug/模拟器测试包而非分发包。
- [ ] 用干净环境重建并比较依赖清单、版本信息和原生库集合。

## 4. 升级与数据库

- [ ] 从上一试点版本安装并创建包含进行中任务的数据库。
- [ ] 覆盖安装新 APK；Room migration 全部通过，不 destructive migration。
- [ ] 升级后账号仍可用，任务状态、输出模式、Gate 证据和 SAF 权限没有被错误放宽。
- [ ] 升级后恢复任务只重做当前未完成媒体，不重复或覆盖已发布成果。
- [ ] 新旧版本签名证书一致；Android Package Installer 认可为升级。

## 5. Android 实机矩阵

- [ ] Android 10、12、14、15；Android 16 可用设备/正式镜像到位后补测。
- [ ] 至少覆盖 Pixel/接近 AOSP、一台三星、一台小米/红米，以及 OPPO/一加或 vivo。
- [ ] 无 Google Play 服务时登录、下载、通知、恢复和 SAF 都可用。
- [ ] 内部存储、SD 卡和 USB-C SAF provider 分别完成文件夹与文件夹+ZIP导出。
- [ ] 验证通知权限拒绝/允许、仅 Wi-Fi、充电要求、低电量、过热、空间不足和 provider 中途拔出。

## 6. HarmonyOS APK 兼容层

- [ ] 使用仍支持 Android APK 的 HarmonyOS 2、3 或 4 设备；不把 HarmonyOS NEXT 计入兼容范围。
- [ ] 从系统文件管理器安装签名 APK，记录设备型号、HarmonyOS 版本和安全补丁级别。
- [ ] 验证手机号/验证码/2FA、Telegram 直连或代理、通知、锁屏后台、文件选择器和打开 ZIP。
- [ ] 强制停止后重新打开可恢复；系统清理后台时不会把任务错误标为完整。
- [ ] 华为文件管理器能浏览文件夹并打开 ZIP；桌面解压工具对同一 ZIP 对账一致。

## 7. 归档验收

- [ ] 普通群、超级群、频道和不同消息属性的目标群完成代表性真机验证。
- [ ] 同名成员、匿名管理员、退群用户和删除账号不串人。
- [ ] 文字、格式实体、caption、单图、相册、短视频、大于 4 GiB 的 Zip64 均验证。
- [ ] 1000 媒体任务完成锁屏、断网、切网、划掉、强停、重启和恢复矩阵。
- [ ] manifest 数量、每个成功媒体大小/SHA-256 与文件夹、ZIP 中央目录逐项一致。
- [ ] 任一缺失必须显示“部分完成”并提供缺失清单；不能显示“完整完成”。
- [ ] 非技术试用者不看外部说明，15 分钟内完成登录和小型导出。

## 8. 交付物

- [ ] 签名 Release APK。
- [ ] APK SHA-256、版本号、applicationId、签名证书 SHA-256。
- [ ] SBOM/依赖锁定与原生库构建记录。
- [ ] 本清单的已完成副本、设备测试记录、已知限制和回滚版本。
- [ ] 明确声明：仅兼容 64 位 ARM 的 Android 10+ 以及保留 64 位 Android APK 兼容层的 HarmonyOS 2–4；不支持 32-bit-only 设备、x86/x86_64 正式分发或 HarmonyOS NEXT。

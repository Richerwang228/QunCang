# 群藏新手流程与五项增强 Implementation Plan

> 使用 `executing-plans` 按任务实施；每个阶段开始先由 Agent 调研，阶段结束由独立 Agent 审查。

**Goal:** 修复所有已识别的新手流程问题，并交付下载条件、最近保存/安全分享、完善媒体宫格、自动分卷 ZIP 和可靠增量归档。

**Architecture:** 所有选择入口复用现有 Room 持久任务、TDLib 下载、完整性校验和发布流水线。分卷输出是多个独立 Zip64；增量输出是不可变批次组成的归档系列。

**Tech Stack:** Kotlin, Jetpack Compose, TDLib, Room, WorkManager/JobScheduler, MediaStore, SAF, Apache Commons Compress Zip64, Android Keystore.

---

## Task 1：新手状态模型与任务页恢复

**Files:**
- Modify: `app/src/main/java/com/wangzexiang/quncang/ui/tasks/ArchiveTaskViewModel.kt`
- Modify: `app/src/main/java/com/wangzexiang/quncang/ui/tasks/ArchiveTaskScreens.kt`
- Modify tests under `app/src/test/.../ui/tasks/` and `app/src/androidTest/.../ui/tasks/`

**Steps:**
1. 先写失败测试，区分 detail loading/error/not-found 和 QuickSave items loading/error/empty。
2. 为最近、历史、详情、逐项结果增加页面内重试；观察流失败后可重新订阅。
3. 把结果和唯一主操作放到首屏；逐项记录与诊断默认折叠。
4. 将技术失败原因映射为普通人文案。
5. 运行相关 JVM/Compose/Room 仪器测试。

## Task 2：批量归档选择流程收口

**Files:**
- Modify: `app/src/main/java/com/wangzexiang/quncang/ui/archive/ArchiveSetupScreen.kt`
- Modify: `app/src/main/java/com/wangzexiang/quncang/ui/archive/ArchiveSetupViewModel.kt`
- Modify: `app/src/main/java/com/wangzexiang/quncang/ReadyArchiveApp.kt`
- Modify: `app/src/main/java/com/wangzexiang/quncang/ArchiverApp.kt`
- Modify corresponding tests.

**Steps:**
1. 新增“继续上次任务”，直达原任务；丢弃改次要危险动作并二次确认。
2. 按 `messageIsError` 正确渲染提示严重度。
3. 补齐成员加载中、无人可选、搜索无结果、清除搜索和历史发送者动作。
4. 只在重名时显示身份区分；移除普通流程技术字段。
5. 首次默认最近 30 天；按钮解释缺少文件夹/类型并提供直接动作。
6. 简化损坏记录和欢迎页文案。

## Task 3：QuickSave 与登录可用性

**Files:**
- Modify: `app/src/main/java/com/wangzexiang/quncang/ui/quicksave/QuickSaveScreen.kt`
- Modify: `app/src/main/java/com/wangzexiang/quncang/ui/auth/AuthWizardScreen.kt`
- Modify corresponding tests.

**Steps:**
1. 增加“如何复制消息链接”折叠帮助和人话保存位置。
2. 补齐选择为空、读取失败、重试和无障碍语义。
3. 二步验证增加显示/隐藏按钮与 TalkBack 状态。
4. 所有关键操作至少 48dp，验证 200% 字体。

## Task 4：下载条件设置与自动恢复

**Files:**
- Create: `app/src/main/java/com/wangzexiang/quncang/settings/ArchiveDownloadPreferenceStore.kt`
- Modify archive job creation path and settings UI.
- Create or modify recovery Worker under `app/src/main/java/com/wangzexiang/quncang/background/`.
- Add unit and API 29/31/34/35 instrumentation tests.

**Steps:**
1. 测试默认 Wi-Fi+充电、设置持久化、旧任务不变、QuickSave 不受影响。
2. 创建任务时把设置快照写入现有字段。
3. 条件恢复 Worker 使用唯一 work 名并核对 generation/state/account。
4. 约束恢复时只调度一次；完成/取消/旧 generation no-op。

## Task 5：最近保存查询与页面

**Files:**
- Modify jobs DAO for account-scoped recent saved projection.
- Modify `app/src/main/java/com/wangzexiang/quncang/ui/quicksave/QuickSaveResultRepository.kt`
- Create `RecentSavedViewModel.kt` and `RecentSavedScreen.kt`.
- Modify app navigation/home.

**Steps:**
1. 写 Room 测试覆盖账号隔离、COPIED 过滤、去重、分页和读取失败重试。
2. 实现投影与仓库，不新增重复表。
3. 实现最近保存列表、空态、错误态、打开与分享入口。

## Task 6：统一成果验证与安全分享

**Files:**
- Refactor `app/src/main/java/com/wangzexiang/quncang/ui/result/VerifiedArtifactOpener.kt`
- Create `VerifiedArtifactResolver.kt` and `VerifiedArtifactSharer.kt` as appropriate.
- Modify intent abstraction and instrumentation tests.

**Steps:**
1. 先写账号不匹配、文件变化、数据库快照变化、URI/MIME/ClipData/flag 测试。
2. 抽出打开/分享共用的验证解析器。
3. 只对验证通过的单文件或 ZIP 创建 chooser。
4. 检查 extras 不含 Telegram 链接、路径、哈希和身份信息。

## Task 7：媒体宫格 Telegram API

**Files:**
- Modify `core-telegram-api` with media-browser models/service.
- Implement TDLib adapter under `core-telegram-tdlib`.
- Add pagination/filter/date/album tests.

**Steps:**
1. 定义不泄露敏感 ID 的页面、cursor、thumbnail 和 album read-model。
2. 实现 photo/video filter、每页 60、日期定位与确定性 cursor。
3. 提取 inline minithumbnail、小图和视频 thumbnail，不下载原文件。
4. 跨页相册正确合并；保存前重新解析完整消息。

## Task 8：媒体宫格 UI、缓存与选择恢复

**Files:**
- Create media browser package under `app/src/main/java/com/wangzexiang/quncang/ui/media/`.
- Modify QuickSave navigation and `QuickSaveJobCreator` reuse seam.
- Add Compose/ViewModel/instrumentation tests.

**Steps:**
1. 实现选群、三列宫格、图片/视频筛选、日期跳转、空态和原位重试。
2. 实现可见区域缩略下载（并发 4）、离屏取消、24 MiB LRU 和占位图。
3. 实现单项预览、相册叠层/详情、整组或逐项选择、底部“保存 N 项”。
4. 限制 100 项选择、1000 格/8 MiB read-model；超限给可行动提示。
5. 用 Keystore 加密保存最小选择，24 小时过期；覆盖旋转和进程重建。
6. 保存前消息变化时列出不可用项，允许保存其余项目。

## Task 9：生产分卷 ZIP

**Files:**
- Modify `core-export/VolumePlanner.kt`, manifest models and Zip64 verification.
- Modify `app/.../background/AndroidArchiveGenerator.kt`.
- Modify jobs result integrity/repository; add volume persistence in Task 10 migration.
- Add scale, corruption, SAF failure and interoperability tests.

**Steps:**
1. 为 ZIP 开销上界、相册不拆、超大单项和条目上限写测试。
2. 生成独立卷内 manifest 和全局 `archive-set.json`。
3. 每卷发布后重读长度、SHA 和目录；持久化每卷状态以支持恢复。
4. 结果页显示总卷数、完成卷、损坏卷和逐卷打开/分享。
5. 用 Android/Harmony 文件管理器及桌面常用解压工具验证。

## Task 10：Room v11 归档系列迁移

**Files:**
- Modify Room database/entities/DAOs/migrations in `core-jobs`.
- Modify schema tests and migration fixtures.

**Steps:**
1. 新增 `archive_series`、`series_anchors`、`archive_volumes`。
2. `export_jobs` 增加 nullable `seriesId`、包装策略与卷上限。
3. 保证旧任务为无系列、单 ZIP，迁移前后行为不变。
4. 为账号隔离、CAS、唯一活动增量任务和级联删除写测试。

## Task 11：增量归档引擎与 UI

**Files:**
- Add series repository/coordinator in `core-jobs` and app orchestration.
- Modify message scan and archive setup/result UI.
- Add algorithm, crash/retry and instrumentation tests.

**Steps:**
1. 实现 committed high-water + 32 anchors，不复用一次扫描 cursor。
2. 从最新消息扫描至锚点；锚点缺失时扩大扫描并稳定去重。
3. 同系列串行执行；基线与增量批次都是不可变成果。
4. 只有 COMPLETE 且所有成果复核通过才 CAS 推进水位。
5. PARTIAL/FAILED/CANCELLED 保持原水位并提供重试。
6. UI 明确“保存上次成功后的新消息”和首版不回溯编辑/删除。

## Task 12：独立审查与最终验证

**Steps:**
1. 独立 Agent 审查功能正确性、并发/恢复、隐私、安全、无障碍和 Harmony 兼容风险。
2. 运行全部 JVM、Room migration、Compose、instrumentation、Lint。
3. API 29/31/34/35 覆盖安装、冷启动、登录、网络切换、充电切换、锁屏、force-stop、分享与大任务恢复。
4. 构建最终 Release，验证包名、min/target SDK、arm64、永久签名、证书 pin、APK SHA-256。
5. 更新 `docs/qa/automated-test-matrix.md` 与用户使用说明。

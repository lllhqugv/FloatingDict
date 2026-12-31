# 悬浮词典 FloatingDict

一款面向英语学习者的 Android 悬浮取词工具：把悬浮球拖到屏幕上任意英文评论（如 TikTok、短视频评论）上松手，即可用 DeepSeek 解析整句顺译、关键词高光与语境释义；点选单词还能查看**双层释义**（当前语境义高亮 + 其他常用义），一键收录进生词本，并在主界面用同一套生词本完成**背词卡片**与**四六级造句实战**。

> 当前版本：v3.0（versionCode 3，最低 Android 16 / API 36，debug 签名）

---

## 功能特性

### 1. 悬浮球取词 · 语境词卡

- **悬浮球 + 前台服务**：`WindowManager` 悬浮球可自由拖动，松手自动吸附屏幕边缘，不打断当前应用。
- **无障碍抓词**：松手后通过无障碍服务读取松手坐标处的英文评论文本（只读文本节点，不点击、不修改其他应用内容）。
- **整句分析**：调用 DeepSeek 返回整句顺译直译、整句口语意译与高光关键词；关键词按单词展开，多词短语（如 `figure out`）的每个组成词都会高亮。
- **点词查义**：点击原文任一单词查看当前语境下的精准释义；连续点击相邻单词可合并成短语查询。
- **双层释义**：`当前语境义` 高亮展示，`其他常用义` 以灰字紧跟其后；附带音标、英文平替与 `用法点拨`；存在同义词 / 反义词 / 词根词缀时展示对应扩展信息。
- **发音朗读**：音标旁小喇叭调用系统 TTS（固定美式英语）朗读选中单词。
- **记录到生词本**：词卡内一键「记录关键词」，把单词、双层释义、英文平替与抓词原句完整保存；已收录的单词再次记录会更新释义并保留原 id 与创建时间。

### 1.5 轻点悬浮球 · 输入框英文纠错

- **轻点检测**：悬浮球位移小且按下到松开时间短视为「轻点」，与长按/拖动取词互不干扰。
- **读取聚焦输入框**：通过无障碍服务读取当前聚焦输入框文本（未聚焦、内容为空或没有英文字母时只给出提示，不消耗请求）。
- **AI 纠错卡片**：DeepSeek 返回「翻译起来像 / 哪里怪了 / 修正版 / 一句话总结」四块内容；全对时只显示「✓ 没问题，这句可以直接发」。
- **一键写回 / 撤销 / 复制**：确认后把修正版写回原输入框（去掉加粗标记，光标移到句尾），支持一键撤销恢复原文；目标 App 拒绝无障碍写文本时自动降级为「复制修正版」。卡片以 `FLAG_NOT_FOCUSABLE` 悬浮展示，不抢输入框焦点。
- **非阻塞体验**：检测结果有进程内缓存，同一句重复轻点不重复计费；无障碍开关已开但服务未连上时显示「正在连接」并自动轮询，不要求用户重开。

### 2. 四六级造句实战（词卡第 2 页 & 主界面右页）

- 以当前学习词为目标词，由 DeepSeek 生成四六级真题水准的汉译英题目（15–25 字，提供核心词汇包与英文语序骨架提示）。
- **句式多样性**：内置 16 种句式类型池（单句陈述、因果关系、转折、条件、时间从句、定语修饰、比较、并列、目的、让步、观点表达、现象描述、建议呼吁、定义解释、过程步骤、举例说明），每次「换一题」会挑选最近 5 次未用过的类型。
- **AI 批改（英语造句私教模式）**：
  - **总分**：意思传达 0–4 + 逻辑正确 0–3 + 地道度 0–3，由界面相加得出；
  - **翻译起来像**：从左到右逐字回译 + 1–3 条大白话要点（禁用语法术语）；
  - **修正版**：保留原句骨架只改错处，改动处加粗；
  - **满分例句** 与 **一句话总结**。
- 题目 / 草稿 / 批改结果按目标词缓存，左右翻页不丢；同题同答案命中缓存不重复请求；答案与上一轮满分例句一致时本地直接给 10/10。

### 3. 主界面学习区

- 顶部状态与配置卡片：实时检测**悬浮窗权限**、**无障碍服务**（未开启 / 正在连接 / 已连接三态）与**电池优化忽略**状态，一键跳转系统设置；填写并保存 **DeepSeek API Key**；点击「开启悬浮助手」启动悬浮球。
- 支持申请忽略电池优化（`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`），减少系统清理导致无障碍服务频繁失效；个别 ROM 不支持直接弹窗时回退到电池优化列表手动勾选。
- 左右可滑动的双页学习区：
  - **背词卡片**：双层释义、英文平替、抓词原句、TTS 发音，支持「上一词 / 下一词」与移除；
  - **四六级造句**：直接复用当前学习词出题、作答、AI 批改。
- 底部**可折叠生词本**：查看、搜索（单词或释义）、点选切换当前学习词、删除。生词本为空时背词页展示引导空状态，造句页使用内置四六级高频兜底词。

### 4. 数据持久化

- 生词本使用 **Room** 本地数据库存储（`SavedWordEntity` + `WordDao` + `SavedWordRepository`），`Flow` 驱动界面自动刷新。
- API Key 使用 `MODE_PRIVATE` 的 SharedPreferences 保存在本机；优先使用 App 内保存的 Key，未保存时回退到编译期内置的 `BuildConfig.DEEPSEEK_API_KEY`。

---

## 下载与安装

- 发布页：<https://github.com/lllhqugv/FloatingDict/releases>
- 最新安装包：[FloatingDict-v3.0.apk](https://github.com/lllhqugv/FloatingDict/releases/download/v3.0/FloatingDict-v3.0.apk)

安装要求：

| 项目 | 说明 |
| --- | --- |
| 最低系统 | **Android 16（API 36）**，`minSdk = 36`，`targetSdk = 37` |
| 签名 | debug 签名（仅供自用测试） |
| 其他 | 手机需能访问 `api.deepseek.com`；首次使用需授予悬浮窗、无障碍服务、通知权限 |

安装方式：把 APK 传到手机点开安装（允许未知来源），或连接电脑后执行：

```powershell
adb install -r FloatingDict-v3.0.apk
```

---

## 使用步骤

1. 打开「悬浮词典」，在顶部配置卡片依次**开启悬浮窗权限**、**开启无障碍服务**，并填入自己的 DeepSeek API Key 后保存。
2. 点击「开启悬浮助手」，屏幕边缘出现悬浮球。
3. 切换到任意带英文评论的 App，把悬浮球拖到目标评论上松手，弹出「语境词卡」：
   - 第 1 页展示整句高光关键词、顺译直译、整句口语意译；点选单词可查看语境释义、其他常用义、英文平替与发音；
   - 点击「记录关键词」把单词存入生词本；
   - 左滑（或滑到第 2 页）进入「造句实战」，针对当前词做四六级造句并获取 AI 批改。
4. 在任意 App 的输入框里打完英文后**轻点悬浮球**，弹出「输入纠错」卡片，可一键把修正版写回输入框或撤销；不支持写回时复制修正版手动粘贴。
5. 回到主界面：左页「背词卡片」逐词复习，右页「四六级造句」随时再练；底部可展开生词本进行搜索、切换与删除。

---

## 技术栈

- **语言 / UI**：Kotlin 2.2.10、Jetpack Compose（Material 3、Foundation、HorizontalPager）、Edge-to-Edge
- **架构**：单 Activity + 前台 Service + 无障碍 Service + Compose 悬浮窗宿主（自实现 `ViewTreeLifecycleOwner` / `SavedStateRegistryOwner`）
- **网络**：OkHttp 4.12.0 + Gson 2.13.2（DeepSeek `chat/completions`，`response_format=json_object`）
- **协程**：kotlinx-coroutines-android 1.9.0
- **数据库**：Room 2.8.5（KSP 2.2.10-2.0.2）
- **语音**：Android 系统 `TextToSpeech`（美式英语）
- **构建**：Android Gradle Plugin 9.3.1、Gradle Wrapper、`compileSdk 37` / `targetSdk 37` / `minSdk 36`、Java 11

---

## 项目结构

```text
FloatingDict/
├── app/
│   ├── build.gradle.kts                 # 模块配置：从 local.properties 读取 DEEPSEEK_API_KEY 注入 BuildConfig
│   └── src/main/
│       ├── AndroidManifest.xml          # 权限声明：网络 / 悬浮窗 / 前台服务 / 通知；注册 MainActivity 与两个 Service
│       ├── java/com/example/floatingdict/
│       │   ├── MainActivity.kt          # 主界面入口：顶部权限与 API Key 配置卡片 + 双页学习区
│       │   ├── HomeStudyScreen.kt       # 学习区：背词卡片 / 四六级造句 双页 + 可折叠生词本 + 共享当前学习词
│       │   ├── WordCardContent.kt       # 悬浮窗词卡（第 1 页）：整句分析、点词查义、双层释义、发音、记录
│       │   ├── InputCorrectionCard.kt   # 轻点悬浮球后的输入框纠错卡片：纠错结果展示、一键写回 / 撤销 / 复制
│       │   ├── CetPracticePanel.kt      # 四六级造句面板与状态控制器（出题 / 作答 / 批改 / 缓存）
│       │   ├── FloatingOverlayService.kt# 前台悬浮窗服务：悬浮球拖动吸附 / 轻点纠错 + 独立 Compose 窗口 + 通知
│       │   ├── OverlayComposeView.kt    # 无 Activity 宿主下的 Compose 宿主（自建 Lifecycle / SavedState）
│       │   ├── CommentAccessibilityService.kt  # 无障碍：按松手坐标抓词 + 读取聚焦输入框 + 确认后写回文本
│       │   ├── DeepSeekApiClient.kt     # DeepSeek 接口：整句分析、语境查词、出题、批改、JSON 解析与缓存
│       │   ├── DeepSeekConfig.kt        # DeepSeek 固定配置：BaseUrl、模型名、超时与提示文案
│       │   ├── ApiKeyStore.kt           # 本机 API Key 读写（SharedPreferences，优先用户保存值）
│       │   ├── TtsManager.kt            # TextToSpeech 轻量封装（美式英语）
│       │   ├── AppDatabase.kt           # Room 数据库单例（saved_words）
│       │   ├── SavedWordEntity.kt       # 生词本实体：单词、音标、双语释义、原句等
│       │   ├── WordDao.kt               # 生词本 DAO：观察、搜索、插入/更新、删除
│       │   ├── SavedWordRepository.kt   # 生词本数据仓库：收录去重更新、搜索、删除
│       │   ├── WordBookScreen.kt        # 旧版生词本页面（WordBookTab，当前未被主界面引用）
│       │   └── ui/theme/                # Compose 主题（Color / Theme / Type）
│       └── res/                         # 应用图标、字符串、无障碍服务配置、备份规则等资源
├── gradle/
│   ├── libs.versions.toml               # 依赖版本目录
│   └── wrapper/                         # Gradle Wrapper
├── build.gradle.kts
├── settings.gradle.kts                  # 根项目名「悬浮词典」，包含 :app
├── gradle.properties
├── CLAUDE.md                            # 项目开发规矩（迭代约束）
├── .gitignore                           # 忽略 build/、.gradle、local.properties 等
└── README.md
```

---

## 核心文件说明

| 文件 | 作用 |
| --- | --- |
| `MainActivity.kt` | 应用入口。顶部配置卡片负责悬浮窗 / 无障碍 / 通知权限状态检测与跳转、DeepSeek API Key 保存、「开启悬浮助手」按钮；下方挂载 `HomeStudyArea`。 |
| `HomeStudyScreen.kt` | 主界面学习区：`HomeStudyState` 统一维护「当前学习词」，背词卡片与造句页共享；包含 `WordBookPanel` 可折叠生词本。 |
| `WordCardContent.kt` | 悬浮词卡的完整 UI 与状态：整句分析请求、关键词高亮、选区查词（LruCache）、双层释义展示（含同义词 / 反义词 / 词根词缀）、TTS 发音、记录关键词；第 2 页挂载造句面板。 |
| `InputCorrectionCard.kt` | 输入纠错卡片：展示「翻译起来像 / 哪里怪了 / 修正版 / 一句话总结」，提供「一键纠正（写回输入框）」「撤销」「复制修正版」互斥操作区；全对时只显示确认提示。 |
| `CetPracticePanel.kt` | 造句实战 UI 与 `CetPracticeController`：出题/批改协程、按词缓存、换一题轮次控制、最近 5 次句式去重、满分例句本地判定。 |
| `FloatingOverlayService.kt` | `specialUse` 前台服务：维持通知、创建可拖动悬浮球、松手坐标吸附、轻点检测（位移小且时长短走输入纠错）、弹出/收起词卡与纠错卡片窗口。 |
| `OverlayComposeView.kt` | 给 `WindowManager` 悬浮窗使用的 Compose 宿主，解决无 Activity 时 `ViewTreeLifecycleOwner not found` 问题。 |
| `CommentAccessibilityService.kt` | 按松手坐标遍历当前应用窗口文本节点匹配英文评论；读取当前聚焦输入框文本；用户确认后通过 `ACTION_SET_TEXT` 写回修正版并把光标移到句尾。 |
| `DeepSeekApiClient.kt` | 封装 DeepSeek Chat Completions 请求、提示词、JSON 解析与异常；提供 `analyzeComment`、`lookupWordInContext`、`generateCetSentenceChallenge`、`evaluateCetTranslation` 与输入框纠错等接口。 |
| `DeepSeekConfig.kt` | 接口地址 `https://api.deepseek.com/`、模型 `deepseek-chat`、连接/读写超时与缺省提示文案。 |
| `ApiKeyStore.kt` | API Key 本机存储（`MODE_PRIVATE` SharedPreferences），用户保存值优先于编译期内置值。 |
| `TtsManager.kt` | 文本转语音封装：异步初始化时暂存待读文本、错误 Toast 降级、`release()` 释放引擎。 |
| `AppDatabase.kt` / `WordDao.kt` / `SavedWordEntity.kt` / `SavedWordRepository.kt` | Room 数据层：生词本表 `saved_words` 的实体、观察/搜索/增删改与去重更新逻辑。 |
| `ui/theme/*` | Material 3 主题配色与字体定义。 |
| `app/build.gradle.kts` | 依赖声明；从根目录 `local.properties` 读取 `DEEPSEEK_API_KEY` 并注入 `BuildConfig`（未配置时为空串，不影响编译）。 |

---

## 自行构建

环境要求：Android Studio（含 Android SDK Platform 37）与 JDK 21（项目自带 Gradle Wrapper）。

1. 在项目根目录创建 `local.properties`（不入库）：

```properties
sdk.dir=C\:\\Users\\<你的用户名>\\AppData\\Local\\Android\\Sdk
# 可选：编译期内置 DeepSeek Key；也可在 App 内填写保存
DEEPSEEK_API_KEY=sk-xxxxxxxxxxxxxxxx
```

2. 编译 debug 包：

```powershell
.\gradlew.bat assembleDebug
```

产物位于 `app\build\outputs\apk\debug\app-debug.apk`。

3. 安装到设备：

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

> 若要在低于 Android 16 的设备上运行，需要把 `app/build.gradle.kts` 中的 `minSdk` 调低后自行重新编译。

---

## 权限与隐私说明

- **悬浮窗（SYSTEM_ALERT_WINDOW）**：显示悬浮球与词卡窗口。
- **无障碍服务**：松手取词时读取当前应用窗口的可见文本节点并按坐标匹配；轻点悬浮球时读取当前聚焦输入框文本，经用户点击「一键纠正」后才写回该输入框；不执行点击、不改写其他应用内容。
- **忽略电池优化（REQUEST_IGNORE_BATTERY_OPTIMIZATIONS）**：可选开启，减少系统清理导致无障碍服务失效。
- **通知（POST_NOTIFICATIONS）**：悬浮助手前台服务常驻通知。
- **网络（INTERNET）**：抓取到的评论文本与查词/出题/批改请求会发送到 DeepSeek 接口（`api.deepseek.com`）用于返回解析结果。
- **API Key**：只保存在本机 SharedPreferences 或未入库的 `local.properties`；仓库代码中不包含任何密钥。
# 卡片隐形 (RecentsGuard)

在**无 Root** 的 Android 上，把指定应用的「最近任务」卡片藏起来，同时**不杀掉它的进程**。

基于 Shizuku 实现，适用于 Android 8.0 ~ 16（API 26+）。

---

## 它解决什么问题

国产 ROM 普遍把「最近任务里划掉卡片」做成了「杀死应用」。对代理、同步、音乐这类需要常驻的应用很不友好。

系统本身有个原生机制可以只隐藏卡片、不动进程：`FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS`。但官方没有提供任何第三方接口去给**别人**的任务加这个 flag —— `AppTask.setExcludeFromRecents()` 的权限校验只放行 uid 0 和 1000，Shizuku 的 shell(2000) 也会被拒绝。

**唯一的合法路径**：在任务的 base intent 上，于**创建时**带上这个 flag。

本应用做的事，就是通过 Shizuku 以 shell 身份执行：

```bash
am start -W -f 0x10800000 -n 包名/入口Activity
```

`0x10800000` = `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS`

---

## 原理

### 为什么进程不会死

关键点：**这个 flag 只影响「读取」，不影响「写入」。**

系统的任务筛选发生在读路径上。`RecentTasks.isInVisibleRange()` 里：

```java
if (isExcludeFromRecents) {
    // 只有它自己是栈顶那个可见任务时，才列出来
    return task.isOnHomeDisplay() && task.getTopVisibleActivity() != null;
}
```

对应的判定结果是：任务仍然完整躺在 `mTasks` 里，`inRecents=true`。`getRecentTasksImpl()` 只是在遍历时用 `continue` 跳过它，**不会调用 `removeTask`，不涉及 `killProcess`**。进程甚至不知道自己「被隐藏」了。

这和「划掉卡片」是本质不同的两条路：

| | 划掉卡片 | excludeFromRecents |
|---|---|---|
| 操作性质 | 写操作，销毁任务 | 读操作，过滤列表 |
| 调用链 | `ATMS.removeTask` → `TaskSupervisor.removeTask` | `getRecentTasksImpl` |
| `killProcess` | `true` | 完全不涉及 |
| 后果 | 进程进三道保活闸门判定 | 进程无感知 |

### 为什么前台时卡片还在

`getTopVisibleActivity() != null` 时返回可见。所以效果是「**切走后隐藏**」，而不是「立刻消失」。这是 AOSP 的设计，不是缺陷。

### 为什么桌面启动不可靠

`setExcludeFromRecents` 改的是 **base intent**，而 base intent 绑定在 task 上。理论上任务复用时新的启动 Intent 不会覆盖它。

**但实践中这个前提经常不成立。** 桌面启动的 Intent 通常带有
`FLAG_ACTIVITY_RESET_TASK_IF_NEEDED`（`0x00200000`）。一旦系统因此执行任务重置，
就会**丢弃 base intent 上积累的修改**，我们加进去的 flag 也随之丢失。
重置后任务的 `rootWasReset` 会变成 `true`。

```
# 重置过的任务（flag 已丢失）
Task{... #35630 A=10520:com.tencent.mm}
  intent={... flg=0x10300000 ...}     ← 无 EXCLUDE_FROM_RECENTS
  rootWasReset=true
```

这是 `ActivityStarter` 的系统行为，第三方无法拦截。因此：

- **从 App 内点「接管」是唯一能可靠建立隐藏状态的方式**
- 接管成功后、且任务未被重置期间，从桌面启动会复用同一任务，flag 有效
- 一旦任务被重置或销毁，隐藏就会失效，需要重新接管

换句话说，**「接管」是一次性动作，不是一次性设置**。

---

## 使用

### 前置

1. 安装 [Shizuku](https://shizuku.rikka.app/)，并通过 ADB 或 Root 启动服务
2. 安装本应用，打开，点「授权 Shizuku」并允许

> **从测试版升级**：0.1.0 早期测试包使用的签名与当前版本不同，
> 如果你的设备上装过测试包，需要先卸载再安装。之后所有版本都可直接覆盖升级。

### 接管单个应用

列表里找到应用，点「**接管**」。成功后 Toast 会显示 `已接管，flag=0x10800000`。

### 日常使用

**不用每次从本应用启动。** 接管一次之后，桌面图标、通知、分享进入都可以，flag 会跟着任务走。

### 什么时候需要重新接管

flag 只在任务存活期间有效。以下情况任务被销毁，会「逃逸」回裸状态：

- 重启手机
- 手动划掉卡片
- `force-stop`
- 系统回收

此时桌面点图标会新建一个**干净任务**，卡片恢复显示，需要再接管一次。

### 已接管页面

查看守护名单、每个应用当前的真实任务状态，勾选后可取消接管。

取消接管**只停止后续巡检**，不删任务、不杀进程。

### 守护巡检

勾选后点「加入守护名单并开启巡检」，会启动前台服务，每 10 秒检查一次。

**注意**：巡检只对**有前台服务**的应用有效。原因见下方限制。

### 隐藏自己

首页有个「隐藏本应用的最近任务卡片」开关，默认关闭。

这一项**不需要 Shizuku** —— `AppTask.setExcludeFromRecents()` 对自己的任务完全合法（`mCallingUid == Binder.getCallingUid()` 即通过）。

---

## 没有 Shizuku 怎么办

**直接回答：隐藏「别人」的应用，没有 Shizuku 做不到。** 这是系统权限边界，不是实现问题。

要让别人的任务带上隐藏标记，必须借 shell 身份执行启动命令。普通应用的 uid 传过去会被 `ActivityTaskManagerService.assertPackageMatchesCallingUid()` 拒绝。

没有 Shizuku 时，本应用还能做两件事：

### 1. 隐藏自己（可用，不需要 Shizuku）

首页的「隐藏本应用的最近任务卡片」开关。原理是 `AppTask.setExcludeFromRecents()`，该接口的校验条件是：

```java
if (mCallingUid != Binder.getCallingUid()
        && SYSTEM_UID != Binder.getCallingUid()
        && ROOT_UID != Binder.getCallingUid())
    throw new SecurityException(...);
```

对自己而言 `mCallingUid == Binder.getCallingUid()` 天然成立，不需要任何特权。

### 2. 兜底启动（成功率有限）

无 Shizuku 时会降级为直接 `startActivity`，带同样的 flag。限制：

- 受后台启动限制（BAL），只能在前台点击的瞬间执行
- 读不到目标应用的任务状态，无法校验
- 跳板 Activity 会吃掉 flag

界面上会明确显示「模式：兜底（无 Shizuku）」，并在点「接管」时弹出说明，而不是让用户以为功能坏了。

### 安装 Shizuku 并不难

Shizuku **不需要 Root**，通过系统自带的「无线调试」即可启动：

1. 安装 [Shizuku](https://shizuku.rikka.app/)
2. 开发者选项里开启「无线调试」
3. 在 Shizuku 里配对并启动

缺点是**重启手机后需要重新激活**（Shizuku 会提供通知栏快捷入口，几秒即可完成）。

---

## 已知限制

### 1. 无前台服务的应用，无法「无损接管」

如果目标应用**正在后台运行且没有前台服务**，本应用会拒绝接管，并提示先划掉卡片。

原因：任务已存在但无 flag 时，要让新 flag 生效，只能先删除任务再重建。而删除任务会走杀进程判定：

```java
// ActivityTaskSupervisor.killTaskProcessesIfPossible
if (!proc.shouldKillProcessForRemovedTask(task)) return;
if (proc.hasForegroundServices()) return;   // 有前台服务才安全
```

`hasForegroundServices()` 为 true 时整批不杀，所以有前台服务的应用可以安全重建。没有的，重建等于强制关闭。

**这是设计选择：宁可放弃，也不杀进程。**

### 2. 跳板 Activity 会吃掉 flag

如果应用的 launcher Activity 只是个跳板，启动后立刻跳转到另一个页面，flag 可能丢失。

本应用已尽量处理：优先选择 `exported` 的入口，并在启动后读回校验。但仍无法覆盖所有 ROM / 应用组合。

失败时会明确提示「任务已建立但 flag 丢失」。

### 3. 未导出的 Activity 无法启动

这是系统级限制，shell 也绕不过：

```
SecurityException: starting Intent ... not exported from uid 10521
```

如果应用的所有 launcher 入口都未导出，本应用会直接拒绝并说明原因。

### 4. 兜底模式的局限

Shizuku 不可用时，会降级为直接 `startActivity`。此模式下：

- 受后台启动限制（BAL）约束，只能在前台点击瞬间执行
- 读不到任务状态，无法校验
- 成功率显著低于 Shizuku 模式

界面上会显示「模式：兜底」作为提醒。

### 5. 重启后需重新接管

任务表在重启时重建，flag 不保留（这是预期行为，不是 bug）。

### 6. 任务存活但 flag 已丢时，无法就地修复

如果任务仍然存在、进程也还活着，但 flag 因为任务重置而丢失，此时：

- 从 App 点「接管」无法修好 —— 任务会被复用，base intent 不能就地修改
- 唯一办法是先划掉卡片（等于结束进程）再重新接管

这是 `base intent` 只在任务创建时写入这一设计决定的直接后果。

---

## 构建

本项目**不使用 Gradle**，因为目标环境是一台 aarch64 的 Android 设备，而 Google 官方发布的 `aapt2` 只有 x86-64 版本（ELF `0x3E`），无法执行。

构建链：

```
aapt v0.2 (系统自带)  +  android-29 资源表   → 资源处理
javac (android-35)                          → 编译
d8 (build-tools 36, java 脚本版)             → 转 dex
zipalign + apksigner                        → 对齐与签名（v2 + v3）
```

```bash
./build.sh
```

产物在 `build/RecentsGuard.apk`。

### 构建环境的差异

源码使用标准写法（`specialUse` + DayNight 主题）。但在 aarch64 上构建时，
`aapt2` 无法运行，脚本会降级到 `aapt v0.2`，而后者读不懂 `specialUse`
（API 34 常量）和自定义主题，因此**降级构建会对 Manifest 的临时副本做替换**，
源码本身保持不变。

| 项目 | 标准（CI 产物） | 降级（aarch64 本地产物） |
|---|---|---|
| 前台服务类型 | `specialUse`，不受限时 | `dataSync`，**Android 15+ 满 6 小时会被系统停止** |
| 主题 | 跟随系统深色模式 | 固定浅色 |
| 构建工具 | `aapt2` | `aapt v0.2` |

**请优先使用 GitHub Actions 的产物**，它走完整工具链，没有上述限制。

> 为什么 `dataSync` 会产生实际问题：Android 15 起，`dataSync` 类型的
> 前台服务在 24 小时内累计运行满 6 小时，系统会调用 `onTimeout()` 并强制停止。
> 守护服务因此会在 6 小时后静默失效，卡片重新显现而用户毫无感知。
> 这正是切换到 `specialUse` 的原因。

### Shizuku 依赖（三个都要）

`build.sh` 从本地路径读取：

```
/tmp/shizuku-api/classes.jar        # dev.rikka.shizuku:api
/tmp/shizuku-provider.jar           # dev.rikka.shizuku:provider
/tmp/shizuku-aidl.jar               # dev.rikka.shizuku:aidl
```

没有 Gradle 时需要先手动下载：

```bash
M=https://repo1.maven.org/maven2/dev/rikka/shizuku
curl -sLo api.aar      $M/api/13.1.5/api-13.1.5.aar
curl -sLo provider.aar $M/provider/13.1.5/provider-13.1.5.aar
curl -sLo aidl.aar     $M/aidl/13.1.5/aidl-13.1.5.aar
for f in api provider aidl; do unzip -o -q $f.aar classes.jar -d $f; done
```

然后修改 `build.sh` 顶部的三个变量指向解出的 `classes.jar`。

各依赖缺失的后果：

| artifact | 内容 | 缺失后果 |
|---|---|---|
| `dev.rikka.shizuku:api` | `rikka.shizuku.Shizuku` | 无法调用 |
| `dev.rikka.shizuku:provider` | `ShizukuProvider` | binder 收不到，`pingBinder()` 永远 false |
| `dev.rikka.shizuku:aidl` | `moe.shizuku.server.*` | `Shizuku.<clinit>` 抛 `NoClassDefFoundError` |


**漏掉 `aidl` 会在运行时崩溃**，因为 `moe.shizuku.server` 包不在 `api` 里，
而 `Shizuku$1` 必须继承 `IShizukuApplication.Stub`。

### 签名

密钥默认位于项目根目录 `keystore.jks`（**不在 `build/` 内**，避免被 `rm -rf` 清理）。

> 早期版本曾把密钥放在 `build/` 目录，被清理后每次重建都生成新密钥，导致覆盖安装提示签名不一致。已修复。

可以用环境变量指定密钥位置：

```bash
RG_KEYSTORE=/path/to/your.jks ./build.sh
```

查看当前产物指纹：

```bash
keytool -list -v -keystore keystore.jks -alias rg -storepass recentsguard
```

**注意**：仓库中的 `keystore.jks` 已被 `.gitignore` 排除，不会提交。
自行构建发布版时，请使用你自己的密钥，否则无法覆盖升级他人已安装的版本。

---

## 自动构建与发布

仓库配置了 GitHub Actions（[.github/workflows/build.yml](.github/workflows/build.yml)）。

| 触发条件 | 行为 |
|---|---|
| 推送到 `master` | 构建并上传 APK 到 Actions 产物（保留 30 天） |
| 打 tag（`v*`） | 构建并**自动发布 Release**，APK 可直接下载 |
| Pull Request | 仅构建验证，不发布 |

发版流程：

```bash
git tag -a v0.1.2 -m "说明"
git push origin v0.1.2
```

无需手动上传 APK，CI 会用 tag 名作为版本号。

### 签名密钥

CI 通过仓库的 **Actions Secrets** 注入密钥，不进入代码库：

| Secret 名 | 内容 |
|---|---|
| `KEYSTORE_BASE64` | `base64 -w0 keystore.jks` 的输出 |
| `KEYSTORE_PASSWORD` | 密钥库口令 |
| `KEY_ALIAS` | 密钥别名 |

未配置 `KEYSTORE_BASE64` 时仍可构建，但产出的是未签名 APK。

上传密钥：

```bash
base64 -w0 keystore.jks   # 复制输出，粘贴到 Secrets
```

> 密钥一旦泄露，任何人都能签出可覆盖安装的恶意更新。
> 务必使用私有密钥，且只存放在 Actions Secrets 与你自己的离线备份中。

---

## 权限说明

| 权限 | 用途 |
|---|---|
| `QUERY_ALL_PACKAGES` | 列出可启动的应用 |
| `FOREGROUND_SERVICE` + `_DATA_SYNC` | 守护巡检服务 |
| `POST_NOTIFICATIONS` | 前台服务通知 |
| `RECEIVE_BOOT_COMPLETED` | 开机恢复巡检 |
| `moe.shizuku.manager.permission.API_V23` | Shizuku 通信 |

**本应用不申请 Root，不直接写系统文件。** 后台保护功能在用户确认后通过 Shizuku 为单个应用添加系统 Doze 豁免。

---

## 更新记录

### 0.1.2

修复三个实测发现的问题：

- **守护名单只保存第一个应用**：`SharedPreferences.getStringSet()` 返回内部集合的同一引用，
  原地 `add` 后写回，diff 判定无变化导致静默丢弃。改为读取时复制副本。
- **守护巡检会杀掉目标进程**：原实现用 `cmd activity stack remove` 重建任务。
  改为非破坏性地重新投递带 flag 的启动意图。
- **前台服务启动导致崩溃**：`startForeground()` 请求的类型与 Manifest 声明不一致时抛
  `SecurityException`，且未捕获。改为按类型逐级回退并捕获异常。
- **崩溃日志写不进去**：原先写 `/sdcard/Download/`，Android 11+ 分区存储下普通应用无权写入。
  改到应用私有目录，并同时输出到 logcat。

同时修正了文档中关于「桌面启动不会丢 flag」的错误结论（见上文）。

### 0.1.1

- 前台服务类型从 `dataSync` 改为 `specialUse`：前者在 Android 15+ 有累计 6 小时上限，
  超时后系统强制停止，守护巡检会静默失效。
- 主题改用自定义 `AppTheme`（DayNight + windowNoTitle），跟随系统深色模式。

### 0.1.0

首个发布版本。

---

## 许可

MIT


### 后台保护（降低回收概率）

在「已接管」列表点击应用右侧「后台保护」：

- 查看小米 / HyperOS 的无限制省电、后台自启动和最近任务锁定操作指引。
- 打开目标应用的系统详情或系统电池优化名单，手动配置或撤销设置。
- 明确确认后，通过 Shizuku 添加单应用 Doze 豁免，并读取系统状态验证；失败不会显示成功。

Doze 豁免不等于小米的“无限制”、自启动或后台锁定。厂商设置需手动完成，菜单因 ROM 而异；隐藏卡片前先完成最近任务锁定。移出守护名单不会自动撤销系统设置，请在系统电池优化名单恢复优化。

这些措施可能增加耗电，不能阻止内存不足时的回收。不会轮询拉起目标应用、抢占屏幕、持有永久唤醒锁或关闭全局省电。Android 17 / HyperOS 4 尚需真机验证。

守护巡检已移至独立线程，避免 shell / Binder 等待阻塞主线程；补齐 specialUse 前台服务权限。系统回收守护服务后仍使用原有 START_STICKY 请求恢复，不保证厂商系统一定重启。
---

## 签名与版本升级

本项目 CI 使用仓库 Secrets 中的签名密钥（`.gitignore` 中排除，不进入版本控制）签名。
升级同名 APK 必须使用**同一证书**，否则 Android 系统会拒绝安装（提示「签名不一致」）。

**官方签名证书指纹：**

```
SHA-256: 5a7451dd1cc194decccd844c5ad2aedabb5d41412ce048613afe9bece07b68ed
SHA-1:   7cc2cfb0d2c32330b7c462789a56681529da9a7b
DN:      CN=RecentsGuard, OU=Dev, O=DSH, C=CN
```

安装后可用以下命令验证当前 APK 是否由本证书签名：

```bash
apksigner verify --print-certs RecentsGuard.apk
```


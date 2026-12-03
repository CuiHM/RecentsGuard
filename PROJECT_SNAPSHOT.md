# RecentsGuard 项目快照

> 2026-12-03 · 给下一个对话看的上下文

## 项目信息

- **名称**: 卡片隐形 (RecentsGuard)
- **仓库**: https://github.com/CuiHM/RecentsGuard
- **当前版本**: v0.1.8（已推送 GitHub，CI 构建成功，签名正确）
- **GitHub Secret**: keystore.jks 已加密存 Secrets（KEYSTORE_BASE64 / KEYSTORE_PASSWORD=recentsguard / KEY_ALIAS=rg）
- **keystore.jks**: 在项目根目录，.gitignore 排除，证书 DN: CN=RecentsGuard, OU=Dev, O=DSH, C=CN
- **构建方式**: `git push origin vX.X.X` → GitHub Actions 自动构建 + 解码 Secrets 签名 + 发 Release APK

## 守护逻辑（v0.1.7 最终版）

```
runOnce 每次巡检（10秒间隔）：
  pidof 进程活着
    → task 不存在 或 flag OK → healthy（不动）
    → task 存在 + flag 丢了 → LaunchProxy.setExcluded() 就地补回
  pidof 进程死了
    → am start -f NEW_TASK | EXCLUDE_FROM_RECENTS -n <入口>（唯一兜底路径）

关键决策：
- 用 isProcessAlive() 判断进程死活，而不是只看 task 是否存在
- task 不存在但进程活着 = 本来就没卡片，不需要 EXCLUDE flag
- 进程死了才 am start，会短暂弹 Activity（暂无完美静默拉起方案）
- v0.1.6 尝试过静默拉起（Service/Receiver），实测高德等 App 无可用 exported 组件，已删除
```

## 关键 Bug 历史

| 版本 | Bug | 修复 |
|------|-----|------|
| v0.1.3 | GuardEngine.runOnce() 里 FAILED 分支直接 continue，不兜底 | 统一进 am start 兜底 |
| v0.1.3 | task 不存在也 continue 跳过 | 改成 am start 拉起 |
| v0.1.5 | tryLaunchWithFlag(null, pkg) → resolveLauncherActivity(null) NPE | 传 ctx 而不是 null |
| v0.1.5 | dumpsys activity recents 会过滤 EXCLUDE task → 页面误判"无任务" | TaskScanner.scanAll() 改用 dumpsys activity activities（不过滤） |
| v0.1.6 静默拉起 | 高德等无 exported Service/Receiver，无效 | 全部删除 |
| v0.1.7 守护名单叠加 | addTarget() 只增不减，改 setTargets() 覆盖 + 清勾选但没同步 | v0.1.8 删清勾选 + onResume 从 SP 回拉 |
| v0.1.8 覆盖丢失 | 清勾选导致同页连续勾时先前勾选丢失 | 删清勾选循环 + syncSelected() 从 SP 回拉 |

## 为什么 EXCLUDE task 在 dumpsys recents 里看不见

AOSP `RecentTasks.getRecentTasksImpl()` 遍历 mTasks 时，遇到 `FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS` 的 task 直接 `continue` 跳过。`dumpsys activity recents` 和 Launcher 最近任务 UI 都走这条路径。所以 TaskScanner 改用 `dumpsys activity activities`（全量 dump，不过滤）。

## 版本历史

| Tag | 关键改动 |
|-----|---------|
| v0.1.2 | 基础功能，签名证书指纹加 README |
| v0.1.3 | FAILED 兜底 + 无任务重建 + 10s 轮询间隔 |
| v0.1.4 | PR#1 合并（BackgroundProtection 后台保护 + GuardService HandlerThread），手动还原 GuardEngine am start 兜底 |
| v0.1.5 | 修 tryLaunchWithFlag NPE + TaskScanner.scanAll 绕过 EXCLUDE 过滤 |
| v0.1.6 | 静默拉起（findSilentEntry）+ isProcessAlive 守护重构 + 删诊断扫描按钮 |
| v0.1.7 | 守护名单覆盖式更新 + 删静默拉起（实测无效）+ 文案「接管」→「守护」 |
| v0.1.8 | 修复清勾选导致覆盖丢失 + onResume 从 SP 同步守护勾选状态 |

## 文件结构

```
RecentsGuard/
├── .github/workflows/build.yml    # CI 构建（shizuku 三方依赖自动下载）
├── build.sh                       # 本地可移植构建脚本（无 IDE 环境）
├── keystore.jks                   # 签名证书（.gitignore 排除）
├── README.md                      # 含证书指纹、构建流程、架构说明
├── AndroidManifest.xml            # versionCode=18, versionName=0.1.8
└── app/src/main/java/...
    ├── GuardEngine.java           # ★ 守护巡检核心（v0.1.7 简化版）
    ├── GuardService.java          # 前台服务 + HandlerThread + 10s 轮询
    ├── TaskScanner.java           # scanAll() 用 activities dump，isProcessAlive() pidof
    ├── LaunchProxy.java           # 手动接管 + setExcluded 私有 API + am start 兜底
    ├── MainActivity.java          # 入口：模式指示 + 应用列表 + 加入守护按钮（覆盖式更新）
    ├── ManagedActivity.java       # 守护名单列表 + 取消守护
    ├── ProcessActivity.java       # 后台进程总览（dumpsys activity lru）
    ├── BackgroundProtection.java  # PR#1 新增：Doze 豁免 + 电池优化指引
    ├── ShizukuShell.java          # 反射调用 Shizuku.newProcess 执行 shell 命令
    ├── ShellService.java          # 跨进程服务（TaskService）
    ├── TaskApi.java / TaskService.java / TaskServiceStub.java / ITaskService.java
    ├── SelfHider.java             # 自我隐藏
    └── BootReceiver.java          # 开机自启守护服务
```

## 工作区位置

`/sdcard/DSHWorkspace/RecentsGuard/`（2026-12-03 从 other_space 迁入）

## 已知限制

- **am start 拉起会短暂弹 Activity**：未找到Android "拉起进程但不启动 Activity"的路径。用 exported Service/Receiver 静默拉起要求目标 App 有且允许外部调用，大多数 App 不满足
- **守护不能让没有前台 Service 的 App 保持长期存活**：进程 adj 由系统 OOM 策略决定，RecentsGuard 只能做进程死后的"冷启动补救"
- **dumpsys package 解析可能因 Android 版本差异漏匹配**：findSilentEntry 已删除，不再依赖

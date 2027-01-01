# ZapDrop

基于 root / Shizuku 接管 Android 系统安装流程的第三方安装器。

> **系统限制：本项目仅针对 vivo / iQOO 系统（Android 11+）开发与适配，其他品牌机型不保证生效。**

- 应用名：ZapDrop
- 包名：`com.actctl.installer`
- 当前版本：v13.82（versionCode 90）
- 发布 APK：`ZapDrop-v13.82.apk`（GitHub 发布包 / Releases）
- 最低系统：Android 11（API 30）
- 目标系统：Android 13（API 33）
- 实现：纯 Java + Android 原生组件 + 单文件 WebView 界面，无 Gradle 依赖

## 功能范围

- 接管系统安装请求，由控制器进程执行安装，不再反复跳转系统安装器。
- 无法接管的应用（如第三方 App 私有 `content://` 更新包）直接放行交给系统安装器；在其上方显示旧版同款灵动岛小提示卡，2 秒自动收起，不需要用户确认，也不会被系统安装器窗口覆盖。
- 支持 `.apk` 单包，以及 `.apks`、`.xapk`、`.apkm`、含 APK 的 `.zip` 合集。
- 合集按本机 ABI、屏幕密度和功能模块自动挑选 base / split 分包。
- 支持批量安装，并行安装管道上限 8 路。
- 安装前安全检测：vivo 系统安全引擎、知微本地规则库、巡甲行为规则引擎、可选云端 SHA256 复核。
- 安装成功后按开关自动清理所选路径的原始安装包，覆盖升级安装同样生效。
- 自动发现 `Android/data` 更新包：控制器常驻监听当前前台 App 的 `Android/data/<包名>` 目录，发现新写入或被覆盖的 `.apk` / `.apks` / `.xapk` / `.apkm` 后自动走原有确认卡、安全检测、静默安装与清理流程，无需手动选择，也不新增页面或界面控件。
- 安装记录、设置项均保存在本机。
- 设置页「获取更新」请求 GitHub Releases 最新发布接口检测版本，发现新版本后可跳转下载 APK。

## 工作原理

### 1. 提权与控制通道

`CtlUtil` 统一封装提权通道，优先级为：

1. root 直连（`su`，uid 0）
2. Shizuku 运行在 uid 0
3. Shizuku shell 身份（uid 2000）

激活时通过通道以以下方式拉起独立控制器进程：

```text
CLASSPATH=<应用 APK> app_process /system/bin --nice-name=actctl com.actctl.installer.CtlMain
```

`CtlMain` 启动 `CtlCore` 后停在主 Looper 上保活。`CtlCore` 实现并注册 `android.app.IActivityController`，通过 Binder 拦截系统启动安装器的请求（`activityStarting`），从而在系统安装界面出现前接管安装流程。

App 进程与 `actctl` 控制器之间通过应用外部目录下的命令队列文件通信：

```text
/storage/emulated/0/Android/data/com.actctl.installer/files/ctl/in/
```

每次安装生成独立 token 和 `<token>.cmd` 命令文件，控制器消费命令并执行安装；安装结果通过 `PackageInstaller` 会话回调、结果文件与广播回传给 App 进程。

### 2. 安装请求处理与接管

1. `InstallActivity` 接收 `VIEW`、`SEND`、`SEND_MULTIPLE` 等安装 Intent，支持 `file://`、`content://` 和批量分享。
2. 安装包被暂存到应用目录，同时解析应用名、包名、版本、体积、图标等基础元数据，并按 `包名|versionCode|大小` 去重。
3. 同一会话内重复打开安装包会追加到现有批量队列，而不是新开确认流程。追加采用「显示优先」：先按文件名/大小占位入列并刷新确认卡（120ms 内显现），大包复制、包信息解析与图标加载在后台完成后原地补全该图标；准备期间点「安装」会记住请求，全部准备完成后自动继续。
4. 用户确认后，会话数据交给前台服务 `InstallService`。服务通知控制器创建 `PackageInstaller` 会话并写入命令文件，同时维护进度、超时与结果状态。
5. 无法接管的场景（例如只把 `content://` 临时授权给系统安装器的第三方更新）直接放行原始 Intent 给系统安装器：控制器等系统安装器到前台后，用真实 Activity 小窗口在安装器上方显示一张旧版同款灵动岛小提示卡，2 秒后自动缩回消失，不需要用户确认，也不受系统安装器窗口 `HIDE_NON_SYSTEM_OVERLAY_WINDOWS` 压盖影响。提示卡只拉起一次，不在安装器切页时重复 `am start`，避免出现弹窗两次或收起后再次弹出。

### 3. 安装包合集解析

`PackageBundles` 处理分包合集：

- 格式识别：扩展名匹配 `.apks` / `.xapk` / `.apkm` / `.zip`，或压缩包内包含 `base.apk` / `base-master.apk` / `manifest.json` / `info.json` / `toc.pb` 等标记。
- APKS：解析 `base.apk` 或 `base-master.apk`，以及 `split_config.*.apk` 配置分包和功能模块分包。
- XAPK：读取 `manifest.json` 中的 `split_apks` 列表。
- APKM：读取 `info.json`，解析 base 与 `split_config.*.apk`。
- 分包筛选：在存在多个 ABI 分包时按 `Build.SUPPORTED_ABIS` 顺序匹配；密度分包按与设备 `densityDpi` 差值最小（差值相同取更高档）选择；普通功能模块分包直接保留。
- 最终将选中的 base + split APK 一并交给 `PackageInstaller` 多 APK 会话安装。

### 4. 批量安装调度

`InstallService` 与 `CtlCore` 两侧均设置 `MAX_PARALLEL_INSTALLS = 8`：

- 系统 `PackageInstaller` 同时活跃会话上限约为 10，保留 2 个余量避免创建会话时报 `Too many active sessions`。
- `InstallService` 负责队列管理、任务派发、进度汇总和结果通知。
- `CtlCore` 使用固定线程池（线程名 `actctl-ctl-install-*`）并行执行每个 `pm` 安装会话。

### 5. 安装前安全检测

`CloudScan` 汇总多个检测源，整体流程为：

1. 解析安装包元数据：包名、版本、签名证书 SHA256、权限列表、导出组件、`targetSdk`、`debuggable` 标记等；必要时按需扫描 Dex 特征字符串。
2. 可信来源判断：由官方应用商店直接转交安装，或与已安装应用同包名同签名（官方更新）时标记为可信来源。
3. 多引擎检测：
   - **vivo 系统安全引擎**：vivo / iQOO 设备绑定 `com.iqoo.secure` 的 `VirusScanService`，复用系统安装器同款检测能力（360/QVS、AVL、Avast、VivoCloudEngine 及诈骗 / 工信部规则）。
   - **知微本地引擎**：`ZhiweiScanner` / `ZhiweiDb` 使用内置规则库，覆盖恶意包名、落地文件名、签名 MD5、应用名关键词、危险权限评分、可信白名单、AV 哈希与字符串规则；特征库首启从 `assets` 播种到 `filesDir/zhiwei`，支持从上游仓库更新 `rules.txt` 与 `sha256.lst`。
   - **巡甲本地规则引擎**：`ShieldPatrolScanner` 内置 28 条行为规则，按权限、导出组件、Dex 特征串、动态加载、调试标志、`targetSdk` 等维度计算 100 分制评分。
   - **云端风险库回退**：系统安全服务不可用时，调用 vivo 公开检测接口。
4. 风险分级：安全 / 中风险 / 高风险。中高风险在安装前要求用户二次确认；安装记录保留风险级别并在卡片上做简洁标记。
5. 可选云端哈希复核：`ZhiweiCloud` 仅在本地判定可疑时触发，只上传 APK 的 SHA256，不上传样本本体；MalwareBazaar 与 VirusTotal 需要自备 API Key，未填写或请求失败时静默降级，不阻塞安装。

### 6. 安全检测来源说明

ZapDrop 自身不实现病毒库或杀毒引擎，安全检测能力主要借用以下来源：

- **vivo / iQOO 系统安全服务**：调用系统自带的 `com.iqoo.secure` / `VirusScanService`，底层聚合 360/QVS、AVL、Avast、VivoCloudEngine 以及诈骗、工信部规则等系统能力，检测逻辑与系统安装器一致。
- **知微安全（zhiwei-security v1.11.0）**：本地离线查杀逻辑与国内规则库移植来源，项目地址：[mingxiozsg-star/zhiwei-security](https://github.com/mingxiozsg-star/zhiwei-security)。包括恶意包名、落地文件名、签名 MD5、权限评分、可信白名单、LovelaceAV 哈希与字符串规则等，规则库支持从该仓库更新。
- **巡甲卫士（ShieldPatrol v1.0.0）**：本地行为规则引擎移植来源，使用其 28 条检测规则、100 分制评分逻辑、恶意哈希库和自定义规则格式。
- **MalwareBazaar（abuse.ch）与 VirusTotal**：可选的云端 SHA256 复核来源，仅在用户填写自有 API Key 且本地判定可疑时调用。
- **vivo 云端风险库接口**：系统安全服务不可用时使用的公开风险检测接口回退。

### 7. 自动清理安装包

`ApkCleanup` 在暂存阶段记录原始安装包信息，安装成功后执行清理：

- 记录来源 `content://` URI、尝试解析并缓存共享存储真实路径，以及 DocumentsUI 显示文件名。
- 清理时先尝试 `ContentResolver.delete`；失败则对解析出的共享存储路径执行删除。
- 兼容 DownloadsProvider 的 `msf:` 文档 URI 与部分文件管理器 URI：可通过 `_data`、`/proc/self/fd` 软链、MediaStore Downloads 回查（必要时借用 root / Shizuku 通道查询），仍解析不到时仅对下载目录文档按唯一显示文件名兜底。
- 仅删除用户所选路径的原始安装包，不删除应用自身暂存目录或其他应用文件；清理失败只记录日志，不影响安装结果。
- 覆盖升级安装同样在成功后执行清理。
- `Android/data` 对普通 App 进程不可见、无法直接 `stat`，清理时统一通过 Root / Shizuku shell 通道执行 `rm` 并复核文件状态。

### 8. Android/data 更新包自动发现（v13.79）

不少第三方应用会把下载的更新包放在 `/storage/emulated/0/Android/data/<自己的包名>/` 下，而 Android 14+ 普通 App 进程无权限读取该目录。ZapDrop 不新增浏览页面或界面控件，由 `CtlCore` 的常驻监听线程自动处理：

1. 控制器以 Root 或 Shizuku shell 身份运行；Shizuku 需通过 ADB / 无线调试启动（uid 2000，自带 `ext_data_rw` 附加组），才能读取各应用的 `Android/data` 目录。
2. 监听线程每秒读取当前前台应用包名，只扫描它自己的 `Android/data/<包名>` 目录（`.apk` / `.apks` / `.xapk` / `.apkm`），首次进入某应用时把已有文件记为基线，避免旧文件打扰。
3. 之后新出现、或同名但大小/修改时间发生变化的安装包，连续稳定 0.7 秒后由控制器复制到 `ctl/in/<token>.apk`，再通过 `am start` 拉起原有的 `InstallActivity` 确认卡。
4. 确认卡照常执行安全检测（含原始文件名核对）、静默安装；安装成功后按原路径清理 `Android/data` 中的原包，同名覆盖升级同样生效。
5. 若原应用的安装 Intent 与自动发现同时命中原包，控制器按原包路径做认领去重，只弹一张确认卡；复制期间源文件仍在变化则放弃本次暂存并稍后重试。

## 权限说明

| 权限 / 能力 | 用途 |
| --- | --- |
| root 或 Shizuku | 启动控制器进程，接管并执行安装 |
| `SYSTEM_ALERT_WINDOW` | 显示悬浮确认、进度与结果层，以及侧边按键悬浮条 |
| `POST_NOTIFICATIONS` / `FOREGROUND_SERVICE` | 安装前台服务与进度通知 |
| `QUERY_ALL_PACKAGES` | 读取应用名称、图标、版本等信息 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 防止后台安装被冻结或中断 |
| `REORDER_TASKS` | 无法接管时切回原应用任务栈 |
| `INTERNET` / `ACCESS_NETWORK_STATE` | 更新规则库、GitHub 检查更新、可选云端哈希复核、vivo 云端风险库回退 |
| `moe.shizuku.manager.permission.API_V23` | Shizuku 通道 |

## 源码结构

```text
app/
├─ ZapDrop-v13.82.apk            # 可直接安装的发布包
├─ AndroidManifest.xml           # 清单、权限、Intent 入口与版本号
├─ build_apk.ps1                 # PowerShell 构建脚本
├─ update.json                   # 更新检测清单（最新版本号与 APK 下载地址）
├─ assets/
│  ├─ app.html                   # 单文件 WebView 界面
│  ├─ zhiwei_rules.txt           # 知微内置规则
│  └─ zhiwei_sha256.lst          # 知微内置哈希库
├─ res/
│  ├─ drawable/ic_launcher.png
│  └─ values/                    # 颜色与样式
├─ libs/                         # Shizuku API 13.1.5 相关 classes.jar
└─ src/
   ├─ android/app/IActivityController.java
   ├─ androidx/annotation/...
   └─ com/actctl/installer/
      ├─ LauncherActivity.java      # 主界面、JS 桥接与 GitHub 更新检测
      ├─ InstallActivity.java       # 安装 Intent 入口、暂存与元数据解析
      ├─ InstallService.java        # 安装前台服务、并发调度、进度与结果
      ├─ CtlMain.java / CtlCore.java# 控制器入口、IActivityController 与安装执行
      ├─ CtlUtil.java               # root / Shizuku 通道与控制器进程管理
      ├─ PackageBundles.java        # APKS / XAPK / APKM / ZIP 合集解析与分包选择
      ├─ ApkCleanup.java            # 安装成功后清理原始安装包
      ├─ IslandOverlay.java         # 顶部悬浮层总控
      ├─ StackCardView.java         # 叠片动效卡片
      ├─ IslandWidgets.java         # 悬浮层小组件
      ├─ SideOverlay.java           # 侧边音量键悬浮条与按键拦截
      ├─ OverlayResult.java         # 安装结果悬浮卡片
      ├─ CloudScan.java             # 安全检测调度与元数据采集
      ├─ VivoScanClient.java        # vivo 系统安全引擎客户端
      ├─ ZhiweiScanner.java         # 知微本地检测引擎
      ├─ ZhiweiDb.java              # 知微规则库
      ├─ ZhiweiCloud.java           # 云端 SHA256 复核
      ├─ ShieldPatrolScanner.java   # 巡甲行为规则引擎
      ├─ InstallStore.java          # 偏好设置与安装记录
      └─ ...                        # NoticeService / OfferReceiver / ResultSink 等
```

## 构建

### 环境要求

- Windows + PowerShell 7
- JDK 17
- Android SDK：
  - build-tools `36.1.0`（`aapt2`、`d8`、`zipalign`、`apksigner`）
  - platform `android-36.1`（`android.jar`）

### 构建命令

脚本自动读取 `AndroidManifest.xml` 中的 `versionCode` / `versionName`，并优先使用环境变量 `JAVA_HOME`、`ANDROID_HOME` / `ANDROID_SDK_ROOT`：

```powershell
pwsh -NoProfile -File .\build_apk.ps1
```

也可以显式传入参数：

```powershell
pwsh -NoProfile -File .\build_apk.ps1 `
  -Jdk "C:\Program Files\Java\jdk-17" `
  -AndroidSdk "$env:LOCALAPPDATA\Android\Sdk" `
  -BuildToolsVersion "36.1.0" `
  -PlatformVersion "android-36.1"
```

产物输出到工程根目录下的 `actctl-installer.apk`。

> 脚本首次构建会自动生成 `dbg.keystore` 调试签名。正式分发前请替换为自己的发布签名密钥，并避免把私钥提交到仓库。

## 隐私与网络

- 无账号系统、广告 SDK 或统计埋点。
- 设置项与安装记录只保存在本机 `SharedPreferences`，卸载后清除。
- 联网功能仅包括：知微规则库更新、GitHub Releases 更新检测、可选云端 SHA256 复核（MalwareBazaar / VirusTotal，需自备 Key）、vivo 云端风险库回退。
- 云端哈希复核只提交 SHA256，不上传 APK 本体。
- 应用内「获取更新」的更新路径：先读取仓库 `update.json`（`raw.githubusercontent.com` 与 `cdn.jsdelivr.net` 双通道），失败时回退 `https://api.github.com/repos/qi-yv/ZapDrop/releases/latest`；读取最新版本号与 APK 下载地址后与当前版本比较，发现新版本时点击卡片跳转下载 APK，已是最新版本时提示当前版本。

## 已知限制

- 本项目仅对 vivo / iQOO 系统生效，其他品牌机型不在支持范围内。
- 必须拥有 root 或已激活的 Shizuku 才能使用安装接管功能。
- 部分应用只把私有 `content://` 临时授权给系统安装器，此类安装包只能回退给系统安装器处理。
- vivo / iQOO 系统上的接管与系统安全引擎适配最完整，不同系统版本或机型可能存在差异。
- 安全检测结果仅供参考，不替代专业安全软件。
- 安装记录最多保留最近 40 条。

## 第三方组件与安全检测致谢

- [Shizuku](https://github.com/RikkaApps/Shizuku) API 13.1.5：提供高权限通道。
- **知微安全 zhiwei-security v1.11.0**（[mingxiozsg-star/zhiwei-security](https://github.com/mingxiozsg-star/zhiwei-security)）：知微本地检测逻辑、国内规则库与哈希库来源，遵循上游仓库许可。
- **巡甲卫士 ShieldPatrol v1.0.0**：本地行为规则引擎（28 条规则、评分与恶意哈希库）来源。
- **vivo 系统安全引擎 / 云端风险库**：vivo / iQOO 系统提供的 `VirusScanService` 与公开云检测接口。
- **MalwareBazaar（abuse.ch）与 VirusTotal**：可选云端 SHA256 复核服务。

## 开源许可

正式发布前请在仓库根目录补充 `LICENSE` 文件（例如 MIT、Apache-2.0 或其他协议），并确认 `libs/` 中第三方组件的许可与署名要求，以及内置规则库的再分发许可。未附带 `LICENSE` 前默认保留所有权利。

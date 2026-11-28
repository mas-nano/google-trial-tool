# Google AI Trial Tool

内容为转载，来自q群797481450
这次的会封号 ，涉及工具调用，慎用


通过 Frida 注入 Google One 进程调用 BillingClient API，发现并激活隐藏的 $0 免费试用。

## 前提条件

| 组件 | 说明 |
|---|---|
| **MuMu 模拟器** | 已启动，已登录 Google 账号，已绑定付款方式 |
| **adb** | 在 PATH 中，或设置 `ADB_PATH` 环境变量 |
| **frida** (host) | `pip install frida==16.7.19 frida-tools==13.7.1`，**必须与设备端版本完全一致** |
| **frida-server** (device) | [16.7.19 / android-arm64](https://github.com/frida/frida/releases/download/16.7.19/frida-server-16.7.19-android-arm64.xz)，推送到设备 `/data/local/tmp/frida-server` 并赋予执行权限，**必须以 root 运行** |
| **module.apk** (device) | BillingClient + BillingBridge，推送到 `/data/local/tmp/module.apk`（仓库已附带，也可自己构建，见下节） |
| **Google One** | 设备上已安装 (`com.google.android.apps.subscriptions.red`)，版本需含 arm64-v8a |

## 设备准备

```bash
# 连接 MuMu（MuMu Pro 的端口不固定，先 adb devices 看实际端口）
adb connect 127.0.0.1:16384

# frida-server 16.7.19（MuMu 是 arm64-v8a；host 与 device 版本必须完全一致）
# 全部版本与架构: https://github.com/frida/frida/releases/tag/16.7.19
curl -LO https://github.com/frida/frida/releases/download/16.7.19/frida-server-16.7.19-android-arm64.xz
xz -d frida-server-16.7.19-android-arm64.xz
adb push frida-server-16.7.19-android-arm64 /data/local/tmp/frida-server
adb shell "chmod 755 /data/local/tmp/frida-server"

# 启动前必须有 root：MuMu Pro → 设置 → 其他 → 打开 ROOT，重启模拟器，然后
adb root
adb shell "setsid /data/local/tmp/frida-server -D >/data/local/tmp/fs.log 2>&1 &"

# module.apk（见下节）
adb push module.apk /data/local/tmp/module.apk
```

没有 root 时 frida 会报 `need Gadget to attach on jailed Android`：MuMu 默认 `ro.debuggable=0`，`frida-server` 以 shell 身份跑无法 attach 其他进程。

### Google One 怎么装

MuMu 上的 Play 商店**装不了任何应用**：安装请求会被模拟器自己的 installer hook 拦掉，表现为
`InstallerException: Status: 1010` / `failure_reason: "Session was abandoned"`。所以只能手动下载再 sideload：

```bash
adb install -r com.google.android.apps.subscriptions.red_<版本>_minAPI28\(arm64-v8a\)\(nodpi\).apk
```

选包时注意 ABI：MuMu 只报 `arm64-v8a`（没有 x86 native bridge），下到 `x86_64` 的包会报
`INSTALL_FAILED_NO_MATCHING_ABIS: res=-113`。

## module.apk 怎么来

仓库里附带编译好的 `module.apk`（约 155 KB，由 `module-src/` 通过 `build-module-apk.sh` 生成），直接用即可；改了 `BillingBridge.java` 或要换 billing 版本时再重新构建。frida 脚本用 `DexClassLoader` 从它里面加载类，所以它只需要是一个内含 `classes.dex` 的 zip，不需要安装、不需要签名。

它装了两样东西：

| 内容 | 作用 |
|---|---|
| `com.android.billingclient.*` | Play Billing 库（Google One 自己只带了 `Purchase`/`SkuDetails`，没有 `BillingClient`） |
| `com.frida.module.BillingBridge` | 完整流程：连接 → 查询 → 选试用 → 拉起支付弹窗，源码在 `module-src/` |

```bash
./build-module-apk.sh          # -> ./module.apk (约 155 KB)
./build-module-apk.sh 7.1.1    # 指定 billing 版本
```

脚本做的事：下载 `com.android.billingclient:billing:7.1.1` 的 AAR → 取出 `classes.jar` → `javac` 编译 `BillingBridge` → 用 build-tools 的 `d8 --min-api 21` 把两者一起转成 `classes.dex` → 打包成 zip → 用 `dexdump` 校验类确实在里面。

### 为什么监听器写在 Java 里

BillingClient 在自己的执行线程（`PlayBillingLibr`）上回调监听器。如果监听器是 Frida 的 `Java.registerClass` 代理，从那个线程进入代理就会让整个进程 SIGSEGV：

```
#00 pc <unknown>                                  ← 跳进了未映射地址
#01 art_quick_generic_jni_trampoline+148
#03 com.android.billingclient.api.zzba.zzc+42     ← invokeinterface onBillingSetupFinished
```

同样的代理从 JS 里调、或者从普通后台线程调都正常，只有 BillingClient 那条线程会崩。所以监听器改成真正的 Java 类（`BillingBridge`），Frida 只负责加载 dex、拿 Activity、调用 `BillingBridge.run(...)`。所有输出仍然打到 logcat tag `AutoTrial`，`auto-trial.sh` 的解析逻辑不用改。

**版本必须是 7.x，不能用 8.0.0+**：`BillingBridge` 调用的是无参 `BillingClient.Builder.enablePendingPurchases()`，该重载在 8.0.0 里被移除（改成必须传 `PendingPurchasesParams`），装 8.x 会编译失败。

依赖：Android SDK 的 `build-tools`（`d8` / `dexdump`）+ `platforms`（`android.jar`）、JDK 17+、`curl`、`unzip`、`zip`。

## 用法

```bash
# 列出当前账号所有可用试用
./auto-trial.sh --list

# 激活 Pro (5TB, $19.99/mo) 3个月免费试用
./auto-trial.sh --product pro --dur 3mo

# 激活 Pro variant (5TB, $19.99/mo) 12个月免费试用 ★推荐
./auto-trial.sh --product pro12 --dur 12mo

# 激活 Ultra 20x (30TB, $199.99/mo) 12个月免费试用
./auto-trial.sh --product 20x --dur 12mo

# 激活 Ultra 5x (20TB, $99.99/mo) 6个月免费试用
./auto-trial.sh --product 5x --dur 6mo

# 自动选最长试用（默认最高档）
./auto-trial.sh

# 指定 MuMu ADB 端口
./auto-trial.sh --port 16416 --product pro --dur 3mo
```

### 参数

| 参数 | 说明 | 默认值 |
|---|---|---|
| `--list` | 只列出试用，不激活 | (激活模式) |
| `--product` | `pro` / `pro12` / `5x` / `20x` / `auto` / `g1.*` 完整 ID | `auto` |
| `--dur` | `1mo` / `3mo` / `6mo` / `12mo` / `longest` | `longest` |
| `--port` | MuMu ADB 端口 | 自动扫描 |
| `--adb` | adb 路径 | 自动检测 |

### 环境变量

| 变量 | 说明 |
|---|---|
| `ADB_PATH` | adb 可执行文件路径 |
| `FRIDA_SCRIPT` | frida-auto-trial.js 路径（默认同目录） |
| `FRIDA_SERVER_PATH` | 设备上 frida-server 路径（默认 `/data/local/tmp/frida-server`） |
| `MODULE_APK_DEVICE` | 设备上 module.apk 路径（默认 `/data/local/tmp/module.apk`） |

## 产品 ID 对照

| 别名 | 产品 ID | 容量 | 月费 | 试用 |
|---|---|---|---|---|
| **pro12** ★ | `g1.2tb.ai.subs_variant` | 5TB | $19.99 | 6/12 月 |
| **pro** | `g1.play.2tb.ai` | 5TB | $19.99 | 3 月 |
| **5x** | `g1.play.20tb` | 20TB | $99.99 | 1/3/6/12 月 |
| **20x** | `g1.play.ai.pro` | 30TB | $199.99 | 1/3/6/12 月 |
| — | `g1.2tb.ai` | 5TB | $19.99 | 无 |
| — | `g1.ai.pro` | 30TB | $199.99 | 无 |
| — | `g1.30tb` | 30TB | $149.99 | 无 |

App 界面"升级"按钮走的是不带试用的 ID（`g1.2tb.ai` 等）。

> **注意**：截至 2026-11-19，Ultra 5x/20x 的试用已封车（offer 被移除）。Pro 有两个产品 ID：
> - `g1.2tb.ai.subs_variant`（别名 `pro12`）：最长 **12 个月**免费，推荐优先使用
> - `g1.play.2tb.ai`（别名 `pro`）：3 个月免费
>
> 注意：Frida ≥ 17 有破坏性变更（Java 桥在 17 里要显式加载），建议使用 Frida **16.7.19**。

## 纯网页方法——不可行

经测试，以下网页端方案均无法绕过 Google Play 的服务端校验：

1. **静态 URL**：`rpctoken`、`_gfid` 和 payments blob 是会话绑定的，过期即失效
2. **Console 脚本改 ear 参数**：页面生成的 ear（25 位）在 `ear[13]` 放产品、`ear[24]` 放完整性签名。签名绑定了原产品，换产品后无论保留还是清除签名，服务端都返回 400
3. **Chrome 扩展 RPC Hook**：社区方案在 `Ngbm` RPC payload 层面拦截，但相关仓库已 404

> **结论**：隐藏试用（`g1.play.2tb.ai`）不在任何页面上展示，网页端无法生成对应的合法 checkout session。唯一可靠方法是通过 Frida 注入 BillingClient API 在设备端发起。

## 注意事项

- 脚本只拉起 Google Play 支付弹窗，需要手动确认（输入密码）
- 试用到期后自动续费，记得提前取消
- 账号必须已绑付款方式且无现有订阅，否则试用不可用
- `launchBillingFlow` 返回 code=0 可能消耗试用资格，即使弹窗未显示
- 全程在模拟器中操作，建议绑定小额余额卡作为安全网

## 文件说明

- `auto-trial.sh` — Shell 启动器，自动检测设备、管理 frida-server、注入脚本、监控结果
- `frida-auto-trial.js` — Frida 注入脚本：找 Activity、加载 module.apk、调用 `BillingBridge.run(...)`
- `module-src/com/frida/module/BillingBridge.java` — 实际流程（连接 / 查询 / 选试用 / 拉起支付弹窗）
- `build-module-apk.sh` — 从 Google Maven 拉 billing AAR + 编译 BillingBridge，生成 `module.apk`



羊毛交流群 t.me/muihbb

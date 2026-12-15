# droidstage

[English README](README.md)

**给云端 AI 助理一双伸进真手机的手——在已 root 的安卓机上跑起真 Debian 13 容器、扛得住 OEM 冻结的 root 守护进程，以及一个 70 KB 零依赖的极薄壳 App（无障碍、通知监听、虚拟屏、黑屏遮罩）。**

它主要面向 Muse 这类自带云端 VM / 常驻沙盒的 AI 助理，也支持网页版 Gemini 等通过 MCP 接入的助理：大脑留在云端做推理、调度和记忆，droidstage 是它在真手机上的身体。它不是面向普通用户的消费级 App，本身几乎没有界面——如果另一头没有 agent，打开它什么也看不到。

> **现状与体量：** 从日用主力机（OnePlus 13 + realme GT7，ColorOS，KernelSU）抽出来的现役方案，其他机型与 ROM 未实测。**强依赖 root**，没有无 root 模式（见 [docs/compatibility.md](docs/compatibility.md)）。最新版本：**App `v0.12.0`**（约 70 KB 纯 Java APK，零第三方依赖、不用 Gradle）+ **`commd v0.3.3`**（约 3 MB Rust 单文件）。

<p align="center">
  <img src="docs/demo.gif" width="300" alt="AI agent 在虚拟屏上操作计算器：启动、点击 7 × 8 = 56，全程不碰物理真屏">
</p>

*上图：agent 经 `commd` 协议在**虚拟屏**上启动计算器并完成点按操作，手机物理真屏全程归主人自己。*

## 它到底解决什么

这套栈的由来很具体：主人上夜班、白天睡觉。手机必须在他睡着时当一个靠谱的无人值守工人，等他拿起手机的瞬间，又得无缝变回一台正常手机：

- **通知变闹钟。** 工作群在随机某一分钟喊一件有时效的事（我们这边是食堂开饭，窗口只有 25 分钟）。人睡着、手机静音就会错过。droidstage 的通知监听在手机休眠时盯着群消息，命中关键词立刻设一个几分钟后的真闹钟——唯一被允许把人叫醒的声音。没有云端轮询，监听、匹配、设闹钟全在本机完成。
- **定时杂活自己跑。** 每日签到、整点抢券、积分任务：agent 唤醒手机，在纯黑遮罩后解锁，在虚拟屏上点完自动回锁，主人全程无感。
- **真屏永远是你的。** 自动化跑在后台虚拟屏上，靠无障碍元素树定位而不是抢占你眼前这块屏；任务中途你拿起手机，没人跟你抢触控。
- **扛得住 OEM 冻结。** ColorOS 这类系统冻后台极狠，普通自动化凌晨三点就悄无声息死了。`service.d` 守护脚本 + `thawkeeper` 保活守护进程与本地桥，`commd` 还能按需解冻并重新拉起壳 App。
- **口袋里的真 Linux。** 完整 Debian 13 arm64（`apt`、`sshd`、`cron`、Python、OCR、编码 agent 都能跑），走手机自己的网络，传感器、通知和双卡离本地桥只有一次调用。

## 黑屏遮罩：AI 解锁，屏幕保持纯黑

Agent 无人值守解锁干活时，物理屏不该把桌面裸露在外。`lock.unlock` 默认自动拉起**纯黑遮罩**（`curtain: "auto"`——只有本次真的解了锁才拉罩；你正在用机时绝不打断；围观调试可传 `curtain: "off"`）：

- 吞掉全部物理触摸并将亮度压到最低；OLED 显示纯黑近乎零功耗，旁人看来手机就像息屏一样。
- 随时可用**自定义四角点按序列**撤罩（3–8 步、无视觉反馈、App 内直接录制，首次使用请改掉默认的 `0,1,2,3`），也可以按电源键熄屏后照常用指纹/面容解锁自动撤罩，或远程调 `curtain.hide`。
- 会话默认短命（20 分钟 TTL）：到期后 `commd` **自动回锁**，不留裸露桌面。
- 它本质上是防窥/防误触遮罩，不是安全锁屏——诚实边界见 [SECURITY.md](SECURITY.md)。

## 连接你的 agent——不需要 VPS

完全不需要买 VPS，也不用折腾公网端口转发。按你的助理形态二选一即可：

1. **自带云端 VM 且支持 Tailscale 的助理（如 Muse）：** 关键在于连接方向——**agent 主动连手机**，永不反过来。手机容器里跑完整 `tailscaled`，`commd` 监听在手机的 tailnet 地址（`tailnet_bind`，如 `100.x.y.z:18710`）。就算助理 VM 上的 Tailscale 客户端只能出站、不能入站，也足够主动发起 TCP JSON-lines 连接直达手机——零 VPS、零中继、零公网入口，Wi-Fi 和移动数据都能用。
2. **进不了 tailnet 且没有 VPS 的网页/沙盒助理（如网页版 Gemini）：** 直接用仓库内置的 [`deploy/cf-worker/`](deploy/cf-worker/) 模板，免费部署到 Cloudflare Workers。手机 `commd` 通过自带的出站 relay WebSocket 连到你的 Worker（Durable Object），Worker 对外暴露带鉴权的 MCP 端点（`phone_call` / `phone_status`），高危工具（`shell`、`linux.exec`、`files.write`、`files.delete`）默认拒绝。

## 与常见方案的取舍对比

现有方案各管一片，droidstage 做了相反的取舍：**真 root、真 chroot、不要桌面**——用 Debian 13 容器扛起全部 Linux 能力，只用最小化的安卓壳 App 补齐容器跨不过去的系统 API。

| | 真 root | 真 Linux 用户态 | 屏幕元素树 | 虚拟屏 | 扛 OEM 冻结 |
|---|---|---|---|---|---|
| **droidstage** | 是 | Debian 13 chroot | 是（无障碍） | 是 | 是（guard + thawkeeper） |
| Termux + proot | 否（假 root） | 是 | 否 | 否 | 否 |
| Shizuku | 否（`shell` 权限） | 否 | 否 | 否 | 部分 |
| Linux Deploy / Droidspaces | 是 | chroot/容器 | 否 | 否 | 否 |
| Rungic | 是 | 偏桌面环境 | 否 | 桌面 | 部分 |

## 快速开始

环境要求：arm64 安卓机、已 root（KernelSU 实测，Magisk / APatch 预期可用）、root 方案自带的 `busybox`、约 2 GB 空闲空间。

> 如果不想自己编译，可以直接从 [Releases](https://github.com/catbreast/droidstage/releases) 页面下载预编译产物（`droidstage-v0.12.0.apk`、`commd-v0.3.3-aarch64` 及 `commd-v0.3.3-aarch64-musl`）。

```sh
# 1. 部署 Debian 容器（在手机上以 root 执行）
sh container/install.sh            # 从 lxc-images 下载 Debian trixie rootfs
cp container/enter.sh /data/local/droidstage/
chmod 755 /data/local/droidstage/enter.sh
/data/local/droidstage/enter.sh cat /etc/os-release

# 2. 编译 commd（任意机器配好 Rust + aarch64 target，或直接用 Release 预编译版）
cargo build --release --manifest-path commd/Cargo.toml \
  --target aarch64-unknown-linux-gnu
# 将二进制文件、参考 commd/config.example.json 改好的配置文件（chmod 600）
# 以及 container/commd-run.sh 放进容器内的 /root/commd/

# 3. 编译并安装壳 App（需 Android SDK: build-tools + platforms;android-35，或直接用 Release APK）
ANDROID_HOME=$HOME/Android/Sdk app/build.sh
adb install -r app/droidstage.apk
# 打开 App：填入与 commd 一致的 local_token，录制自定义黑屏手势，
# 授予无障碍、通知读取、悬浮窗权限，并允许后台运行

# 4. 开机自启与防冻结保活（KernelSU / Magisk service.d）
cp container/service.d/*.sh /data/adb/service.d/
cp container/thawkeeper.sh /data/local/droidstage-thawkeeper.sh
chmod 755 /data/adb/service.d/*.sh /data/local/droidstage-thawkeeper.sh
```

在容器内或经由 tailnet 做一个最小连通测试：

```sh
python3 examples/pcall.py ping '{}'
python3 examples/pcall.py shell '{"cmd": "id; uname -a"}'
python3 examples/pcall.py status '{}'
```

## 架构速览

```
  你 / 你的 agent
        |  TCP JSON-lines（tailnet）或出站 relay WSS，token 鉴权
        v
  commd (Rust, ~5 MB RSS)        <- 以 root 跑在容器内，无惧 App 被冻/被杀
        |
        +-- shell / files / linux.exec     （容器 + 宿主机 root）
        +-- lock.unlock / 按需唤醒          （解冻并重新拉起 App）
        +-- vscreen.*  ------------------> droidstage App（70 KB 纯 Java 极薄壳）
        +-- notify / a11y / curtain  ---->   无障碍、通知监听、虚拟屏、黑屏遮罩
  Debian 13 arm64 chroot  /data/local/droidstage
    enter.sh: busybox unshare(mount/ipc/uts) + proc/sys/dev 挂载 + chroot
    可选 loop 镜像 rootfs（rootfs.ext4）加速开机扫描
  guard + thawkeeper (service.d): 60 秒巡检守护 + 防冻结看门狗
```

踩坑沉淀下来的四条核心设计（详见 [docs/architecture.md](docs/architecture.md)）：

- **守护进程为唯一入口：** `commd` 是唯一的网络端点，安卓 App 只是可随时替换的外设；被系统冻住或杀掉后由 `commd` 按需解冻拉起。
- **TTL + 幂等账本：** 每条命令都带 `id` 和 `deadline_ms`，过期绝不延迟执行，重投只返回缓存结果（重试 `reboot` 绝不会重启两次）。
- **破坏性文件操作走机上审批：** 安全目录之外的写入和删除会弹出手机端审批并带超时保护。
- **元素树优先于纯像素：** `vscreen.see` 同时返回结构化 UI 元素树与后台虚拟屏截图，自动化更快也不抢真屏。

## 安全

这是一套 root 级远程控制栈，请像保管 SSH 私钥一样保管所有 token。`commd` 启动时会拒绝占位/过短 token 以及非回环的本地监听地址，容器目录权限为 `700`，破坏性文件操作需要手机端审批。暴露任何端口前请先阅读 [SECURITY.md](SECURITY.md)。

## 仓库目录

| 路径 | 说明 |
|---|---|
| `container/` | 容器安装/进入脚本、守护进程、thawkeeper、`service.d` 自启脚本 |
| `commd/` | Rust 守护进程：协议、TTL/幂等账本、工具分发、relay 客户端 |
| `app/` | 70 KB 纯 Java 极薄壳 App + 虚拟屏核心 + 黑屏遮罩（不用 Gradle） |
| `deploy/cf-worker/` | 零 VPS Cloudflare Worker 模板（WSS 中继 + MCP 服务） |
| `examples/` | 极简 JSON-lines 命令行客户端（`pcall.py`） |
| `docs/` | 架构设计、机型兼容性与演示录屏 |

## 许可证

MIT。Debian rootfs 在安装时直接从 [linuxcontainers.org](https://images.linuxcontainers.org/) 下载，本仓库不进行再分发。

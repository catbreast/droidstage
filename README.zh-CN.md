# droidstage

**把一台已 root 的安卓手机变成可远程操作的 Linux 盒子：真 Debian 容器、
能扛住 OEM 冻结的 root 守护进程、以及负责无障碍/通知/虚拟屏的极薄壳 App。**

> 状态：从日用机（OnePlus 13 + realme GT7，ColorOS，KernelSU）抽出来的
> 现役栈。其他机型/ROM 未实测。强依赖 root，没有无 root 模式，见
> [docs/compatibility.md](docs/compatibility.md)。

## 为什么

AI agent 和自动化总需要一台能真正“干活”的手机：在本机跑 Linux 工具、
把屏幕看成元素树而不是像素、读通知、在虚拟屏上点按而不抢真屏、
并且在 OEM 冻结器手下活下来。

现有方案各管一片：Termux/proot 是假 root 用户态，Shizuku 是 shell 权限，
Rungic 是桌面。droidstage 做相反的取舍：**真 root、真 chroot、不要桌面**
——Debian 13 arm64 容器，加上一个最小的安卓 App 补容器跨不过去的桥
（无障碍、通知监听、虚拟屏、锁屏输 PIN）。

## 它到底解决什么

这套东西的由来很具体：主人上夜班、白天睡觉，手机必须在他睡着时
当一个可信的无人值守工人，他拿起手机时又得立刻变回正常手机。
按"没有它有多疼"排序的日常用途：

- **通知变闹钟。** 工作群在随机某一分钟喊一件有时效的事（我们
  这边是食堂开饭，窗口 25 分钟），人睡着、手机静音就错过了。
  droidstage 的通知监听在手机休眠时盯着群，匹配到关键词就设一个
  真闹钟——唯一允许把他叫醒的声音。没有云端、不用轮询服务器，
  监听、匹配、闹钟全在手机本机。
- **定时杂活自己跑。** 每日签到、整点抢券、积分任务：agent 唤醒
  手机、在黑屏遮罩后解锁、在虚拟屏上点完、回锁，主人全程无感。
- **真屏永远是你的。** 自动化在虚拟屏上靠无障碍元素树操作，
  不抢你正看着的屏幕；任务中途你拿起手机，没人跟你抢。
- **扛得住 OEM 冻结。** ColorOS 这类系统冻后台极狠，普通自动化
  凌晨三点就悄无声息死了。guard + thawkeeper 保守护进程和桥
  活着，commd 还能按需解冻并拉起 App。
- **口袋里的真 Linux。** Debian 13，apt、sshd、cron、Python、
  OCR、编码 agent 都能跑，走手机自己的网络，Tailscale 可达，
  传感器和双卡离桥只有一个调用。
- **解锁不等于裸露。** agent 无人值守解锁时物理屏纯黑（见下），
  会话结束自动回锁。

> **给谁用：** 主要是给 Muse 这类助理用的——自带云端 VM / 常驻
> 沙盒的 AI agent，需要一双伸进真手机的手。agent 住在云端
> （推理、调度、记忆），droidstage 是它在手机上的身体：容器、
> 守护进程、壳 App，经 commd 协议驱动。它不是消费级 App，
> 基本没有界面——另一头没有 agent，就什么都看不到。

## 黑屏遮罩：AI 解锁，屏幕保持纯黑

Agent 无人值守解锁干活时，物理屏不该把桌面裸露着。`lock.unlock`
默认自动拉起**纯黑遮罩**（`curtain: "auto"`——只有本次真解了锁才拉，
你正在用机时绝不打断，围观调试传 `curtain: "off"`）：

- 遮罩吞掉全部触摸，旁人只看到黑屏以为息屏；OLED 纯黑近零功耗，
  亮度压到最低。
- 你用**自定义四角点按序列**撤罩（3~8 步、零反馈、App 内可录制，
  默认 `0,1,2,3` 首次使用请改），或熄屏后指纹/面容照常解锁自动撤，
  或远程 `curtain.hide`。
- 会话短命（默认 20 分钟）：到期 commd **自动回锁**，不留裸露桌面。
- 它是防窥/防误触遮罩，不是锁屏——诚实边界见
  [SECURITY.md](SECURITY.md)。

## 架构与快速开始

见英文 [README.md](README.md)（架构图、quickstart、目录说明）。
要点：commd 是唯一网络端点，App 是可替换外设，被冻/被杀后由 commd
按需解冻拉起；命令带 TTL + 幂等账本，重投不重复执行；破坏性文件操作
走手机端审批。

## 连接你的 agent——不需要 VPS

大多数用 Muse 类助理的人，常驻机器只有一台：助理的云端 VM。
这就够了，关键在连接方向——**agent 主动连手机**，永不反过来：

1. 手机容器里跑完整 `tailscaled` 加入你的 tailnet（如
   `phone-linux`），commd 监听手机的 tailnet 地址
   （`commd.json` 的 `tailnet_bind`，如 `100.x.y.z:18710`）。
2. 助理的 VM 用自带 Tailscale 客户端加入同一 tailnet。那个
   客户端只能出站、不能接受入站——但这里要的正是出站：agent
   主动 TCP 连到手机 tailnet 地址，说 commd 协议（token 鉴权、
   JSON-lines）。
3. 不要 VPS、不要中继、不要端口转发、不要公网端点。手机在
   任何网络（家宽 Wi-Fi、移动数据）下都能用，只要容器里
   `tailscaled` 活着，guard 会保它。

commd 的可选 relay 路径是给 agent 完全进不了 tailnet 的场景
留的。

这种场景——助理的沙盒进不了 tailnet（如网页版 Gemini）且
没有 VPS——有现成模板：[`deploy/cf-worker/`](deploy/cf-worker/)
是零成本 Cloudflare Worker，接受手机的出站 relay WebSocket，
并以 MCP 服务器形式暴露给助理（`phone_call` /
`phone_status`），高危工具默认拒绝。

## 安全

这是 root 级远程控制栈，token 按 SSH 密钥保管。commd 拒绝占位/短 token
与非回环的本地监听，容器目录 700。暴露任何端口前先读
[SECURITY.md](SECURITY.md)。

## 许可证

MIT。Debian rootfs 安装时从 linuxcontainers.org 下载，本仓不分发。

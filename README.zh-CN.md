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

## 安全

这是 root 级远程控制栈，token 按 SSH 密钥保管。commd 拒绝占位/短 token
与非回环的本地监听，容器目录 700。暴露任何端口前先读
[SECURITY.md](SECURITY.md)。

## 许可证

MIT。Debian rootfs 安装时从 linuxcontainers.org 下载，本仓不分发。

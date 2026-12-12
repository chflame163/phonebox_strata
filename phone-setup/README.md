# phone-setup/ —— 从裸机手机到“面板机”（以一加 3T 为例）

面板机要求：Android 9+ 且 System WebView 够新、可 adb 常驻授权、可当 kiosk 桌面、（充电策略）
需 adb root。3T 的氧 OS 9.0.6 被判死：framework 的 WebView glue 类（`android.webkit.PacProcessor`）
被裁、framework.jar 是 soon_zip 定制结构，官方 Android 8+ 专供 WebView（135/138）都必崩，内置
M66 又跑不动面板——所以刷 **LineageOS 18.1（Android 11，官方终点版，自带 WebView 122，面板够用）**。
换别的手机：先 `dumpsys webviewupdate` 看 WebView ≥ 近两年的大版本就不必刷机，其余步骤照旧。

## ROM 与镜像来源

- 官方：https://wiki.lineageos.org/devices/oneplus3/install/variant2 （变体选 **3T**；文件名里的
  `oneplus3` 是 3/3T 共用代号）+ https://download.lineageos.org/oneplus3 （选 18.1 的 build，
  按页面 sha256 校验；**Gapps 可不装**）。注：官方 v2 API 后来已删 oneplus3（老机型归档），
  下载入口若失效就用社区存档。
- 本次实刷存档：archive.org item `lineage-18.1-20240305-nightly-oneplus3-signed`（官方签名）：
  zip md5 `a0a9f3b16f6288b9ffe0838834bc3ec5…`、recovery md5 `8d254ca631856e064dada632748ee082…`。
  印度版 A3010 直接用 A3000/A3003 的树（官方设备列表不写 A3010，社区通用）。

## 刷机步骤（要点，细节以 wiki 为准）

1. 解锁会清全机数据；3T 这台 bootloader 原生已解锁（`fastboot oem device-info` 验）。
2. 关机 → 音量上+电源 进 fastboot。**坑**：一个不稳定的旧 USB 口能让 fastboot 传输必败——
   换口再试（换口后 19 MB 只要 0.5 s）。
3. **坑**：OOS 下 `fastboot flash recovery` 必败（recovery 分区 size:0 + Protocol error）。
   正确姿势：`fastboot boot recovery.img` 纯 RAM 引导 Lineage recovery，刷入动作让它自己写对。
4. recovery：Wipe data/factory reset → Advanced → ADB Sideload → `adb sideload <zip>` → 重启。

## 首启后的“面板机”配置清单

```text
1  跳过账号向导；连家里 Wi-Fi（天气/校时需要）；关于手机连点 Build 7 次开开发者选项
2  开 USB 调试；服务器上 adb devices → 手机端点“允许调试”（勾选始终允许）
3  开发者选项开 “Root 身份调试”（=ADB root；充电策略脚本要 root 写 PMIC）
4  adb install -r -t -d <apk>（见 ../app/README.md；或直接装 ../artifacts 里的现场版）
5  adb shell cmd package set-home-activity net.oxog.phonebox.deskpanel/.HomeAlias   # kiosk
   （A11 的 cmd role / pm enable 别人组件都会失败，只有 set-home-activity 这条路）
6  adb shell settings put system screen_off_timeout 10000     # 熄屏超时 10 s（grace 5 + 10 ≈ 拔线18s熄）
7  adb shell settings put global auto_time 1                   # 校时（3T 钟曾慢 2 h）
8  门户探测三键（Wi-Fi 状态栏防"无网"误报，原理与坑见下文实测节）：
   settings put global captive_portal_http_url  http://connect.rom.miui.com/generate_204
   settings put global captive_portal_https_url https://connect.rom.miui.com/generate_204
   settings put global http_proxy :0                           # 清代理必须用 :0，delete 不刷缓存
9  面板亮度手动降到 50-60%（省电与烧屏友好）；夜间可开 8765 里的 night 主题
10 天气坐标与 home 页控件按 ../panel/README.md 配好
11 验收：agent journal 出现 panel opened；screencap 截图核对；然后跑
   ../phone-behavior/README.md 的“三场景”与一次真关机/真开机
```

服务器端配套（同一次部署里做完）：`apt install adb fastboot`；装 `udev/91-oneplus.rules` 与
`udev/92-fastboot.rules` 进 `/etc/udev/rules.d/`，然后
`sudo udevadm control --reload && sudo udevadm trigger`（Ubuntu 自带的通用规则对 2a70 不生效，
没有这两条 adb 只能 root 跑）；BIOS：**ErP 开**（关机必须断 USB 5V，这是熄屏链的核心前提）、
来电自启开（断电恢复链用）、Fast Boot 可选再快 10-15 s。

## USB 口与供电事实（3T + Z790 现机实测，换机可类比）

充电口电流被 Lineage 固定在 1.7 A 检测档（换背板直连/前置 hub 都一样），瓶颈在亮屏负载本身；
手机现挂 xhci root 口**不能**逐口软件断电——想“软件拔线”需要接到可 ppps 断电的 hub 口
（`sudo uhubctl -l <devpath> -p <port> -a off|on`，实测 SS/HS 双层联动断电、恢复后 adb 自动回弹）。
停充保护走的是 PMIC 开关（`../phone-behavior/README.md`），不依赖口断电。

## Wi-Fi"已连接但无法连接到互联网"——门户探测与假代理坑（2026-12-01 实测）

面板机常年显示这个提示，**真凶不是 Google 探测点不可达**（那只是国内常见误判路径）：
`settings global http_proxy` 曾被写成字符串 `none`（CM 时代"显式无代理"的土约定），
Android 11 的 HTTP 栈把 `none` 当**代理主机名**解析——logcat 里 NetworkMonitor 全部探测报
`UnknownHostException: Unable to resolve host "none"`（PROBE_DNS 目标域名本身解析 OK），
于是无论探测目标是谁都永远判"无网"。排障第一口永远是
`adb logcat -d | grep NetworkMonitor`：看到 `resolve host "X"` 就是代理键被写成了 X。

修复三键（全部持久化，重启/OTA 不丢；探测保留=真断网时仍能正确报警）：

```text
adb shell settings put global captive_portal_http_url  http://connect.rom.miui.com/generate_204
adb shell settings put global captive_portal_https_url https://connect.rom.miui.com/generate_204
adb shell settings put global http_proxy :0
```

两个必踩的坑：**① `settings delete global http_proxy` 不够**——数据库行删了但
system_server 的 Proxy 缓存不刷新（getprop 已空、探测照报 none），必须用 AOSP 标准
"无代理"写法 `:0` 才会触发 updateGlobalProxy 刷缓存；**② 改 URL 不会自动重探测**
（Android 11），要 toggle 一次 Wi-Fi（`svc wifi disable/enable`，设备端
`nohup sh -c "..." &` 跑，svc 会重启 USB adbd 掐断当时的 adb 会话——输出被吞≠失败）。
toggle 的 10 s 心跳中断在 watcher 的 15 s 静默门槛内，无副作用（面板数据走 USB 不受影响）。

验收：`dumpsys connectivity | grep -oE "everValidated\{[a-z]+\} +lastValidated\{[a-z]+\}"`
双 true；或看 QCNEJ HAL 日志 `isAndroidValidated = true`。回滚：三键
`settings delete global captive_portal_http_url captive_portal_https_url http_proxy`
即回默认（Google 探测+无代理，能上网但提示会回来）。小米 generate_204 与 Google 语义相同
（恒 204 空响应），国内可达，fallback 键留默认 play.googleapis.com 无害。

## 反悔与兜底

刷回官方：OxygenOS 9.0.6 全量镜像 fastboot 逐分区刷回（bootloader 保持解锁不影响面板行为）。
Lineage 20+ 对 3T 只有非官方构建，不建议升。刷机不影响服务器侧资产，重连 adb 重新装 APK 即可。

## USB 模式默认坑与 persist 修正（2026-12-12）

症状链：手机电量耗尽冷启（或深睡退出重枚举）后，USB 连接模式默认落在**不带数据功能的档**
（UI 显示"仅充电"、运行配置缺 adb）→ server 侧 adbd 看不见/offline、agent stream 连关、
面板切 PC not connected、手机→agent 的 push 全过期；手动切"文件传输"（mtp,adb）立刻恢复
（12-12 实测：11:55:58 的"自愈"实为用户手动切换那一刻）。**不依赖 USB 模式的三条链路**同期
全程不受影响：断电联动（手机→插座/服务器走 Wi-Fi UDP：HB/SHUTDOWN/miio）、熄屏与深睡
（手机本地判据）、服务器侧采集（loopback pushd）——所以同轮插头链仍毫秒级满分。

现场修正（12-12 已执行）：`adb shell setprop persist.sys.usb.config mtp,adb`（root adb 在位）；
执行后 `persist.sys.usb.config` / `sys.usb.config` / `sys.usb.state` 三 prop 全 = mtp,adb。
persist 属性管**冷启/唤醒默认**；运行中途模式服务再降级的层仍由 guard / 手机侧自护兜
（挂起项：guard offline 快恢复、pb-sleep v3 重试环）。

验收判据：任何冷启/唤醒后 `getprop sys.usb.config` 含 adb 且 `adb devices` 为 device（非
offline）；面板开机 10 s 内回数据。

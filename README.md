# AmapNavi SR 3D 融合导航 (openpilot / CarrotPilot)

面向 **openpilot / CarrotPilot (C3)** 的全屏 3D 智驾 SR（Surround Reality）与高德地图融合导航安卓车机/手机应用。将 C3 实时视觉感知、规控轨迹、周围车辆、盲区雷达与高德实时导航路线、车道级引导、路口/匝道/高架/隧道/环岛/收费站等复杂道路场景无缝融为一体，带来接近新势力车机原生 NOA 的驾驶可视化体验。

## V1.5.34 · 双端体验版 · build 82

[Android 空 Key APK（CNB 国内高速）](https://cnb.cool/yuzucheng/amapnavi-sr/-/releases/download/v1.5.34/AmapNavi-SR-V1.5.34.apk) · [iOS 未签名 IPA（CNB 国内高速）](https://cnb.cool/yuzucheng/amapnavi-sr/-/releases/download/v1.5.34/AmapNavi-SR-iOS-V1.5.34-unsigned.ipa)

- **7714 / 7706 导航协议自动识别（默认开启）**：Android 新增 `自动识别（默认）/ 强制 Navi v2 (7714) / 强制经典 (7706)` 三档协议模式。连接 C3 后通过局域网非蜂窝通道（`CpNetworkBinder`）1 秒快速探测 `C3:7714`：探测通自动启用 13 流 Navi v2（完整路线折线/车道图/电子眼/限速）；不通或持续握手失败自动无缝回退经典 UDP `7706`，新装机零配置即可获得最佳链路。
- **双端 C3 手动 IP 输入防呆校验**：Android 与 iOS（含 SR 抽屉、弹窗与设备扫描页）统一拦截连续小数点（如 `192.168..0.139`）、空格、中文标点（`。/，`）、误带 `http://` 或端口及超 `0~255` 段值，直接弹窗给出精确错误原因，杜绝输错 IP 导致连不上 C3。

## V1.5.33 · 双端体验版 · build 81

[Android 空 Key APK（CNB 国内高速）](https://cnb.cool/yuzucheng/amapnavi-sr/-/releases/download/v1.5.33/AmapNavi-SR-V1.5.33.apk) · [iOS 未签名 IPA（CNB 国内高速）](https://cnb.cool/yuzucheng/amapnavi-sr/-/releases/download/v1.5.33/AmapNavi-SR-iOS-V1.5.33-unsigned.ipa)

- **导航控制链路全量修复与动态效率升级**：
  - **动态靠边与方向感知禁超**：新增 `NavDynamicPolicy`，按实时车速、高德推荐车道需跨数、邻道繁忙程度与路口实线预留动态计算靠边距离与方向感知路口禁超（告别写死 2000m/500m，顺向出口放行、背离出口提前拦截，兼顾安全与通行效率；保留未装双侧激光雷达禁止自主变道的安全红线）。
  - **变道与超车安全闭环修复**：修复超车后方来车相对速度 `vrel` 符号反转导致的 TTC/走廊漏判；所有变道/超车保活重发前均强制复检安全门与 C3 `atc_type` 防反向抢控，驾驶员取消当帧立即撤单关灯（配合 C3 `desire_helper.py` 0.6s 保持窗与即时 `CANCEL`）；修复超车自动返回原车道 60s 死锁与 `navi_min_speed` 单位错误。
  - **双端协议与按键彻底对齐 C3**：修复 Android/iOS 巡航加减速键（`SPEED UP/DOWN`）发往 UDP `7706`；修复 Android 掉头/收费站/隧道转向码与 Navi v2 红绿灯/电子眼码域/车道撤流；修复 iOS 右前方分叉（`5→6`）、合流（`65/66→7/6`）、区间与流动测速映射、`gps_speed` km/h 单位、到达自动停流、UDP `7705` 字段解析、拦截后误发外挂打灯及 SR HUD 转向图标映射。
- **车机开机自动起播与小智麦克风记忆优化**：开机音乐等待逻辑升级为轮询确认媒体声道锁定后再回前台；小智自动回退默认麦克风后持久化记忆，避免重启重复探测。

## V1.5.32 · 双端体验版 · build 80

[Android 空 Key APK（CNB 国内高速）](https://cnb.cool/yuzucheng/amapnavi-sr/-/releases/download/v1.5.32/AmapNavi-SR-V1.5.32.apk) · [iOS 未签名 IPA（CNB 国内高速）](https://cnb.cool/yuzucheng/amapnavi-sr/-/releases/download/v1.5.32/AmapNavi-SR-iOS-V1.5.32-unsigned.ipa)

- **方向盘媒体切歌键透传修复**：在 Android `MainActivity.dispatchKeyEvent` 中抢在全屏 WebView 之前拦截方向盘上一曲 / 下一曲 / 播放暂停键，直接转发给系统 `AudioManager`，彻底解决前台导航时方向盘无法控制后台音乐切歌的问题。
- **车机开机自动播放音乐可选支持**：支持通过系统属性 `persist.amapnavi.boot_music_pkg`（默认关闭，不影响普通设备）在车机冷启动时自动拉起指定音乐 App 起播、完成桌面媒体会话绑定并自动切回 AmapNavi SR 前台。
- **双端安装包升级 CNB.cool 国内高速 CDN 分发**：Android APK 与 iOS 未签名 IPA 统一托管至 CNB.cool Release，OTA 检查更新下载速度大幅提升。

## V1.5.31 · 双端体验版 · build 79

[Android 空 Key APK](https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V1.5.31.apk) · [iOS 未签名 IPA](https://carkeyai.cn/srv/amapnavi/ios/AmapNavi-SR-iOS-V1.5.31-unsigned.ipa)

- **道路防抖微弯过滤 & 引导彩虹全穿**：新增高德导航与 C3 视觉曲率微弯死区 + 5 点高斯平滑，过滤微小折点抖动同时完整保留真实急弯；凡出现引导箭头、转弯路口、岔口或环岛时，彩虹路径与箭头完整贯穿不受前车遮挡截断。
- **小智语音全链路优化**：导航播报期间小智云端对话、插话打断、免唤醒与本地指令全部自动静音门控，彻底屏蔽导航串音；提升「你好小智」唤醒灵敏度（50ms 分块 + 双线程 + 平翘舌口语容错）；修复部分车机 `VOICE_RECOGNITION` 通道静音导致的唤醒迟钝与点叉关闭后重武装延迟问题。
- **视觉图标提亮 & 算力阈值放宽**：顶栏多车道（LSTR）图标由暗紫改为高亮翠绿；放宽本机降级与切 C3 分担门槛（`>1100ms` 连续 8 帧切 C3、`<480ms` 连续 8 帧收回本机），让中端车机稳跑全速 4 模型。
- **模拟导航流畅度优化**：进入高德模拟导航或内置演示时自动暂停实景 4 模型 OpenCL 推理，释放全部 GPU/CPU 给高德 3D 分屏与 SR 渲染，退出模拟 0.5 秒自动恢复。

## V1.5.30 · 双端体验版 · build 78

[Android 空 Key APK](https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V1.5.30.apk) · [iOS 未签名 IPA](https://carkeyai.cn/srv/amapnavi/ios/AmapNavi-SR-iOS-V1.5.30-unsigned.ipa)

- **统一设置重构与单高德 Key 精简**：彻底合并原有「经典设置 / SR 设置」，重构为 6 大扁平分类（导航与路线、领航与超车、限速与红灯、画面与视觉、连接与密钥、诊断与更新），按需折叠高级项；移除高德 Web JS / REST Key 冗余入口，仅保留 1 个平台 SDK Key；同时保留局域网设备扫描、CP 参数页（`:8088`）、C3 控制台（`:7000`）及日志文件管理入口。
- **主界面时钟与主辅路快捷切换**：HUD 右上角新增磨砂时钟卡片（横屏显示时间 + 日期星期，竖屏/分屏自动收窄，自适应日夜主题）；导航卡片控制栏新增 `🔀 主辅` 按钮，仅在导航中按需显示。
- **一键脱敏诊断报告**：诊断页新增「一键复制完整诊断报告」，自动脱敏 32 位高德 Key，汇总设备/温控/4 模型 OpenCL 算力/C3 状态/导航与最近日志，方便车友反馈 Bug。
- **修复 Android `:8088` / `:7000` WebView 崩溃与断连**：修复 `:web` 子进程 WebView 数据目录锁冲突崩溃，并将 `:web` 进程定向绑定至 C3 局域网，保证 Wi-Fi + 蜂窝并存下稳定打开 CP 参数页与 C3 控制台。
- **弯道曲率与十字/岔路口全车道渲染优化**：放宽道路弯道曲率上限以更贴合急弯实景；重构十字路口横街 3 区拼接、90° 死区对齐与全车道对称四分之一圆弧衔接，修复换道时路口变形/切片及岔路口弯折比例异常问题。

## V1.5.29 · 双端体验版 · build 77

[Android 空 Key APK](https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V1.5.29.apk) · [iOS 未签名 IPA](https://carkeyai.cn/srv/amapnavi/ios/AmapNavi-SR-iOS-V1.5.29-unsigned.ipa)

- **新增第 4 个视觉模型：雪糕桶/施工路障实时识别与 3D 渲染**：接入 `cone.mnn` OpenCL FP16 推理，SR 界面直接渲染 3D 橙白雪糕桶与施工路障，配套 C3 端遇前方雪糕桶自动临时切换无车道线绕行与大车（货车/客车）安全微偏移避让。
- **App 优先全模型满血运行 + C3 按需兜底自动调配**：优先让车机/手机本地直接跑满 4 个视觉模型（虚实线 / 车型行人 / 雪糕桶 / LSTR 多车道），本机跑得动时 C3 零负载休眠；仅当车机持续吃力时才按需请求 C3 分担虚实线，内置 20 秒启动评估 + 120 秒防震荡锁定，绝不来回横跳。临时退出 App 或 Wi-Fi 断链时 C3 自动接管离线实线保护，重连后 1 秒内无缝交还 App。
- **4 档渐进平滑降级 + 纯图标算力状态胶囊**：顶栏新增零文字纯图标胶囊，直观展示当前算力来源（本机单芯片 / 双芯协同 / 外置显卡）及 4 个模型的实时亮灭状态，放宽缓存窗口杜绝图标闪烁。
- **高清路面图通道与识别率大幅提升**：优先拉取 C3 `640×400` 原生高清图（旧 C3 自动无缝回退 `/roadrgb.jpg`），叠加单帧高置信度即出与滑窗投票，大幅提升货车、客车、两轮车与行人的检出率与响应速度。
- **配套 C3 分支更新提醒**：本版本完全向下兼容旧版 C3（不升级 C3 也可正常使用本地 4 模型）；如需体验高清图 `/roadhd.jpg`、C3 离线实线保护、按需算力兜底、雪糕桶绕行与大车微偏移避让等完整能力，建议同步或按需合并我的 C3 分支（`yuzucheng/openpilot` `egpucp` 分支）。如你当前使用的 C3 分支有自己的个性化改动，直接覆盖可能不兼容，建议自行对比合并相关提交。

## V1.5.28 · 双端体验版 · build 76

[Android 空 Key APK](https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V1.5.28.apk) · [iOS 未签名 IPA](https://carkeyai.cn/srv/amapnavi/ios/AmapNavi-SR-iOS-V1.5.28-unsigned.ipa)

- **根治 Wi-Fi + 蜂窝并存 CP 断连**：Android 新增 `CpNetworkBinder`、iOS CP 连接禁蜂窝，将连 C3 的 7714/7000/8888 与 8088 参数页请求强绑定到局域网非蜂窝网络，公网高德/小智/OTA 流量不受影响。
- **修复导航越实线变道**：Android 默认关闭临匝道实线放宽（含旧配置一次性迁移，避免把实线伪装成虚线发给 C3），配合 C3 端取消纯自动 ATC 几何绕过实线，杜绝导航转弯/切高速越实线变道。
- **修复掉头后旧车道图残留**：双端在 step / 路名 / 转向变化时主动清空旧导航车道缓存，避免掉头后误变道。
- **优化跨城 POI 搜索召回**：放开城市边界限制，兼顾周边与跨城目的地搜索。
- **优化盲区被挡播报与打灯**：最侧车道遇护栏/路沿静默并关灯，移除被挡时 500ms 循环打灯，改为安全门通过后准备阶段打一次。

## V1.5.27 · 双端体验版 · build 75

[Android 空 Key APK](https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V1.5.27.apk) · [iOS 未签名 IPA](https://carkeyai.cn/srv/amapnavi/ios/AmapNavi-SR-iOS-V1.5.27-unsigned.ipa)

- **目标检测升级 YOLO11n FP16**：替换旧版 NanoDet，显著提升过街行人、两轮车与货车/客车检出率；Android OpenCL 启用 FP16 加速与冷启动编译避让，修复多模型并发超时回退 CPU 的问题，整机内存较上版降低约 200 MB。
- **3D 行人渲染与防抖**：SR 道路直接渲染 3D 行人模型并在头顶显示黄色向下箭头（取消顶部文字弹窗），新增行人短时保持与同位置未分类车互斥，避免行人闪变成轿车。
- **车道线与车道数最高优先级**：`LANE` 虚实线分割零回退稳定运行，`LSTR` 每帧参与总车道数与自车车道纠偏，不干扰高德导航路线与 C3 控车。
- **iOS 同步跟进**：同步 YOLO11n 模型、3D 行人箭头渲染、防抖互斥与融合窗口优化。

## V1.5.26 · 双端体验版 · build 74

[Android 空 Key APK](https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V1.5.26.apk) · [iOS 未签名 IPA](https://carkeyai.cn/srv/amapnavi/ios/AmapNavi-SR-iOS-V1.5.26-unsigned.ipa)

本次更新可选。已安装 1.5.25 的用户也能检查更新，功能与该版本相同。Android 沿用车友版签名，首次使用请填写自己的高德 Key。iOS 更新按钮打开下载链接，下载后需自行签名安装。

- 从 1.5.22 升级可体验车辆、行人、虚实线和独立车道识别。彩色全景默认开启，三模型保留原分辨率。
- Android 在兼容设备上尝试 OpenCL，iOS 使用 Core ML。不支持的设备可回退 CPU。识别依赖设备性能和输入画面，不能保证识别准确，请以实际道路为准。
- 部分车机持续运行可能发热或卡顿，可在设置中关闭车道识别。iOS 长时间稳定性仍在验证，建议停车时先测试。

## V1.5.22 · Android build 70

- 优化信号灯路口、停车等待、转弯道路衔接和前车距离显示。路口形状和停止线位置为估算值，不能用于判断通行或跟车安全。
- 调整小智的媒体播放和插话识别。停车时可在「菜单 → 实时诊断 → 小智 · 试听媒体音量」检查音频输出。
- 改进倍速模拟的行驶距离同步。在实时诊断里可查看推荐车道、领航条件和本机 UDP 发送状态。发送记录不能证明 C3 已执行。
- [Android 空 Key 安装包](https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V1.5.22.apk) · [iOS 未签名 IPA](https://carkeyai.cn/srv/amapnavi/ios/AmapNavi-SR-iOS-V1.5.22-unsigned.ipa)（需自行签名）。

## V1.5.21 · Android build 69

- 手机和车机在同一可信 Wi-Fi 下打开应用，选择地点后点「发送地址」，再选接收设备。无需配对，请核对设备名称和收到的地点。
- 接受新地点后直接规划路线。正在导航时，确认切换会结束旧路线并重新算路。
- 模拟导航按设置的巡航速度回放，支持 1～5 倍。请仅在停车时测试。
- 麦克风授权后可使用「你好小智」唤醒。云端对话需要联网并可能需要绑定设备，未绑定时可使用本地导航指令。

## 安装与升级

从 **V1.5.05** 起，安装后显示为 **AmapNavi SR**，沿用已发出的车友版 V1.5.04 的包名和签名。已经使用车友版的用户可继续使用现有 Key。请勿卸载旧车友版，以免丢失本地设置。

1. 安装车友版后，打开「菜单 → 设备与密钥」，复制包名和 SHA1。
2. 在[高德开放平台](https://lbs.amap.com/api/android-navi-sdk/guide/create-project/get-key)申请 Android 平台 Key，按应用显示的信息绑定。安装包不内置个人 Key。
3. 阅读隐私政策，在应用内填入自己的 Key 并同意后保存。联网搜索地点，先用模拟导航验证。Web 3D 融合底图可另外配置 Web JS Key。

| 车友版发布包 | 高德申请信息 |
| --- | --- |
| 包名 | `com.carrot.amapnavi.community` |
| 发布版 SHA1 | `C8:17:B2:57:5A:5E:2C:65:4E:9F:D7:F8:AE:35:44:CC:2E:87:DB:58` |

从早期 `com.carrot.amapnavi` 切换到车友版时，需使用车友版对应的 Key。请勿同时运行两个应用连接同一台 C3。历史版本的签名文件已公开，请勿再用于分发。车友版使用独立私钥。

---

## 📸 实景与场景展示

| 十字路口左转 · 多相位红绿灯与俯拍引导 | 环岛导航 · 平滑切线轨道引导 |
| :---: | :---: |
| ![十字路口左转](docs/screenshots/01-intersection-left-turn.jpg) | ![环岛导航](docs/screenshots/02-roundabout.jpg) |

| 高速收费站 · 3D ETC/人工龙门棚与抬杆 | 高速枢纽立交 · 双级岔口与导流线 |
| :---: | :---: |
| ![高速收费站](docs/screenshots/03-toll-plaza.jpg) | ![高速枢纽双级岔口](docs/screenshots/08-highway-subfork-ramp.jpg) |

| 夜间高架快速路 · 弯道曲率贴合与自动大灯 | 夜间高架 S 弯 · 周围车辆同步渲染 |
| :---: | :---: |
| ![夜间高架弯道](docs/screenshots/04-elevated-night-curve.jpg) | ![夜间高架S弯](docs/screenshots/05-elevated-night-sbend.jpg) |

| 3D 半透明全屏隧道 · 驶入与隧道内视角 | 无缝驶出隧道 · 连续过渡无闪屏 |
| :---: | :---: |
| ![隧道内行驶](docs/screenshots/06-tunnel-inside.jpg) | ![驶出隧道](docs/screenshots/07-tunnel-exit.jpg) |

---

## ✨ 核心特性

### 1. 3D 智驾 SR 与高德矢量地图融合
- **全屏 3D 透视渲染**：融合高德 3D 矢量底图与智驾 SR 车道层，支持「SR + 地图融合」与「纯 SR」视图切换。
- **高精弯道曲率映射**：将高德导航路径按弧长分段采样并平滑映射至 3D 道路几何，弯道、S 弯与匝道圆润顺滑，无折角与断头割裂感。
- **彩虹路 / 巡航路径引导**：支持彩虹路径与经典轨迹切换；变道时展示平滑 S 型引导曲线与车身过渡，直行居中稳健无抖动。
- **精细车辆与灯光表现**：支持小车、货车、两轮车分类渲染；严格读取真实转向信号点亮前后转向灯，支持刹车灯、急刹呼吸光效、盲区预警及夜间/隧道自动大灯。

### 2. 全场景导航道路建模
- **城市路口与转弯**：提前进入俯拍全景视角，展示斑马线、多相位红绿灯（左转/直行/右转/掉头独立倒计时）、复合地面箭头及转弯/掉头平滑视角切换。
- **高速与高架区分**：严格区分高速公路（含右侧应急车道与标线）与城市高架快速路（无应急车道，含箱梁、T 型桥墩、伸缩缝与中分带路灯）。
- **互通立交与双级岔口**：完整支持匝道分离、V 型导流线、二级再分叉提示胶囊（`随后左前方 / 右前方`）及连续外侧护栏。
- **环岛、隧道与收费站**：C1 切线连续环岛轨迹；半透明穹顶全屏 3D 隧道（含射流风机、暖光灯带、应急逃生门与连续进出过渡）；多通道 ETC/人工收费站与自动抬杆动画。
- **电子眼与限速提醒**：3D 龙门架测速/区间测速摄像头与 HUD 限速提示胶囊。

### 3. openpilot / CarrotPilot 深度联动
- **20Hz 同步架构**：C3 `modelV2` 帧率监测、原生状态推送与 Android WebView 渲染全链路锁定 20Hz，兼顾丝滑与老设备/车机发热控制。
- **手动变道与超车控制**：界面一键触发左变道 / 右变道（带盲区安全校验与指令保活）、自动超车开关及巡航车速 ±5 快捷调节。
- **车道防抖稳定器**：内置 `LaneFusion` / `LaneProbWindow` / `SrLaneStabilizer`，过滤视觉抖动，防止车道数量与自车所在车道频繁跳变。
- **双模式兼容与便捷交互**：
  - 左侧抽屉式多级设置弹窗（自适应横屏车机与竖屏手机），弹窗内直接完成所有智驾/导航/外观配置；
  - 支持语音搜索目的地、日间 / 夜间 / 自动（随时间与隧道）主题切换；
  - 支持一键切回经典主界面与实时 C3 IP 连接配置。

---

## 🛠️ 编译与运行

### 从源码构建

使用 JDK 17、Android SDK 34 和 Build Tools 35.0.0。默认调试构建使用开发者本机 Android 调试签名，用于测试的设备请与发布版分开。自行编译时，以应用内实际显示的 SHA1 申请 Key。

```bash
./gradlew testReleaseUnitTest assembleDebug
```

发布构建使用 `./gradlew assembleRelease`。签名配置见 `app/build.gradle`，在本机根目录创建 `keystore.properties` 并指向自己的密钥库。没有配置时只生成未签名产物。请勿提交签名文件、密码或个人 Key。自行签名的 APK 不能覆盖车友版发布包。

### 本地网页交互预览（无需安卓设备）
项目内置了 13 种典型导航场景（左转、右转、掉头、直行、匝道、二级分叉、高架快速路、环岛、隧道、测速龙门架、S 弯、收费站等）的浏览器交互预览页：

```bash
python3 -m http.server 8789 --bind 127.0.0.1
```
然后在浏览器打开：`http://127.0.0.1:8789/preview/intersection_demo.html`（macOS 也可直接双击根目录的 `启动SR预览.command`）。

---

## 📁 目录结构

```text
amapnavi-sr/
├── app/src/main/
│   ├── assets/
│   │   ├── sr_fusion.html            # 3D SR + 高德融合渲染核心引擎与 UI
│   │   └── route_map.html            # 经典路线与地图页
│   └── java/com/carrot/amapnavi/
│       ├── MainActivitySr.kt         # SR 全屏容器、JS Bridge、20Hz 推送与手动变道
│       ├── SrStateAssembler.kt       # C3 感知 + 高德导航多源状态融合组装
│       ├── SrLaneStabilizer.kt       # 车道数量与自车位置防抖稳定器
│       ├── LaneFusion.kt             # 视觉与导航车道融合逻辑
│       ├── Overtake*.kt              # 自动超车策略、安全校验与状态跟踪
│       └── cpv2/                     # CarrotPilot v2 WebSocket 紧凑状态客户端
├── preview/
│   └── intersection_demo.html        # 网页版全场景交互演示与调试台
└── docs/screenshots/                 # 项目展示截图
```

---

## ⚙️ 配置说明
- **连接 C3**：局域网同网段下自动发现 C3，也可在 `菜单 -> 设备与密钥` 中手动输入 C3 IP 地址并持久化保存。

---

## 🤝 致谢
- 基于开源社区 CarrotPilot / AmapNavi 工程演进开发，感谢 openpilot 与 CarrotPilot 社区所有贡献者。

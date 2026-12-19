# AmapNavi SR 3D 融合导航 (openpilot / CarrotPilot)

面向 **openpilot / CarrotPilot (C3)** 的全屏 3D 智驾 SR（Surround Reality）与高德地图融合导航安卓车机/手机应用。将 C3 实时视觉感知、规控轨迹、周围车辆、盲区雷达与高德实时导航路线、车道级引导、路口/匝道/高架/隧道/环岛/收费站等复杂道路场景无缝融为一体，带来接近新势力车机原生 NOA 的驾驶可视化体验。

> 当前版本：**v1.5.04** · 内置高德导航 SDK（免装高德地图 App，需自行填写免费 Android Key）· 锁定 **20Hz** 与 C3 视觉模型同步渲染，流畅低功耗。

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

### 环境要求
- Android Studio / JDK 11+
- Android SDK `compileSdk 34`（兼容最低 `minSdk 21`，支持 `arm64-v8a` / `armeabi-v7a` 真机与老设备）

### 构建 APK
```bash
# 编译 Debug 包（内置统一 debug.keystore）
./gradlew assembleDebug

# 编译 Release 包（如需正式签名，请在根目录添加 keystore.properties）
./gradlew assembleRelease

# 如需在 Mac x86_64 模拟器中测试，可附带 x86_64 ABI：
./gradlew assembleDebug -PincludeX86=true
```
Release 产物默认归档至 `app/release/AmapNavi-V<versionName>.apk`。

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
- **高德地图 Key**：可在 App 内 `菜单 -> 设备与密钥` 中填写自己的高德 Web JS Key 与安全密钥，或修改 [RouteCompareModels.kt](app/src/main/java/com/carrot/amapnavi/RouteCompareModels.kt) 中的默认配置。
- **连接 C3**：局域网同网段下自动发现 C3，也可在 `菜单 -> 设备与密钥` 中手动输入 C3 IP 地址并持久化保存。

---

## 🤝 致谢
- 基于开源社区 CarrotPilot / AmapNavi 工程演进开发，感谢 openpilot 与 CarrotPilot 社区所有贡献者。

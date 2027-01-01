# AmapNavi SR & C3 发布与同步标准作业规范 (SOP)

每次执行“提版本 / 发布 / 同步 GitHub”时，**必须按本清单逐项核对并完成全部步骤**，禁止只做其中一半。

---

## 0. 唯一权威目录（防改错 worktree）

| 项目 | 唯一开发/发版目录 | 本地分支 | 推送目标 (GitHub) |
| --- | --- | --- | --- |
| **AmapNavi SR (Android + iOS)** | `amapnavi-sr-split` | `sr-split-1505` | `origin HEAD:main` (`yuzucheng/amapnavi-sr`) |
| **C3 openpilot** | `openpilot-egpucp-sync` | `egpucp` | `origin egpucp` (`yuzucheng/openpilot`) |

> 严禁在旧目录 `amapnavi-sr`（历史归档）或 `upstream-review/` 中做发版改动。动手前先核对 `app/build.gradle` 与线上 `https://carkeyai.cn/srv/amapnavi/version.json` 的当前版本号，确保本地基线 ≥ 线上版本。

---

## 1. 升版前核对（双端版本号必须一致）

1. **Android**：`amapnavi-sr-split/app/build.gradle`
   - `versionCode` +1
   - `versionName` 按十进制递增（如 `1.5.28` → `1.5.29`）
2. **iOS**：`amapnavi-sr-split/ios/AmapNaviSR.xcodeproj/project.pbxproj`
   - `CURRENT_PROJECT_VERSION` 与 Android `versionCode` 保持一致
   - `MARKETING_VERSION` 与 Android `versionName` 保持一致
3. **文档**：`amapnavi-sr-split/README.md`
   - 顶部新增 `## V{versionName} · 双端体验版 · build {versionCode}`
   - 附带 Android 空 Key APK 与 iOS 未签名 IPA 的 `carkeyai.cn` 下载链接及更新要点

---

## 2. 双端构建与验证（未通过禁止发布）

1. **Android**：
   ```bash
   JAVA_HOME=/Users/yuzucheng/devtools/jdk-17.0.21.1+2/Contents/Home \
     ./amapnavi-sr-split/gradlew -p amapnavi-sr-split testDebugUnitTest assembleRelease
   ```
   - 确认单测全绿，且生成正式签名空 Key 包：`amapnavi-sr-split/app/release/AmapNavi-SR-V{ver}-空Key.apk`。
2. **iOS**：
   ```bash
   ./amapnavi-sr-split/ios/build_unsigned_ipa.sh
   ```
   - 确认 `** BUILD SUCCEEDED **`，且生成：`amapnavi-sr-split/ios/build/AmapNaviSR-V{ver}-unsigned.ipa`。
3. **C3（如有改动）**：
   - 对改动文件执行 `python3 -m py_compile` 及对应单元测试。

---

## 3. OTA 服务器原子发布与线上校验（决定 App 能否收到推送）

> **仅推 GitHub 不会触发 App 更新推送！必须上传安装包并原子更新双端 `version.json`。**

1. **Android OTA**：
   ```bash
   python3 amapnavi-sr-split/scripts/publish_ota.py \
     --upload --ssh-target root@carkeyai.cn \
     --changelog "<更新日志>"
   ```
   - 目标：`https://carkeyai.cn/srv/amapnavi/AmapNavi-SR-V{ver}.apk` + `version.json`
2. **iOS OTA**：
   - 上传 `AmapNaviSR-V{ver}-unsigned.ipa` → `/opt/carkey/deploy/public/srv/amapnavi/ios/AmapNavi-SR-iOS-V{ver}-unsigned.ipa`（先 `.tmp` 再 `chmod 644 && mv -f`）
   - 原子更新 `/opt/carkey/deploy/public/srv/amapnavi/ios/version.json`（含精确 `sizeBytes`、`sha256`、`ipaUrl`、`versionName`、`versionCode`、`changelog`、`publishedAt`）
3. **线上双端验收**（必须实测 HTTP 返回）：
   - `curl -sL https://carkeyai.cn/srv/amapnavi/version.json` → `versionName` 与 `sha256` 匹配
   - `curl -sL https://carkeyai.cn/srv/amapnavi/ios/version.json` → `versionName` 与 `sha256` 匹配

---

## 4. GitHub 源码同步

1. **AmapNavi SR**：在 `amapnavi-sr-split` 提交（确认不包含 `keystore.properties`、`local.properties`、`*.apk`、`*.ipa`），执行：
   ```bash
   git -C amapnavi-sr-split push origin HEAD:main
   ```
2. **C3（如有改动）**：在 `openpilot-egpucp-sync` 提交并执行：
   ```bash
   git -C openpilot-egpucp-sync push origin egpucp
   ```

---

## 5. 上游同步铁律（参考 `https://cnb.cool/msfy1024`）

- 永远**按需定向移植**，禁止对 `amapnavi-sr-split` 或 `openpilot-egpucp-sync` 做整分支 merge。
- `amapnavi-sr-split` 内所有网络客户端必须保留 `Proxy.NO_PROXY`；`CpNetworkBinder` / `allowsCellularAccess = false` 仅用于连 C3 的内网通道，**绝不绑定高德/小智/OTA 等公网客户端**。
- 实线策略铁律：App 默认 `solid_relax_en = false`，C3 禁止纯自动 ATC 几何绕过实线。

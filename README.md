# 冰糖望风 (ScreenWatch)

基于 Android `MediaProjection` + **OpenCV 4.12** 图像匹配 + **Google ML Kit 中文 OCR** 的本地屏幕监控与提醒应用（当前版本：`v2.1.4`）。

纯本机离线运行，无需联网、不上传任何截屏或识别数据。

---

## 核心特性

- **多引擎融合识别**：
  - 模板图像匹配（`ImageMatcher` / `MultiMatcher` / `PeakScan`），支持多模板管理与轮播预览（`TemplateStore` / `TemplateCardAdapter`）。
  - 离线中文 OCR 文字匹配（`OcrMatcher`，基于 ML Kit `text-recognition-chinese`）。
  - 帧差分过滤与命中防抖门控（`HitGate`），降低误报与功耗。
- **悬浮窗交互与可视化框选**：
  - 支持在悬浮窗中直接划定监控区域（`RegionPickerView` / `RegionHintView`），无需切回主界面。
  - 命中后实时高亮标记目标位置、触发声音/震动提醒，并保存命中证据与历史日志（`HitLog`）。
- **低开销与新系统适配**：
  - 内置设备调优与诊断工具（`DeviceTuner` / `Diagnostics`），支持按帧变更跳帧、限制采集分辨率。
  - Release 构建启用 R8 代码与资源压缩、仅保留 `arm64-v8a` 与中英文资源，并配置 **16KB 原生库页对齐**（兼容 Android 15+）。

---

## 模块结构

```text
app/src/main/java/com/example/screenwatch/
├── MainActivity.kt              # 主界面、模板管理、权限引导与参数配置
├── ScreenCaptureService.kt      # 前台录屏服务、帧采集管线与悬浮控制条编排
├── AlertAudioController.kt      # 提醒音预加载、多设备路由、节拍器与震动控制
├── HitEvidenceRecorder.kt       # 命中留证裁图与后台落盘生命周期管理
├── HitMarkOverlayController.kt  # 区域框选层、识别范围提示框与命中四角标覆盖层
├── OverlayDialogsController.kt  # 悬浮控制中心、模式/阈值/提醒音/状态/日志弹窗
├── OverlayUiKit.kt              # 悬浮窗卡片、胶囊按钮、窗口参数与插值工具
├── ImageMatcher.kt              # OpenCV 模板匹配核心算法
├── MultiMatcher.kt              # 多模板 / 图像与 OCR 联合匹配封装
├── OcrMatcher.kt                # ML Kit 离线中文文字识别匹配
├── FrameConverter.kt            # ImageReader 帧数据转换
├── PeakScan.kt                  # 峰值扫描与候选区域提取
├── HitGate.kt                   # 连续命中防抖与冷却门控
├── HitLog.kt                    # 命中证据与日志持久化
├── TemplateStore.kt             # 监控模板存储管理
├── RegionPickerView.kt          # 悬浮区域框选视图
├── RegionHintView.kt            # 监控区域边框提示视图
├── DeviceTuner.kt               # 设备性能与采集参数调优
└── Diagnostics.kt               # 诊断信息导出
```

---

## 权限说明

应用仅在本地执行屏幕识别与提醒，所需权限用途如下：

| 权限 | 用途 |
| :--- | :--- |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MEDIA_PROJECTION` | 保持后台录屏监控服务稳定运行 |
| `SYSTEM_ALERT_WINDOW` | 显示悬浮控制球、监控区域框选器与命中高亮框 |
| `POST_NOTIFICATIONS` / `VIBRATE` | 触发前台服务通知与命中震动/铃声提醒 |
| `WAKE_LOCK` / `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 防止系统省电策略在息屏或后台时中断监控 |

---

## 从源码构建与测试

### 环境要求

- **Android**：最低支持 Android 8.0（API 26），`arm64-v8a`（如需 32 位旧机型支持可在 `app/build.gradle.kts` 的 `abiFilters` 中加回 `armeabi-v7a`）。
- **构建环境**：JDK 17 或 JDK 21 + Android SDK。

### 常用命令

```bash
# 运行 JVM 单元测试（HitGateTest / PeakScanTest）
./gradlew testDebugUnitTest

# 构建 Release APK
./gradlew assembleRelease
```

---

## 许可证

本项目采用 **MIT + No Capture License (MITNC-1.1)**，详见根目录 [LICENSE](LICENSE)。

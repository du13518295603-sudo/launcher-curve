# LauncherCurve · AI 读写说明（机器可读规范 v1）

> 目的：让任何 AI 代理在不读源码的情况下，安全地读取、修改、验证这个桌面动画模块的配置。
> 适用版本：LauncherCurve 2.3（versionCode 6）。协议变更时请同步更新 `conf_version`。
> 人类向文档见同目录 `LauncherCurve-使用手册.md`；本文件只讲“怎么读写”和“边界在哪”。

---

## 0. 一分钟速览

```yaml
module_pkg: com.xlh.launchercurve
scope: com.android.launcher3          # 唯一作用域，永不扩大
conf_path: /data/local/tmp/launcher_anim.conf
conf_format: key=value，UTF-8，LF，一行一条，# 开头为注释，键名小写
conf_reload: 运行中每 1 秒重读一次（无需重启桌面即可感知，但建议重启保证一致）
apply_cmd:
  - adb shell am force-stop com.android.launcher3
  - adb shell input keyevent KEYCODE_HOME
verify_cmd: adb logcat -s XlhCurve:V
risk: 不写系统分区；最坏情况是可逆的配置错误
```

---

## 1. 文件位置与读写协议

### 1.1 路径

| 用途 | 路径 |
| --- | --- |
| 手机上的运行配置 | `/data/local/tmp/launcher_anim.conf` |
| 源码里的默认配置 | `android-mods\launchercurve\launcher_anim.conf` |
| 构建产物 | `android-mods\launchercurve\LauncherCurve-1.1.apk`（文件名写死，交付时改名） |
| 源码目录 | `android-mods\launchercurve\src\com\xlh\launchercurve\` |

### 1.2 读取

```bash
adb shell cat /data/local/tmp/launcher_anim.conf
```

读取后必须：
1. 原样保留所有未知键（不要“整理”配置）；
2. 检查是否存在**重复键**——重复时后出现的生效，属隐患，应合并成一条；
3. 记录改动前的完整内容作为回滚快照。

### 1.3 写入（推荐方式：整文件替换，不要 `echo >>`）

```bash
# 1) 先在本地改好文件
# 2) 推送
adb push launcher_anim.conf /data/local/tmp/launcher_anim.conf
# 3) 重启桌面
adb shell am force-stop com.android.launcher3
adb shell input keyevent KEYCODE_HOME
```

禁止做法：
- `adb shell "echo key=value >> ..."` —— Android 的 toybox `sed -i` 不支持多表达式，且追加会产生重复键；
- 用 `sed -i` 一次改多个键（会报 `sed: -i on stdin`）；
- 直接编辑 APK 内的 assets（配置优先级：文件 > 内置默认）。

### 1.4 验证

```bash
adb logcat -c
adb shell am force-stop com.android.launcher3
adb shell input keyevent KEYCODE_HOME
sleep 6
adb logcat -d -s XlhCurve:V | grep -E "预设|app_open_x"
```

期望看到（默认档）：
```
桌面进程已加载，当前预设=ios26 reduceMotion=false durationScale=1.0
已替换曲线: com.android.launcher3:interpolator/app_open_x 预设=ios26 实现=SpringInterpolator ω0=11.424 ζ=1.000 k=130.51 c=22.85 T=0.55s
```

磨砂验证（要先手动弹一次浮层或打开文件夹）：
```bash
adb shell input swipe 130 1263 130 1263 1000   # 长按第一行图标（1080×2340 坐标）
adb logcat -d -s XlhGlass:V | grep 磨砂层
# 期望：磨砂层已生效 容器=DragLayer 虚化=9 个 blur=28.0 fade=360ms
```

---

## 2. 字段 schema（唯一权威表）

> 类型：`bool` 接受 `0/1/on/off/true/false/yes`；`num` 为十进制浮点；`enum` 见取值列。
> “夹取”表示代码里会强制限幅，写入越界值不会崩，但结果不等于你写的值。

| key | 类型 | 默认 | 取值 / 范围 | 语义 |
| --- | --- | --- | --- | --- |
| `preset` | enum | `ios26` | `ios26` `ios26-live` `zoom` `liquid` `interactive` `ca-default` `snappy` `coloros` `bounce` `ios` `fast` `off` | 曲线预设；`off` 完全不干预 |
| `open.dur` | num | `0.55` | 0.20–0.60（夹取） | 打开应用主转场时长（秒） |
| `open.bounce` | num | `0.0` | 0–0.30（夹取） | 回弹量，0=临界阻尼 |
| `snappy.dur` | num | `0.50` | 0.1–1.0 | 轻量弹出时长 |
| `snappy.bounce` | num | `0.15` | 0–0.5 | 轻量弹出回弹 |
| `duration` | bool | `1` | 0/1 | 时长分档开关 |
| `duration.scale` | num | `1.0` | 0.3–2.0 | 全局兜底倍率 |
| `dur.<ms>` | num | — | 0.3–2.0 | 精确到原始毫秒值，如 `dur.300` |
| `dur.short.max` | num | `200` | 50–1000 | 短动画阈值（毫秒） |
| `dur.tier.short` | num | — | 0.3–2.0 | 短档统一倍率 |
| `dur.tier.long` | num | — | 0.3–2.0 | 长档统一倍率 |
| `dur.default` | num | `1.0` | 0.3–2.0 | 兜底倍率 |
| `inherit` | bool | `1` | 0/1 | 打断继承速度 |
| `inherit.gain` | num | `0.5` | 0–3.0 | 继承比例 |
| `overshoot.max` | num | `1.0` | 1.0–1.05 | 弹簧输出上限；>1 会导致打开应用时窗口出屏 |
| `glass` | bool | `1` | 0/1 | 磨砂层开关（Android 12+ 有效） |
| `glass.blur` | num | `28` | 8–60 | 模糊半径（px） |
| `glass.fade` | num | `360` | 0–800 | 模糊淡入时长（ms） |
| `glass.tint` | num | `0.06` | 0–0.2 | 白色蒙版 alpha |
| `tilt` | bool | `0` | 0/1 | 陀螺仪倾斜/视差 |
| `tilt.px` | num | `8` | 0–30 | 平移上限（dp） |
| `tilt.deg` | num | `4` | 0–15 | 3D 倾斜角度上限（度） |
| `press` | bool | `0` | 0/1 | 按下缩放 |
| `press.scale` | num | `0.97` | 0.80–1.0 | 按下缩放比 |
| `press.dur` | num | `0.12` | 0.05–0.3 | 按下时长（秒） |
| `morph` | bool | `0` | 0/1 | 卡片展开视觉层（实测无效，保持 0） |
| `morph.dur` | num | `0.42` | 0.2–0.6 | 仅 morph=1 生效 |
| `morph.bounce` | num | `0.10` | 0–0.3 | 仅 morph=1 生效 |
| `morph.radius` | num | `26` | 0–40 | 终点圆角（dp），仅 morph=1 生效 |
| `curve.<res>` | spec | — | `spring:dur,bounce` 或 `bezier:x1,y1,x2,y2` | 单条资源覆盖，优先级最高 |

### 2.1 资源名白名单（`curve.<res>` 只认这些）

| 资源名 | 归属场景 |
| --- | --- |
| `app_open_x` | 打开应用横向位移（主转场） |
| `emphasized_interpolator` | 本 ROM 打开应用主曲线 |
| `three_point_fast_out_extra_slow_in` | AOSP 13 原版主曲线（兼容位） |
| `fast_out_slow_in` | 轻量弹出 / 短距离 |
| `linear_out_slow_in` | 收起 / 归位 / 淡出 |
| `fast_out_linear_in` | 快速起步后线性 |
| `linear_interpolator` | 纯 alpha，**不要覆盖** |

### 2.2 优先级（改动前必须理解）

曲线：`curve.<res>` > `preset` 档位分配 > 不干预
时长：`dur.<ms>` > `dur.tier.short|long` > `dur.default` > `duration.scale`

---

## 3. 任务配方（可直接照抄）

### 3.1 “打开应用更快一点”
```ini
open.dur=0.45
open.bounce=0.0
```
验证：`app_open_x ... T=0.45s`、`ζ=1.000`。

### 3.2 “有点回弹，但别出屏”
```ini
open.dur=0.45
open.bounce=0.10
overshoot.max=1.0     # 关键：>1 会让窗口边缘溢出屏幕
```

### 3.3 “整体动画放慢 10%”
```ini
duration=1
dur.default=1.1
```

### 3.4 “磨砂更轻 / 更慢”
```ini
glass.blur=20
glass.fade=500
glass.tint=0.05
```

### 3.5 “关掉磨砂 / 关掉倾斜 / 完全回原厂”
```ini
glass=0
tilt=0
preset=off
```

### 3.6 “只改某一条曲线”
```ini
curve.app_open_x=spring:0.42,0.12
curve.fast_out_slow_in=bezier:0.25,0.1,0.25,1
```
注意：`curve.*` 会绕过 `preset`，也会绕过 `open.dur/open.bounce`。

---

## 4. 安全边界（AI 不得越线）

1. **作用域只能是 `com.android.launcher3`**。不要给 `com.android.settings`、`system_server`、`android` 加 scope——历史上明确否决过“系统应用化/禁卸载”整套方案，用户已放弃。
2. **不写系统分区**（`/system`、`/vendor`）。配置只落 `/data/local/tmp/`。
3. **不改 APK 内 assets 当作运行配置**，运行以 `/data/local/tmp/launcher_anim.conf` 为准。
4. **`morph` 保持 0**：Launcher 窗口在应用窗口下层，该视觉层会被遮住，开启只会增加开销。
5. **`overshoot.max` 不要大于 1.0**，除非用户明确要求“要溢出/要弹”。>1 会造成打开应用时窗口露出一部分在屏幕外，这是已修复过的缺陷。
6. **改完必须验证日志**，不能只改文件就说完成；日志里没有对应的“已替换曲线 / 磨砂层已生效”，就等于没生效。
7. **遇到无法定位的问题，先回滚**：把 `preset=off`、`glass=0`、`tilt=0` 写回，确认桌面正常，再逐项打开定位。

---

## 5. 失败模式与回滚

| 症状 | 判断 | 处理 |
| --- | --- | --- |
| 日志无“桌面进程已加载” | 模块未启用 / scope 未勾 / 桌面未重启 | 启用模块，force-stop 桌面 |
| 有预设日志、无“已替换曲线” | 该 ROM 资源名不同 | 看 `桌面加载插值器:` 日志里的真实资源名，用 `curve.<真实名>` 覆盖 |
| 桌面持续模糊 | 磨砂层未清除（容器层级异常） | `glass=0` + 重启桌面；再看 `XlhGlass` 里 `磨砂层已清除` 是否出现 |
| 图标按一下变小不回弹 | `press` 与桌面自身 scale 动画冲突 | `press=0` |
| 打开应用窗口边缘出屏 | 弹簧过冲 | `overshoot.max=1.0` |
| 动画毫无变化 | `preset=off` 或配置没推送成功 | `adb shell cat` 复核文件内容 |

回滚快照示例（最小可用配置）：
```ini
preset=ios26
open.dur=0.55
open.bounce=0.0
glass=1
glass.blur=28
glass.fade=360
glass.tint=0.06
tilt=0
press=0
morph=0
overshoot.max=1.0
```

---

## 6. 当前设备事实（截至 2026-12-07）

```yaml
device: Xiaomi Mi 10 (umi)
rom: LineageOS 20 / Android 13 / API 33
launcher: Launcher3QuickStep (com.android.launcher3)
root: APatch
xposed: Vector (LSPosed 分支) + Zygisk Next
module_scope: com.android.launcher3 (user 0)
adb: C:\Users\22570\Downloads\platform-tools-latest-windows\platform-tools\adb.exe
screen: 1080x2340（截图 922x2000，坐标换算 ×0.854）
first_row_icon_tap: 130 1263
long_press_first_icon: swipe 130 1263 130 1263 1000
toolchain: JDK 17 / build-tools 34 / apktool 3.0.3
build: cd C:\Users\22570\Downloads\android-mods\launchercurve; .\build.ps1   (必须 pwsh 7)
sign: xlh.jks  storepass=android  keypass=android  alias=xlh
```

> 坐标换算：截图上的 (x, y) × 1.171 ≈ 真机坐标；真机 (x, y) × 0.854 ≈ 截图坐标。长按经常打偏到时钟小部件，打偏时弹出的是“小部件/移除”菜单而不是图标菜单。

---

## 7. 版本与变更约定

| versionName | 关键变化 |
| --- | --- |
| 2.0 | 场景时长分档、速度继承、磨砂层（截图方案，失败） |
| 2.1 | 磨砂改为实时 `RenderEffect`（浮层 + 文件夹）；过冲上限 1.0 |
| 2.2 | 按《卡片展开成窗口》规范：0.42s / bounce 0.12 / 按下 0.97（用户反馈手感变差） |
| 2.3 | 回退 0.55 / 0.0 / press=0，`openDur` 上限放宽到 0.6；关闭倾斜 |

AI 修改配置时**不要改 versionName**：版本只在重新编译 APK 时由 `AndroidManifest.xml` 决定。
新增 key 时，必须同时更新本文件第 2 节的 schema 表与 `Curves.java` 的注释，否则视为文档过期。
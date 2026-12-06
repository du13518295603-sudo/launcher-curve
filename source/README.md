# 桌面动画曲线模块 v2.0

只作用于 `com.android.launcher3`。把 Launcher 的插值器替换成 iOS 26 规范里的曲线，
保留陀螺仪视差，新增减弱动态效果（Reduce Motion）降级与过阻尼弹簧解。

## 场景映射（preset=ios26，默认档）

| Launcher 资源 | 对应 iOS 场景 | 实现 |
| --- | --- | --- |
| `app_open_x` / `emphasized_interpolator` / `three_point_fast_out_extra_slow_in` | 页面切换、打开应用 | Spring(duration 0.55, bounce 0) 临界阻尼 |
| `fast_out_slow_in` | 按钮点按、轻量弹出 | Spring(duration 0.50, bounce 0.15) snappy |
| `linear_out_slow_in` | 收起、归位、淡出 | cubic-bezier(0.0, 0.0, 0.58, 1.0) easeOut |
| `fast_out_linear_in` | 手势松手回位 | cubic-bezier(0.18, 1.0, 0.04, 1.0)（未公开曲线，社区实测） |
| `linear_interpolator` | 纯 alpha | 不干预 |

## 弹簧实现

- `SpringInterpolator.ofBounce(duration, bounce)`：ω0 = 2π/duration，ζ = 1 − bounce。
- 解析解分三支：欠阻尼 / 临界阻尼 / 过阻尼（v2 新增过阻尼双指数解）。
- 末尾按 x(T) 归一化，t=1 精确落在 1.0；过冲钳在 3%（Apple 对 Liquid Glass 的约束）。
- 刚度 k = ω0²、阻尼系数 c = 2ζω0，logcat 直接打印，可核对。

> 规范文档里 `damping = 1 − 4π·bounce/duration` 不能直接用：
> duration 0.5、bounce 0.15 会算出 ζ ≈ −2.77，负阻尼意味着能量被注入、弹簧发散。
> 这里改用 bounce = 1 − dampingFraction（WWDC23 的定义），
> 用文档自身数据自校验：0.825 ↔ 0.175，与 snappy 基础 bounce 0.15 同量级。

## 配置 /data/local/tmp/launcher_anim.conf

```
preset=ios26          # ios26 | ios26-live | liquid | interactive | ca-default | snappy | coloros | ios | fast | bounce | off
open.dur=0.55         # 打开应用弹簧感知时长
open.bounce=0.0       # 回弹量 0=临界阻尼
snappy.dur=0.50
snappy.bounce=0.15
tilt=1                # 陀螺仪视差
tilt.px=8             # 平移上限 dp（规范 ±8pt）
tilt.deg=0            # 3D 倾斜角度上限，0=只平移
reduce=auto           # auto 跟随系统动画倍率 | 1 强制降级 | 0 关闭
duration.scale=1.0    # ≠1 才挂 ValueAnimator.setDuration
curve.fast_out_slow_in=spring:0.30,0.85      # 单条资源覆盖
curve.app_open_x=bezier:0.18,1,0.04,1
```

改完不用重启手机，1 秒内生效；曲线在桌面下次加载插值器时读取。
更新模块后需 `am force-stop com.android.launcher3` 再按 Home。

## 减弱动态效果

`reduce=auto` 时读 `ANIMATOR_DURATION_SCALE` / `TRANSITION_ANIMATION_SCALE`，
任一为 0 即视为开启：所有弹簧降级成 easeOut、视差停止注册传感器。
`reduce=1` 可强制开启用于验证（logcat 里会看到全部变成 CubicBezierInterpolator）。

## 已知边界

- Launcher3 的动画时长是编译期常量，模块只能在插值器层替换；要到时长层只能靠 `duration.scale` 全局乘系数。
- “可中断转场 + 速度继承”属于 Animator 层能力，插值器拿不到上一段速度，这一条在模块层做不到。
- 卡片 hover 倾斜、Liquid Glass 材质形变属于渲染层效果，本次未实现（要改 View 变换与 RenderEffect）。
## v2.1 追加：Liquid Glass 磨砂层换实现（2026-12-07）

原方案「截图 → 缩小 → 贴 ImageView → RenderEffect 模糊」在 Launcher3 上走不通：
`root.draw(software canvas)` 会抛 `IllegalArgumentException: Software rendering doesn't support hardware bitmaps`
（Launcher 的图标/壁纸是 hardware bitmap），PixelCopy 又有时序问题（回调时浮层已出现）。

现方案：**实时模糊**
1. 在 `PopupContainerWithArrow#populateAndShowRows` / `Folder#animateOpen` 返回后（post 一帧），
   找到浮层所在容器（DragLayer）；
2. 对该容器内**除浮层分支外**的所有可见同级子 View 逐个 `setRenderEffect(createBlurEffect(blur))`；
3. 再压一层白色 tint（默认 alpha 0.05）做玻璃质感；
4. `handleClose` / `animateClosed` 时逐个 `setRenderEffect(null)` 并移除 tint。

优点：不用截图、无时序问题、内容是活的（时钟走动/翻页都实时模糊）。
配置项：`glass.blur`（默认 45，像素）、`glass.tint`（默认 0.07）。
实测日志：`磨砂层已生效 容器=DragLayer 虚化=9 个 blur=45.0`。

## v2.1 追加二（2026-12-07 凌晨）

1. **打开应用时窗口边缘露出屏幕外**：根因是弹簧插值输出的过冲上限 1.03 —— app open 的 fraction 超过 1 后，
   目标矩形会按超出比例外扩（1080 屏约 30px），表现就是"刚打开时有一点点在屏幕外"。
   现在 `app_open*` / `open*` 资源一律钳到 1.0，其余也默认 1.0，可用 `overshoot.max=1.03` 恢复旧手感。
2. **磨砂改为缓慢渲染**：新增 `glass.fade`（默认 360ms），用 ValueAnimator 逐帧从 0 重建 RenderEffect
   到目标半径，白 tint 同步淡入；模糊强度默认 28（原 45/60 过重）。
3. **文件夹也走磨砂**：`Folder#animateOpen / animateClosed` 已接入，实测日志
   `磨砂层已生效 容器=DragLayer 虚化=6 个 blur=28.0 fade=360ms`，关闭后 `磨砂层已清除`。

## v2.2 · 按《App 打开·卡片逐渐展开成窗口 转场实现规范》落地（2026-12-07）

### 已落地（launcher 侧可控部分）
| 规范要求 | 本模块实现 | 实测 |
| --- | --- | --- |
| 主转场 0.30–0.45s，dampingFraction 0.85–1.0 | `open.dur=0.42`、`open.bounce=0.12`（ζ=0.90），并在 `Curves.openDur()` 内做 0.2–0.5 夹取 | `app_open_x ω0=15.708 ζ=0.900 T=0.40s` |
| 阶段 0 按下 scale 0.96–0.98、0.1–0.15s | `PressHook` hook `View#setPressed`，只对 BubbleTextView / FolderIcon / ItemView 生效 | `press=1 press.scale=0.97 press.dur=0.12` |
| 新预设档 | `preset=zoom`（0.42/0.10） | 已生效 |
| Reduce Motion：去掉弹跳/按压/几何形变 | 曲线整体退化 `easeOut`，PressHook 跳过，MorphHook 跳过 | 已有 |
| 不要挂陀螺仪视差 | 视差是独立开关 `tilt`，与转场曲线互不影响 | 保持 |

### 做不到的部分（写清楚，避免误判）
- **窗口几何形变（窗口矩形/圆角/内容交叉淡入）**：由系统 RemoteAnimation + SurfaceControl 变换完成，属系统私有实现。模块层没有公开接口改这些 Rect，硬改 SurfaceControl 有黑屏/花屏风险，未做。
- **卡片展开视觉层（MorphHook，`morph=1` 实验开关）**：已实现并实测——点击图标瞬间在图标位置叠一张白色圆角卡片，按 0.42s / ζ=0.90 展开到全屏、圆角 26dp、图标淡出。但 **Launcher 窗口在应用窗口下层**，应用窗口一盖上来这层就被遮住，实际几乎看不到效果。故默认 `morph=0`，代码保留待用（除非有悬浮窗权限走 TYPE_APPLICATION_OVERLAY）。
- **交叉淡入源内容**：源是 launcher 图标、目标是应用窗口，跨进程窗口无法做内容级交叉淡入。

## v2.3 · 回退到 v2.1 手感（2026-12-07）

2.2 按规范调成 0.42s / bounce 0.12 / 按下 0.97 后实际手感变差，原因有两个：
1. 主转场 0.55 → 0.42，节奏明显变急；
2. 我在 `Curves.openDur()` 里加的 0.5s 上限，把 0.55 直接夹成了 0.5（日志 ω0=12.566 T=0.50s 就是被夹的结果）。

现在：上限放宽到 0.6s，`open.dur=0.55`、`open.bounce=0.0`（ζ=1.0 临界阻尼）、`press=0`，
日志回到 `app_open_x ω0=11.424 ζ=1.000 k=130.51 c=22.85 T=0.55s`，与 v2.1 一致。
`morph` 仍为 0，磨砂层与文件夹磨砂不受影响。

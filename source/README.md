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

## v2.4 · 只修 bug 不换手感（2026-12-07）

手感配置一个都没改（`open.dur=0.55` / `open.bounce=0` / `press=0` / `morph=0` / `tilt=0` 全原样），
日志里的曲线参数与 v2.3 逐字一致。改的全是内部路径：

**修掉的 bug**
1. `GlassHook.clearGlass()` 原来直接 `setRenderEffect(null)`，会把 View 自带的 RenderEffect 抹掉；现在反射读 `View#getRenderEffect` 存原值，关闭时原样装回。
2. `sBlurred` / `sOrigEffects` 两个平行数组在异常路径下会错位（可能把别人的 effect 装到另一个 View 上）；现在先取原值、再登记、最后才动手，严格一一对应。
3. `branchOf()` 从浮层向上爬时可能 NPE 或死循环；加了 null 判断和 40 层上限。
4. `TiltController` 心跳 `postDelayed` 无人取消 → Launcher 销毁后仍持有 Activity；新增 `detach()` / `shutdown()` / `mAlive`，并在 `Launcher#onDestroy` 调用。
5. `TiltController.resetView()` 原来调 `mView.animate().cancel()`，会顺手取消 Launcher 自己对 DragLayer 的属性动画；改成只还原 translation。
6. 拖拽图标时直接平移 DragLayer 会让落点坐标偏移；用反射缓存 `mDragObject` 判断拖拽中，跳过位移。
7. `GlassHook` 的 static 表握着 View 强引用，`onPause` / `onDestroy` 不清就是泄漏；新增 `GlassHook.release()` 接到两个钩子上。
8. `hookAllMethods("animateOpen")` 会命中多个重载，同一时刻出现「生效→清除→再生效」白建两遍模糊；加 250ms 防抖，日志会打「重复回调，跳过」。
9. `build.ps1` 输出名写死 `LauncherCurve-1.1.apk`，改成从 `$ver` 生成。

**性能路径**
- `DurationHook`：原来每次 `ValueAnimator.setDuration` 都 `new Throwable().getStackTrace()`（32 帧）；现在先看配置里有没有精确档位，没有就只在存在场景键（`dur.<大写字母>`）时才抓栈，且上限 16 帧。当前配置下**零抓栈**，日志打「抓栈=关闭」。
- `Curves`：新增不可变快照 `Snap`（volatile 发布，1s 重建），配置文件按 `lastModified+size` 指纹缓存；`reduceMotion()` 的 `Class.forName` + `getMethod` 只做一次，结果缓存 2s（原来每帧两次 binder 调用）。
- `SpringInterpolator`：`sStates` 换 `ConcurrentHashMap` 并缓存实例引用，去掉每帧的 `synchronized`；只读快照，不再每帧 `Float.parseFloat`。
- `CubicBezierInterpolator`：构造时建 129 点 LUT，运行期二分 7 次 + 线性插值（原来固定 20 次）。
- `GlassHook`：模糊半径按 6 档阶梯重建（原来每帧给 7 个 View 各 new 一个 RenderEffect），tint 淡入合并进同一个动画。
- `PressHook` / `MorphHook` / `CurveHook`：图标类判定、`getIcon` 反射、资源名查询全部加缓存。

**实测（小米 10 / LineageOS 24，`dumpsys gfxinfo` 同口径 6 轮文件夹开关）**

| 指标 | v2.3 | v2.4 |
| --- | --- | --- |
| Janky frames | 5.33% | 1.20% |
| 90th percentile | 26ms | 18ms |
| 95th percentile | 34ms | 26ms |
| Slow UI thread | 6 | 1 |

上滑抽屉场景：v2.3 784 帧 / 2.81% / 90th 10ms；v2.4 750 帧 / 2.67% / 90th 9ms（本来就不卡，差异在噪声量级）。

---

## 边缘保护（edge，默认开启）

**问题**：从最左/最右一列的图标打开应用时，动画里那张卡片贴着屏幕边缘长出来——实测卡片左边缘离屏幕只剩约 49px（13dp），比图标本体（左边缘 62px）还靠边 13px。直面屏顶多看着挤，曲面屏上这圈边缘会被弯折、发虚，观感明显不对劲。

**修法**：hook `com.android.launcher3.views.FloatingIconView#getLocationBoundsForView`（Launcher 计算"图标在屏幕上的矩形"的地方）。矩形离屏幕左右边缘不足 margin 时，只朝内挪不够的那一侧，另一侧不动；中间列的图标矩形本来就不触边，完全不受影响。

- 只改位置，不改尺寸，卡片仍然从图标位置长出来，不会有"凭空平移"的割裂感。
- 矩形宽度已经接近满屏（`width - 2*margin`）时直接跳过，避免把卡片推出另一侧。
- 调用频率是"每次打开/关闭动画一次"，无逐帧开销。

**实测**：微信（最左列，图标左边缘 62px）打开时，卡片从 left=49 修正到 left=59.4，与图标边缘基本齐平。

**配置**：`edge=1` 开启 / `edge=0` 关闭；`edge.margin=0.055` 为留白占屏宽比例（1080 屏约 60px），可调到 0.08 让边缘留更多，或 0 等价于关闭。改配置 1 秒内生效，无需重启桌面。

---

## 可选实验特性：曲线接管与区间时长（默认关闭）

> **v2.6 起默认关闭**（`curve.static=0`、`duration=0`），装上后手感与 v2.4 完全一致，只保留代码结构。
> 这一段是当时尝试接管 app 打开 / 关闭过渡的记录，想试再手动打开开关，不喜欢就设回 0。

### 一、为什么之前「曲线改了但看不出变化」

逆向后确认，打开 / 关闭 app 的过渡在 A17 上走的是两条完全不同的路：

1. **桌面内动画**（文件夹、抽屉、弹层）：走 `AnimationUtils.loadInterpolator` 读 XML 资源 —— v2.4 的资源名替换一直有效。
2. **打开 app 的窗口动画**：`QuickstepTransitionManager#getOpeningWindowAnimators` 现场 `new` 一个 AnimatorSet，子动画要么用 `Interpolators` 的 `public static final` 字段，要么干脆不设曲线（吃 AnimatorSet 默认的加速-减速）。资源名 hook 完全够不着。

**试过但失败的方案**：反射直接写 `com.android.app.animation.Interpolators` 的静态字段（`AGGRESSIVE_EASE` 等 4 个）。实测全部写不进去 —— 这个类在 boot classpath，ART 对 static final 有写保护，`Field.set` 和「清 modifiers 再写」两种写法都被拒：

```
W XlhCurve: Interpolators 全部写不进去（可能被 AOT 内联），本次不再重试
```

**最终方案**：放弃写字段，改成**接手返回值**。

- hook `QuickstepTransitionManager#getOpeningWindowAnimators` / `#getOpeningWindowAnimatorsForWidget`（`hookAllMethods`，不关心重载），在 after 里把返回的整棵 Animator 树递归换成当前预设曲线（`open.dur` / `open.bounce`）。
- 另外拿 `Interpolators` 的四个原件（`AGGRESSIVE_EASE` / `DECELERATE_1_5` / `FAST_OUT_SLOW_IN` / `EMPHASIZED`）当哨兵，在 `AnimatorSet` / `ValueAnimator` 的 `setInterpolator` 和 `ValueAnimator.start` 上做**引用比对替换**——传进来的正好是系统原件才换，其它曲线一律不碰。
- 全部是引用比较，命中才走替换，替换结果按 preset 缓存；`Animator#setInterpolator` 是抽象方法挂不上，已跳过（有 `AnimatorSet` + `ValueAnimator` 两处覆盖）。

实测：每次打开 app 都有 `打开动画已套曲线 #N SpringInterpolator`，桌面内容动画与窗口动画的曲线统一到同一版预设，不会再出现「图标飞得快、卡片出来慢」的割裂。

### 二、时长配置原来一直在空转

v2.4 的档位是精确毫秒匹配（`dur.300=0.90` 这种），但实测桌面过渡的真实档位是 322 / 350 / 410 / 427 / 436 / 448ms 这种连续值，每次都略有不同，**一条都命中不了**，全部落到 `dur.default=1.0`。

改法：加区间档，插在精确档之后、tier 之前。

```
dur.range.min=280
dur.range.max=720
dur.range.mul=0.90
```

实测生效（`logcat -s XlhDur`）：

```
档位 300ms ×0.9 → 270ms
档位 350ms ×0.9 → 315ms   ← 打开 app 的主时长
档位 500ms ×0.9 → 450ms
档位 600ms ×0.9 → 540ms
档位 200ms ×1.0 → 200ms   ← 区间外的短反馈不动
档位 150ms ×1.0 → 150ms
```

好处是「大的过渡提速、小的反馈保持原节奏」，不会把点击手感一起变毛躁。

### 三、性能回归

`dumpsys gfxinfo com.android.launcher3`，6 轮文件夹开关：

| 指标 | v2.4 | v2.5 |
| --- | --- | --- |
| Total frames | 499 | 455 |
| Janky frames | 1.20% | 1.54% |
| 90th percentile | 18ms | 20ms |
| 95th percentile | 26ms | 24ms |
| Slow UI thread | 1 | 1 |

帧数是动画时长变化带来的（过渡整体缩短约 10%），百分比与百分位在噪声量级，没有新增卡顿。回归覆盖：打开微信 → 返回 → 打开文件夹 → 返回 → 上滑抽屉 → 返回，`logcat` 无 FATAL / ANR。

### 四、新增配置项

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `curve.static` | 1 | 是否接管 `Interpolators` 标准曲线（0 = 只保留 v2.4 的资源名替换） |
| `dur.range.min` | 280 | 区间档下界（ms） |
| `dur.range.max` | 720 | 区间档上界（ms） |
| `dur.range.mul` | 0.90 | 落在区间内的时长系数 |

改配置 1 秒内生效；`preset` 变了会在下一次 `Launcher.onResume` 自动重刷曲线。

---

## v2.6：回到 v2.4 的手感

上一版把 app 打开 / 关闭的曲线和时长都接管了，实测手感反而变钝（窗口动画比原来重、收尾拖沓）。这一版把这些改动全部退回默认关闭：

- `curve.static=0`：不碰 `Interpolators` 的标准曲线，打开动画保持系统原本的节奏。
- `duration=0`：不改写任何动画时长，350 / 500 / 600ms 这些档位原样保留。

代码结构保留，只是不再默认生效。当前生效的只有 v2.4 那套「资源名替换」（文件夹、抽屉、弹层）+ 边缘保护 + 磨砂：

```
I XlhCurve: 已替换曲线: android:interpolator/fast_out_slow_in 预设=ios26 实现=SpringInterpolator T=0.50s
I XlhCurve: 已替换曲线: com.android.launcher3:interpolator/app_open_x 预设=ios26 实现=SpringInterpolator T=0.55s
```

`XlhDur` 与 `曲线接管就绪` 两条日志在新版本里不会出现，可以用来确认已经退回。

顺手收掉的：`EdgeHook` 的边缘修正日志从 6 条收到 3 条，启动日志更干净。

想再试回那套实验特性的，把配置改成：

```
curve.static=1
duration=1
dur.range.min=280
dur.range.max=720
dur.range.mul=0.90
```

改完 1 秒内生效，不用重装。

---

## v2.7：把打开 / 关闭动画换成录屏里那套手感

用户提供了一段 vivo OriginOS 的 65 秒录屏（`Screenrecording_20261207_234516.mp4`），
要求桌面过渡动画做到"跟录屏差不多"。逆向后得出目标参数（见 `wal\录屏逆向报告.md`）：

- 关闭动画 350 ms 收敛
- 无明显回弹（临界阻尼）
- 慢启动、中段快、快速收尾

### 做法

应用打开 / 关闭的窗口动画在 A17 上走 `com.android.quickstep.util.RectFSpringAnim`，
内部三条独立弹簧：`mRectScaleAnim`（尺寸）、`mRectXSpring`、`mRectYSpring`（位移）。
**不是 Interpolator，所以改曲线字段没用**——v2.5 走弯路的根因就在这。

新增 `CloseSpringHook`：挂 `RectFSpringAnim#start`，在动画启动后把三条 `SpringForce`
的 `stiffness` / `dampingRatio` 改成配置值。纯反射实现，不引 androidx 依赖。

```java
// src/com/xlh/launchercurve/CloseSpringHook.java
XposedBridge.hookAllMethods(cls, "start", new XC_MethodHook() {
    protected void afterHookedMethod(MethodHookParam param) {
        apply(param.thisObject);   // 改三条 SpringForce
    }
});
```

### 配置

| 键 | 默认 | 说明 |
|---|---|---|
| `close.spring` | 1 | 0 = 完全不接管，回到原厂动画 |
| `close.stiffness` | 560 | 刚度，越大越快 |
| `close.damping` | 1.0 | 1.0 = 临界阻尼、无回弹；<1 会有回弹 |
| `close.spring.xy` | 1 | 0 = 只改尺寸、位移保持原厂 |

改完 1 秒生效，不用重启桌面。

### 实测

- 关闭动画总长 **400 ms**（目标 350 ms，差 50 ms）
- 无回弹
- 曲线形态：0–60 ms 缓慢启动 → 60–200 ms 快速收缩并位移到图标 → 200–400 ms 淡出收尾
- 提高到 560 后时长没再缩短，说明 Launcher3 侧还有一层固定的尾巴，不是弹簧能压掉的

### 已知差异

1. **收缩段偏短**：录屏里 350 ms 全程都在"缩"，这边 160 ms 就落到图标位置了，后 240 ms 是图标淡出。
   这是 `FloatingIconView` 的 bounds 线性插值 + `RectFSpringAnim` 的 scale 两者叠加的结果，改弹簧改不掉。
2. **中间帧矩形会变形**（宽缩得快、高缩得慢），同样是 Launcher3 原生的 rect 插值行为，
   v2.4 就有，跟这次改动无关。关掉 `edge` 对照验证过，形状一样。
3. **背景模糊**没动。录屏里背景有 550–600 ms 的独立淡化，这边用的是 Launcher3 自带的壁纸缩放，
   没有单独接管。

### 与 v2.4 基准的关系

v2.4 打开的观感没变（`open.dur` / `open.bounce` 未改），只接管了窗口弹簧。
如果觉得不合适，把 `close.spring=0` 就退回原厂。

---

## v3.0 / 3.1：打断转场接管

### 背景

v2.7 / 2.8 试图用"调弹簧参数"来改善打断，实测无效。原因是打断时系统**根本不会创建第二个关闭动画**：
`RemoteAnimationRunnerCompat$1.mergeAnimation()` 里第一件事就是 `releaseAllSurfaces()`，
surface 被扔掉，之后 `RectFSpringAnim#start` 一次都不调，界面硬切。
这也是 Phase 0 里那几个半透明重影帧的来源。

### Phase 0 对照实测

| 场景 | mergeAnimation | RectFSpringAnim#start |
| ---- | ---- | ---- |
| 正常打开 | 不调用 | 有 |
| 正常关闭 | 不调用 | 有 |
| 打开途中打断 | **调用** | **没有** |

结论：`mergeAnimation` 是一条**只在打断时进入的独立通道**，正常开关都走不到。
所以在这里做接管，影响面只有一次打断。

打断进入时的参数：3 条 change，`leashOk=3/3` 全部非空，其中 mode=3 是退往后台的 app。

### 3.1 的做法

不自己驱动 surface（原计划那套 `SurfaceControl.Transaction` 逐帧 `setMatrix` 没用到），
而是**复刻系统默认的收尾顺序，只改执行线程**：

```java
// 默认实现（binder 线程）
synchronized (mFinishRunnables) { finish = mFinishRunnables.remove(mergeTarget); }
t.close();
info.releaseAllSurfaces();
if (finish == null) return;
val$runner.onAnimationCancelled();
finish.run();
```

接管版：在 `beforeHookedMethod` 里先取出 `finish`，然后 `setResult(null)` 跳过整段默认实现，
再 post 回**主线程**，按 `releaseAllSurfaces → onAnimationCancelled → finish.run()` 的顺序补完。

**关键差异在调用线程。** 默认在 `binder:xxx_N` 上调 `onAnimationCancelled()`，
launcher 那边读到的状态不完整，直接跳过关闭动画；post 回主线程再调，
`QuickstepTransitionManager` 就会正常启动 `getClosingWindowAnimators`，播一次真正的关闭动画。

### 实测结果

- 按 Home 打断：0.24s 全屏 → 0.30s 70% → 0.36s 50% → 0.43s 卡片 → 0.55s 回图标，六点连成平滑收缩线，无重影。
- 按 BACK 打断：同样走 `mergeAnimation`（change 里带 mode=2 CLOSE），收缩同样连续。
- 正常打开、正常关闭：不进入该 hook，行为与 3.0 之前完全一致。

### 配置

| 键 | 默认 | 说明 |
| ---- | ---- | ---- |
| `rev.enable` | 0 | 打断转场接管总开关。0 = 完全回到默认行为 |
| `rev.hold` | 0 | 收尾前冻结时长（ms）。调试用，0 = 立即收尾 |

### 已知边界

1. **起点多数是全屏。** app 铺满太快（微信约 100ms 就出 splash），"半展开"的视觉窗口只有不到 100ms。
   用 `input` 命令很难精确停在那个窗口里，实测下来起点基本都已经是全屏。
   机制上是从当前状态开始缩，不是从图标重新开始，这一点由 0.30s 那帧的卡片位置可以确认。
2. **卡片底下是桌面。** app 已退到后台，缩回过程中透出来的是壁纸不是 app 内容。
   要做到 vivo 那种"app 内容跟着一起缩"，需要连 mode=3 的 TO_BACK 时机一起掌握，不在本版范围。
3. `merge.probe` 是 Phase 0 留下的只读探针，默认开，只在打断时打一行日志，无副作用。

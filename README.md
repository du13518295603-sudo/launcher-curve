# LauncherCurve

给 AOSP 系桌面（Launcher3）换一套顺手的动画曲线，顺便修掉了几个看着别扭的地方。

只作用于 `com.android.launcher3`，不碰系统分区，不改别的应用，出问题删掉配置文件就回来了。

![长按浮层](docs/img/popup.jpg)
![打开文件夹](docs/img/folder.jpg)

## 起因

手上一台小米 10 刷了 LineageOS 20（AOSP 13），桌面动画是 AOSP 默认那种：打开应用一刀切地放大，收起归位硬邦邦，长按菜单背后是纯黑一块。iOS 那套弹簧感没法直接搬，但曲线是能换的——Launcher3 里所有动画的插值器都从 `AnimationUtils.loadInterpolator` 出来，从这里拦就行。

于是有了这个模块。后来陆陆续续加了几样东西，都是自己用着难受才补的：

- **曲线**：打开应用、轻量弹出、归位，各自换成弹簧或贝塞尔
- **按场景改时长**：AOSP 有 80 到 600ms 一堆时长常量，能按毫秒分档缩放
- **打断继承速度**：手快连续操作时，新动画别从 0 起步，接着上一段的速度走
- **浮层/文件夹磨砂**：长按图标、打开文件夹时，背后桌面实时模糊（Android 12 以上）
- **按下反馈**（默认关）：图标按下缩到 0.97，松开弹回

## 适配

| 系统 | 情况 |
| --- | --- |
| Android 13（AOSP/LineageOS） | 全部功能，实测环境：小米 10 + LineageOS 20 |
| Android 12 / 12L | 全部功能，磨砂靠 `RenderEffect`，API 31 起才有 |
| Android 8–11 | 曲线、时长、继承可用，磨砂自动跳过 |
| MIUI / HyperOS / One UI / ColorOS 桌面 | 不行，它们不是 Launcher3，类名和资源都对不上 |
| Nova / Lawnchair / Niagara | 不行，不走 Launcher3 的插值器加载 |
| Pixel 官方桌面 | 大概率可以，资源名一致，没实测 |

要求：LSPosed / Vector / APatch+Zygisk 这类 Xposed 环境，模块作用域只勾 `com.android.launcher3`。

## 安装

1. 装 `apk/LauncherCurve-2.3.apk`
2. 在 Xposed 管理器里启用模块，作用域只勾桌面（`com.android.launcher3`）
3. 把 `source/launcher_anim.conf` 推到手机：
   ```bash
   adb push launcher_anim.conf /data/local/tmp/launcher_anim.conf
   ```
   不推也行，模块内置了同样的默认值。
4. 重启桌面：
   ```bash
   adb shell am force-stop com.android.launcher3
   adb shell input keyevent KEYCODE_HOME
   ```
5. 看日志确认挂上了：
   ```bash
   adb logcat -s XlhCurve:V
   ```
   正常会看到 `桌面进程已加载，当前预设=ios26` 和几行 `已替换曲线: ... ω0=11.424 ζ=1.000 ... T=0.55s`

## 配置

配置文件 `/data/local/tmp/launcher_anim.conf`，`键=值` 一行一条，改完不用重装，重启桌面就生效。完整字段见 [docs/使用手册.md](docs/使用手册.md)，这里说最常动的几个。

**打开应用的手感**

```ini
open.dur=0.55      # 时长，0.20–0.60，越小越急
open.bounce=0.0    # 回弹，0 是临界阻尼不弹；0.12 会轻轻弹一下
```

稳一点就 0.55/0，想活泼点 0.45/0.10。注意 `overshoot.max` 别大于 1.0，否则打开应用那下窗口边缘会冲出屏幕。

**磨砂**

```ini
glass=1
glass.blur=28      # 模糊半径，8–60，28 算克制，45 很明显
glass.fade=360     # 淡入时长，想"慢慢糊上去"就写 600
glass.tint=0.06    # 白色蒙版浓度
```

**整体节奏**

```ini
dur.default=1.0    # 全局倍率
dur.300=0.9        # 单独调某一档，先用 XlhDur 日志看实际毫秒值
```

**恢复原样**

```ini
preset=off
glass=0
tilt=0
```

## 日志

| Tag | 看什么 |
| --- | --- |
| `XlhCurve` | 预设、换了哪些曲线、弹簧参数 |
| `XlhDur` | 某一档时长实际乘了多少 |
| `XlhGlass` | 磨砂层是否插入、容器名、虚化几个 View |
| `XlhPress` | 按下反馈挂没挂上 |

`ω0=11.424 ζ=1.000 k=130.51 c=22.85 T=0.55s` 这行是弹簧的角频率、阻尼比、刚度、阻尼、感知时长。ζ=1.0 就是不回弹的临界阻尼。

## 已知做不到的

说清楚，省得有人白折腾：

- **窗口几何形变**（卡片展开成窗口、圆角过渡、内容交叉淡入）是系统 RemoteAnimation + SurfaceControl 干的，模块层没有公开接口，硬改 SurfaceControl 有黑屏风险，没做。
- 试过做一层"图标卡片展开"的视觉层，代码在 `MorphHook.java`，默认关着。原因是 Launcher 窗口在应用窗口下层，应用一盖上来这层就被遮住，实际看不到。
- **时长只能乘系数**，Launcher3 里那些时长是编译期常量，改不了具体数值。
- **速度继承是行为等价实现**，在插值器里按资源名跨实例记速度，不是 Animator 层的真继承。

## 自己编

没有用 Gradle，`build.ps1` 直接调 aapt2 / d8 / apksigner。

需要 JDK 17、build-tools 34（含 aapt2、d8、zipalign、apksigner），路径在 `source/build.ps1` 顶部的 `$tc` 里，改成自己的。然后在 PowerShell 7 里跑：

```powershell
cd source
pwsh .\build.ps1
```

产物固定叫 `LauncherCurve-1.1.apk`（脚本里写死的），要发布自己改名。

签名用的是自签 `xlh.jks`，仓库里没带，自己生成一个：

```bash
keytool -genkey -v -keystore xlh.jks -alias xlh -keyalg RSA -keysize 2048 -validity 10000
```

## 目录

```
apk/         编译好的模块
docs/        使用手册、给 AI 的读写说明
source/
  src/       模块源码
  api/       Xposed API 桩，只用来编译
  build.ps1  一键构建
  launcher_anim.conf  默认配置
```

## 许可

MIT，见 [LICENSE](LICENSE)。
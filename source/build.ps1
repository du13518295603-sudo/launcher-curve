# 一键构建 LauncherCurve（无需 Gradle / Android Studio）
$ErrorActionPreference = "Stop"

$tc   = "C:\Users\22570\Downloads\android-mods\toolchain"
$jdk  = "$tc\jdk\jdk-17.0.2"
$bt   = "$tc\bt\android-14"
$plat = "$tc\plat\android-35\android.jar"
$p    = "C:\Users\22570\Downloads\android-mods\launchercurve"

$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$bt;$env:PATH"

foreach ($d in @("$p\out\api", "$p\out\cls", "$p\out\dex")) {
    New-Item -ItemType Directory -Force -Path $d | Out-Null
    Remove-Item "$d\*" -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host "[1/6] 编译 Xposed API 桩"
& javac -encoding UTF-8 -nowarn -d "$p\out\api" (Get-ChildItem "$p\api" -Recurse -Filter *.java | ForEach-Object FullName)
if ($LASTEXITCODE -ne 0) { throw 'javac 编译 API 桩失败' }
& jar cf "$p\out\api.jar" -C "$p\out\api" .

Write-Host "[2/6] 编译模块"
& javac --release 8 -encoding UTF-8 -nowarn -cp "$plat;$p\out\api" -d "$p\out\cls" (Get-ChildItem "$p\src" -Recurse -Filter *.java | ForEach-Object FullName)
if ($LASTEXITCODE -ne 0) { throw 'javac 编译模块失败' }
& jar cf "$p\out\classes.jar" -C "$p\out\cls" .

Write-Host "[3/6] d8 生成 dex"
& "$bt\d8.bat" --release --min-api 21 --lib "$plat" --lib "$p\out\api.jar" --output "$p\out\dex" "$p\out\classes.jar"

Write-Host "[4/6] aapt2 链接清单与 assets"
& "$bt\aapt2.exe" link -o "$p\out\base.apk" --manifest "$p\AndroidManifest.xml" -I "$plat" -A "$p\assets"

Write-Host "[5/6] 合并 dex 并对齐"
Copy-Item "$p\out\base.apk" "$p\out\work.apk" -Force
& jar uf "$p\out\work.apk" -C "$p\out\dex" classes.dex
& "$bt\zipalign.exe" -f -p 4 "$p\out\work.apk" "$p\out\aligned.apk"

Write-Host "[6/6] 签名"
& apksigner sign --ks "$p\xlh.jks" --ks-pass pass:android --key-pass pass:android `
    --v1-signing-enabled true --v2-signing-enabled true `
    --out "$p\LauncherCurve-1.1.apk" "$p\out\aligned.apk"

Write-Host ("完成: " + $p + "\LauncherCurve-1.1.apk  " + (Get-Item "$p\LauncherCurve-1.1.apk").Length + " 字节")


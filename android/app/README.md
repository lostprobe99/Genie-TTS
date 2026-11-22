# GENIE Android App

GENIE 的官方 Android 客户端（TTS 推理在端上运行，ONNX Runtime + arm64-v8a）。

## 环境要求

| 项目 | 版本 |
|---|---|
| JDK | 17 |
| Android Gradle Plugin | 8.13.0 |
| Gradle（由 wrapper 自动下载） | 8.14.4 |
| Kotlin | 2.0.21 |
| compileSdk / targetSdk | 35 |
| minSdk | 26 |

## 构建

在 `android/app` 目录下执行（Gradle wrapper 会自动下载并固定 Gradle 8.14.4，无需本机安装 Gradle）：

**Windows（PowerShell / CMD）：**

```powershell
.\gradlew.bat :app:assembleDebug
```

**Linux / macOS：**

```bash
./gradlew :app:assembleDebug
```

构建产物位置：

```
app/build/outputs/apk/debug/app-debug.apk
```

### 其他常用命令

```powershell
# 构建 release 包
.\gradlew.bat :app:assembleRelease

# 构建并安装到已连接的设备
.\gradlew.bat :app:installDebug

# 运行单元测试（app/src/test）
.\gradlew.bat :app:testDebugUnitTest

# 清理构建产物
.\gradlew.bat :app:clean
```

## 用 Android Studio 打开

1. 使用 **Android Studio Narwhal (2025.1.3) 或更新版本**（需支持 AGP 8.13）；
2. File → Open，选择 `android/app` 目录（即 `settings.gradle.kts` 所在目录），**不要**选仓库根目录；
3. 首次同步会自动下载依赖。

## 签名说明

debug 和 release 均使用仓库内的 `debug.keystore`（密码 `android`），
仅供开发调试；正式发布请替换为自己的签名配置。

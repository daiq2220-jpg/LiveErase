# 灵动去印 (LiveErase) — 安卓动图与实况图去水印软件

**灵动去印 (LiveErase)** 是一款专为 Android 打造的**纯本地离线**动图与实况图（Live Photo / Motion Photo）去水印应用。使用原生 **Kotlin + Jetpack Compose + OpenCV + Android MediaCodec** 开发，不上传云端，不依赖易失效的第三方外链接口。

## 核心功能

- **实况图 (Live Photo / Motion Photo) 原格式去水印**：
  - 自动识别谷歌 Pixel、小米、三星、OPPO、vivo、荣耀及小红书等平台保存的安卓实况图（支持 Motion Photo v1 / v2 XMP 及 `ftyp` 偏移扫描）。
  - 自动拆解**高清静态封面**与**内嵌动态 MP4 视频**，同步逐帧去除水印并保留原声。
  - 重新封装写入双版本 XMP 元数据（`GCamera:MotionPhoto` + `Container:Directory` + `GCamera:MicroVideoOffset`），导出保存为 `MVIMG_*.jpg`，相册直接识别为可播放的实况图。
- **GIF / WebP 动图逐帧去水印**：
  - 支持 GIF87a/GIF89a 与动态 WebP (`VP8X`/`ANIM`/`ANMF`) 逐帧解码与批量去水印。
  - 内置纯 Kotlin NeuQuant + LZW GIF89a 编码器，支持导出为无限循环 GIF 或 H.264 MP4。
- **交互式水印标注与实时预览**：
  - 支持**矩形框选**（适合角落文字/Logo 水印，支持多框选）和**自由画笔涂抹**（适合不规则水印）。
  - 支持时间轴拖动、播放/暂停检查每一帧，以及**单帧修复效果即时预览**。
- **ROI 局部加速修复引擎**：
  - 内置 OpenCV **Telea 快速修复** 与 **Navier-Stokes 平滑修复** 算法，以及零依赖的**谐波边界扩散**备选引擎。
  - 仅在水印外扩 ROI 邻域内计算，逐帧处理速度提升 10~30 倍。

## 项目结构

```text
LiveErase/
├── app/src/main/java/com/liveerase/app/
│   ├── LiveEraseApp.kt                  # OpenCV 本地初始化
│   ├── MainActivity.kt                  # 入口与原文件选择器 (OpenDocument)
│   ├── engine/
│   │   └── WatermarkInpainter.kt        # ROI 局部 OpenCV Telea/NS + 谐波扩散引擎
│   ├── media/
│   │   ├── MediaModels.kt               # 媒体模型、归一化水印 Mask 与 ROI 计算
│   │   ├── MotionPhotoCodec.kt          # 安卓实况图 (Motion Photo v1/v2) 拆解与封装
│   │   ├── GifCodec.kt                  # GIF 解码 + NeuQuant/LZW 编码器
│   │   ├── WebpFrameDecoder.kt          # 动态 WebP (ANMF) 帧解析器
│   │   ├── VideoCodec.kt                # MediaCodec 硬件编解码 + 音轨无损复用
│   │   └── MediaRepository.kt           # 媒体加载、逐帧处理管线与相册写入
│   └── ui/
│       ├── EditorViewModel.kt           # 状态管理、撤销栈、播放与导出调度
│       ├── HomeScreen.kt                # 首页与格式说明
│       ├── EditorScreen.kt              # 框选/涂抹画布、时间轴、预览与导出弹窗
│       └── theme/Theme.kt               # 深色专业编辑器主题
├── app/src/test/java/com/liveerase/app/media/
│   └── MotionPhotoCodecTest.kt          # 实况图封装与解析单元测试
└── .github/workflows/build-apk.yml      # GitHub Actions 自动打包 APK
```

## 编译与安装 APK

### 方式一：Android Studio 本地编译（推荐）
1. 安装 [Android Studio](https://developer.android.com/studio)（自带 JDK 17 与 Android SDK）。
2. 打开 `LiveErase` 目录，等待 Gradle 自动同步依赖（包含 Maven Central 官方 `org.opencv:opencv:4.10.0`）。
3. 连接安卓手机（开启 USB 调试）点击 **Run**，或点击菜单 **Build → Build Bundle(s) / APK(s) → Build APK(s)** 生成安装包。

### 方式二：GitHub Actions 云端一键打包（无需本地安装环境）
1. 将本目录推送到任意 GitHub 仓库。
2. 打开仓库的 **Actions → Build Android APK**，等待约 2 分钟构建完成。
3. 在构建结果的 **Artifacts** 中下载 `LiveErase-debug-apk` 并安装到安卓手机即可。

## 注意事项
- 在首页点击选择文件时，应用使用系统 `OpenDocument` 文件选择器直接读取原始文件字节，避免系统相册选择器自动转码导致实况图内嵌视频丢失。
- 导出后的文件默认保存在手机相册的 `Pictures/LiveErase`（实况图/GIF）或 `Movies/LiveErase`（MP4）目录下。

# LiveGun · Live 拆帧

Android 上把「动态照片 / Live Photo」拆成一帧一帧 JPG 的小工具。纯原生 Java 实现，不依赖 ffmpeg，也不依赖任何第三方库，APK 只有 90 多 KB。

## 它解决什么问题

小米、三星、Google 相机拍出来的「运动照片」，以及 iPhone 的 Live Photo，在文件系统里看起来就是一张普通 `.jpg` 或 `.heic`，肉眼分不出哪个藏了视频。LiveGun 直接把整个相册扫一遍，只把真的带视频的挑出来。

拆完不是一股脑全存进去，而是先进预览网格让你挑，选中的才落进相册。

## 功能

- **扫描相册**：逐个读文件内容里的 XMP `MotionPhoto` 标记，只列出真正的 Live 图；支持中途停止，进度实时刷新，结果会缓存，下次进 App 不用重扫
- **手动选择**：可以直接选小米运动照片、iPhone 的 HEIC+MOV 配对、或任意 mp4/mov
- **两层挑选**：先勾要拆哪几张 Live 图，再勾要存哪几帧
- **帧预览**：三列网格，长按全屏查看，**左右滑动切换上一帧/下一帧**，顶部显示 `3 / 70`
- **回到上次结果**：拆完不小心按返回，主界面还有「继续查看上次拆解的 N 帧」按钮
- **直接入相册**：保存后写入 `Pictures/LivePhotoFrames/<原文件名>/`，MediaStore 自动登记

## 支持的输入

| 类型 | 来源 | 识别方式 |
|---|---|---|
| Motion Photo | 小米 / 三星 / Google 相机 | JPEG 尾部内嵌 MP4，XMP `Container:Directory` 里 `Semantic="MotionPhoto"` |
| iPhone Live Photo | iPhone 导出 | 同目录同名 `IMG_0001.HEIC` + `IMG_0001.MOV` |
| 普通视频 | mp4 / mov / m4v / 3gp / mkv | 直接抽帧 |

## 构建

需要 JDK 17+、Android SDK（compileSdk 37 / buildTools 37.0.0）。

```sh
git clone https://github.com/zzzgmm/livegun.git
cd livegun
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew :app:assembleRelease
```

产物在 `app/build/outputs/apk/release/app-release.apk`，用 debug key 签名，可以直接安装。

## 实现要点

这几个是实际踩出来的坑，记下来省得别人重踩。

### 1. 解码不能走 ImageReader + Surface

用 `MediaCodec` 解到 `ImageReader` 的 Surface 上取帧，在部分机型（实测小米 / 高通）拿到的像素是错位的花屏。改成 `codec.getOutputImage(index)` 拿解码器原生 YUV，按 plane 的 `rowStride` / `pixelStride` 自己转 RGB 才正常。

```java
Image img = codec.getOutputImage(outIdx);
// 读 planes[0..2]，按 stride 取值，注意用相对读（buf.position + buf.get(byte[],..)）
```

绝对索引 `buf.get(int)` 越界会直接 SIGSEGV，不是抛异常。

### 2. 有限范围（tv range）必须拉伸

相机视频的 `color_range` 基本都是 `tv`，Y 只用到 16–235。直接当 0–255 用会导致对比度被压缩，画面发灰泛白：

```java
if (limited) {
    Y = (Y - 16) * 255 / 219;
    U = 128 + (U - 128) * 255 / 224;
    V = 128 + (V - 128) * 255 / 224;
}
```

同时色彩矩阵要按 `color-standard` 选 BT.601 / BT.709 / BT.2020，用错会偏色。

### 3. 预览缩略图不要设透明度

给未选中的缩略图设 `alpha = 0.82` 叠在浅色背景上，看起来就像图片本身泛白。选中状态用勾选标记区分就够了。

### 4. 帧缓存放 filesDir 而不是 cacheDir

`cacheDir` 在存储紧张时会被系统清理，用户返回主界面再点「继续查看」就空了。

### 5. edge-to-edge 要手动补 insets

`targetSdk 35+` 后 Android 15 强制 edge-to-edge，内容会钻到状态栏底下。需要在 Activity 里用 `setOnApplyWindowInsetsListener` 给根视图补 padding，见 `Ui.java`。

## 项目结构

```
app/src/main/java/io/github/mangi/livegun/
├── MainActivity.java          主界面、扫描、拆帧流程
├── LivePickerActivity.java    扫描结果列表（勾要拆哪些）
├── PreviewActivity.java       帧预览网格 + 全屏滑动查看 + 保存
├── FrameDecoder.java          MediaCodec 解码 + YUV→RGB
├── MotionPhoto.java           Motion Photo XMP 解析 + 内嵌视频提取
└── Ui.java                    系统栏 insets 适配
```

## 许可

MIT

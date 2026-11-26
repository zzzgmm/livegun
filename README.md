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

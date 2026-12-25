# 照片留声机

为照片添加录音和字幕的 Android 应用。

- 从相册、文件或相机添加照片，在应用内管理和查看。
- 每张照片可保存多条音轨，支持普通话离线转写和字幕编辑。
- 导出携带原图、录音和字幕的 JPG / PNG，支持扫码配对并通过 Wi-Fi Direct 分享。

**设备要求**

- **系统**：Android 9（API 28）及以上。自动化设备测试覆盖 Android 9 和 Android 16。
- **处理器**：支持 ARM64（`arm64-v8a`）、ARMv7（`armeabi-v7a`）、`x86` 和 `x86_64`。运行内存2GB以上。
- **存储**：以 v0.10.0 为例，ARM64、ARMv7 和通用 APK 分别约为 68 MB、59 MB 和 151 MB。安装和保存照片、录音还需要额外空间。
- **功能硬件**：拍照和扫码需要相机，录音需要麦克风，附近分享需要两台设备都支持 Wi-Fi Direct。

| 我的相册 | 照片详情（新手引导） |
| :---: | :---: |
| ![我的相册](docs/screenshots/album.png) | ![开启字幕的「新手引导」照片详情](docs/screenshots/photo-detail.png) |

## 离线转写模型

普通话转写使用 csukuangfj 发布的 `sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01`。该版本为中文 Zipformer Small CTC 的 INT8 ONNX 导出，模型发布卡标明采用 Apache License 2.0，原始 PyTorch 权重来自 Icefall。 [固定版本的模型与测试语音](https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/tree/763e4e5169ede1a08c65ee03b20ee6adb797ad0a) · [Icefall 原始权重](https://huggingface.co/csukuangfj/icefall-streaming-zipformer-small-ctc-zh-2025-04-01)

录完后，应用根据相邻的长度单位或尺寸判断是否识别到尺寸描述。出现同音的「长期时」时，应用用 RBT3 INT8 对两个候选进行上下文打分，分差足够时才改写。在「设置 → 语音转写」可选择「长70」或「长七十」的写法，默认使用阿拉伯数字，适用于新转写或重新转录。RBT3 权重约 39 MB，存放在本地 `:rbt3` 模块，与语音识别共用 ONNX Runtime。 [RBT3 本地模块](rbt3/README.md)

构建按固定修订及 SHA-256 校验下载的 Zipformer 文件。RBT3 模型与词表直接从仓库打包。APK 随附模型来源声明和 Apache License 2.0 全文，可在应用的「关于」页离线查看。运行库的许可证和第三方声明随本地模块打包。 [Zipformer 来源声明](app/src/main/assets/licenses/zipformer-small-ctc-zh-int8.txt) · [Apache License 2.0 全文](sherpa-onnx/src/main/assets/licenses/sherpa-onnx.txt) · [运行库许可](sherpa-onnx/README.md)

## 构建与验证

使用 JDK 17、Android SDK 36、NDK 27.2.12479018、CMake 3.22.1 和 Gradle Wrapper。设置 `ANDROID_HOME` 或在 Android Studio 中配置本机 SDK。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
.\gradlew.bat :app:connectedDebugAndroidTest
```

本地 `:sherpa-onnx` 模块提供 sherpa-onnx 2.0.3 的 Java/Kotlin API、JNI 和 ONNX Runtime，构建直接使用模块内的库。首次构建会下载离线转写模型。通用 APK 包含 arm64-v8a、armeabi-v7a、x86 与 x86_64。 [本地运行库](sherpa-onnx/)

本地 Release 签名从 `local.properties` 读取 `NATIVE_KEYSTORE_PATH`、`NATIVE_STORE_PASSWORD`、`NATIVE_KEY_ALIAS` 和 `NATIVE_KEY_PASSWORD`。配置后可用 `.\gradlew.bat :app:assembleRelease :app:bundleRelease` 构建签名 APK 和 AAB。

Release APK 的名称取自 `versionName`。例如版本 `0.1.0` 会在 `app/build/outputs/apk/release/` 生成 `photo-phonograph-v0.1.0-armv8.apk`（arm64-v8a）、`photo-phonograph-v0.1.0-armv7.apk`（armeabi-v7a）和 `photo-phonograph-v0.1.0-all.apk`（四种 ABI）。

GitHub Actions 检查所有打包的原生库、APK 和 AAB 的对齐，并在 Android 9（4 KB）及 Android 16（16 KB）模拟器运行图片解码和普通话转写测试。测试会读取模拟器的实际页大小。

## 留声照片格式

```text
[原始 JPEG / PNG 字节][归档数据][可变 TLV 描述区][固定 32 字节定位区]
```

v1 的归档为一段连续的 ZIP，采用 DEFLATE 编码，内部包含 `audio.m4a`、`transcript.json` 和 `manifest.json`。音频为单声道 AAC-LC。JSON 使用 UTF-8，字幕字段为 `text`，同时记录语言、叠加位置、音频时长和转写状态。清单可包含 `photoTakenAt` 和 `recordedAt`，分别表示拍摄时间与录音开始时间，单位为 Unix 毫秒。

v2 支持编号 1–4 的音轨。1 号音轨使用 `audio.m4a`，2–4 号使用 `audio-2.m4a` 等名称。字幕和清单的 `tracks` 对象用音轨编号作为键，记录各音轨的字幕和录音信息。字幕可带 `title` 和 `bounds`，其中位置和尺寸以查看区域的比例保存，`bounds.rotation` 以度为单位记录顺时针旋转角度，缺省为 0。单条 1 号音轨通常仍以 v1 导出，标题和位置作为字幕 JSON 的可选字段。

### 固定定位区

| 距文件末尾 | 长度 | 内容 |
|---:|---:|---|
| 32 字节 | 8 | 原图字节长度 |
| 24 字节 | 4 | TLV 描述区字节长度 |
| 20 字节 | 4 | 内容版本，v1 写入 1，v2 写入 2 |
| 16 字节 | 16 | 固定容器标记，ASCII `PHOTO-PHONOGRAPH` |

从文件开头起，按原图长度读取原始图片。描述区起始位置为文件长度减去 32 字节，再减去描述区长度。v1 的归档从原图结束处开始，到描述区开始处结束。ZIP 内部偏移相对于归档自身的起始位置。

以后新增内容版本时保留固定定位区的布局和容器标记。读取器遇到未知版本时按原图长度显示原图，跳过描述区和归档。图片解码器对图片结束标记后数据的容忍度由各查看器决定。 [PNG 规范](https://www.w3.org/TR/png-3/) · [JPEG T.81](https://www.itu.int/rec/T-REC-T.81-199209-I/en)

### TLV 描述区

每条记录由 1 字节类型、2 字节值长度和对应长度的值组成。定位区及 TLV 中的多字节整数均使用无符号大端序，记录长度仅计算值。v1 的三个必需字段各出现一次，顺序任意，未知可选字段按长度跳过。当前读取器接受的 v1 描述区上限为 64 KiB。

| 类型 | v1 值长度 | 内容 |
|---:|---:|---|
| `0x01` | 1 字节 | 归档类型，`0x01` 表示 ZIP |
| `0x02` | 1 字节 | 校验算法，`0x01` 表示 CRC-32 |
| `0x03` | 4 字节 | 整段 ZIP 原始字节的 CRC-32 值 |

v1 默认描述区为 15 字节。以后可分配新的归档或校验算法编号，校验值长度由 TLV 记录决定。新增必需字段或改变归档布局时应提高内容版本。

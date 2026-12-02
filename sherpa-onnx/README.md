# sherpa-onnx Android 运行库

本模块使用官方 `sherpa-onnx-2.0.3.aar` 的 Java/Kotlin API，以及 arm64-v8a、armeabi-v7a、x86、x86_64 的 JNI 和 ONNX Runtime 动态库。

- AAR 的 `classes.jar` 放在 `libs/sherpa-onnx-2.0.3.jar`。
- 各 ABI 的 `libsherpa-onnx-jni.so` 和 `libonnxruntime.so` 放在 `src/main/jniLibs/` 对应子目录。更新时从同一个发布包替换 JAR 和全部动态库。
- 原始 AAR 的 SHA-256 为 `4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50`。 [sherpa-onnx v2.0.3 发布包](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3)

模块中的 ONNX Runtime 动态库与 1.28.2 的 Android 发布包一致。 [ONNX Runtime Android 发布包](https://github.com/csukuangfj/onnxruntime-libs/releases/tag/v1.28.2)

上游许可证和第三方声明随模块打包。 [sherpa-onnx Apache-2.0](src/main/assets/licenses/sherpa-onnx.txt) · [ONNX Runtime MIT](src/main/assets/licenses/onnxruntime.txt) · [ONNX Runtime 第三方声明](src/main/assets/licenses/onnxruntime-third-party-notices.txt)

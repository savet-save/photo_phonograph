# RBT3 INT8 Android 模块

`:rbt3` 从仓库打包 RBT3 模型、词表和许可证声明，并用本地 ONNX Runtime 头文件编译 JNI 封装。它与 `:sherpa-onnx` 共用 ONNX Runtime 1.28.2。构建直接读取仓库中的文件。

模型由 HFL 发布，INT8 ONNX 导出由 geofqiu0 发布，均采用 Apache License 2.0。模型和词表按固定修订原样存放。模块发布物随附来源声明和许可证全文。 [原始模型](https://huggingface.co/hfl/rbt3) · [固定 ONNX 修订](https://huggingface.co/geofqiu0/rbt3-ONNX/tree/1759ee0b9969067d112ce1e265d2e8c8109800c7) · [来源声明](src/main/assets/licenses/rbt3-int8.txt) · [Apache 2.0 全文](src/main/assets/licenses/rbt3-apache-2.0.txt)

| 文件 | SHA-256 |
| --- | --- |
| `src/main/assets/rbt3/model.int8.onnx` | `b57bdfe6326cfffd11579dc5f35e09a898cb415988fb2ac0f2751a22e8e59e55` |
| `src/main/assets/rbt3/vocab.txt` | `45bbac6b341c319adc98a532532882e91a9cefc0329aa57bac9ae761c27b291c` |

JNI 编译使用 ONNX Runtime 1.28.0 的公开 API 头文件，运行时使用相同的 API 版本 28。模块随附头文件的微软 MIT 许可证和 Float16 转换代码的上游声明。 [上游头文件](https://github.com/microsoft/onnxruntime/tree/v1.28.0/include/onnxruntime/core/session) · [头文件许可证和声明](src/main/assets/licenses/rbt3-onnxruntime-headers.txt) · [运行库第三方声明](../sherpa-onnx/src/main/assets/licenses/onnxruntime-third-party-notices.txt)

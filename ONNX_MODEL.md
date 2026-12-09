# ONNX 本地语义召回

Android 端支持 ONNX Runtime embedding。模型文件没有提交到 GitHub：

- 模型：`Xenova/paraphrase-multilingual-MiniLM-L12-v2/onnx/model_quantized.onnx`
- tokenizer：同仓库的 `tokenizer.json`
- Runtime：`onnxruntime-android:1.19.2`

将模型放入 `app/src/main/assets/onnx/`，将 AAR 放入 `app/libs/` 后即可构建。公开仓库只保留代码和资源说明，避免提交大模型文件。缺少模型时会安全回退到本地中文字符 n-gram 向量召回。

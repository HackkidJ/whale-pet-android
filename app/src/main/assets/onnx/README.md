# Optional ONNX embedding model

The public repository intentionally does not include the 113 MB model, 16 MB tokenizer, or the 26 MB ONNX Runtime AAR.

For a local build, download:

- `Xenova/paraphrase-multilingual-MiniLM-L12-v2/onnx/model_quantized.onnx`
- `Xenova/paraphrase-multilingual-MiniLM-L12-v2/tokenizer.json`
- ONNX Runtime Android AAR `1.19.2`

Place the model files here and the AAR at `app/libs/onnxruntime-android.aar`. Without them, the app falls back to its deterministic Chinese character n-gram vector index. The DeepSeek API remains the text generation backend.

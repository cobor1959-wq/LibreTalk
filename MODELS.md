# LibreTalk Self-Hosted Offline AI Models

All offline AI models used by **LibreTalk** are self-hosted on this repository's GitHub Release so the app never breaks if any third-party repository goes offline:

- **Models Release:** https://github.com/cobor1959-wq/LibreTalk/releases/tag/models-v1
- **Download Base URL (configured in `Global.java`):** `https://github.com/cobor1959-wq/LibreTalk/releases/download/models-v1/`

## Included Model Groups (61 Assets)

1. **Speech Recognition — OpenAI Whisper (ONNX, ~290 MB)**
   - `Whisper_encoder.onnx` (88.2 MB)
   - `Whisper_decoder.onnx` (173.3 MB)
   - `Whisper_cache_initializer.onnx` (13.7 MB)
   - `Whisper_cache_initializer_batch.onnx` (13.7 MB)
   - `Whisper_detokenizer.onnx` (0.5 MB)
   - `Whisper_initializer.onnx` (0.1 MB)

2. **Translation — Meta NLLB-200 (ONNX, ~950 MB)**
   - `NLLB_encoder.onnx` (254.1 MB)
   - `NLLB_decoder.onnx` (170.8 MB)
   - `NLLB_embed_and_lm_head.onnx` (500.4 MB)
   - `NLLB_cache_initializer.onnx` (24.2 MB)

3. **Dictionaries & Optional Translation Engines**
   - `TranslationDictionaries.zip` (108.2 MB)
   - `HY-MT.zip` (1.84 GB)
   - `Madlad.zip` (1.41 GB)
   - `Tatoeba.zip` (596.4 MB)
   - 47 language-specific Mozilla Bergamot packs (`Mozilla_<lang>.zip`, including `es`, `fa`, `fr`, `de`, `ar`, `zh`, `ja`, `ko`, etc.)

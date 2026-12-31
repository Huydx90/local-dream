# Third-party audio model notices

Local Dream downloads these model bundles on demand. The model files are not
included in the application APK or source repository.

## Parakeet TDT 0.6B v3

- Model: `parakeet_tdt_0.6b_v3_5s_i8_stateful.litertlm`
- Original model publisher: NVIDIA
- LiteRT-LM package: [litert-community/parakeet-tdt-0.6b-v3](https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3)
- License: Creative Commons Attribution 4.0 International (CC BY 4.0)
- Attribution: NVIDIA, Parakeet TDT 0.6B v3.

## Kokoro-82M

- Model: `kokoro_int8_gpu_fp16.litertlm`
- LiteRT-LM package: [litert-community/Kokoro-82M](https://huggingface.co/litert-community/Kokoro-82M)
- License: Apache License 2.0
- Model family: Kokoro-82M.

## Runtime

The Android app integrates the models through Google's MediaPipe Tasks Audio
artifact (`com.google.mediapipe:tasks-audio`). MediaPipe Tasks Audio is a
separate runtime from Local Dream's native QNN/MNN image-generation backend.

Users who redistribute the application or model bundles should review the
upstream model cards and license terms, and preserve required notices.

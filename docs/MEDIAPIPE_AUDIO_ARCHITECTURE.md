# MediaPipe Audio Integration — Source Audit & Architecture

Status: audit complete; implementation not yet merged.
Target branch: `feature/mediapipe-audio-engines`
Base at branch creation: `master` @ `9e053bd807e1aab432aa1e0145c7fd7c063a2cbd`

## 1. Accepted scope

- Keep the existing native Image Engine (QNN/MNN/stable-diffusion.cpp) intact.
- Add Parakeet TDT 0.6B v3 for speech-to-text using Google MediaPipe Tasks Audio / LiteRT-LM.
- Add Kokoro for text-to-speech using Google MediaPipe Tasks Audio / LiteRT-LM.
- Keep a separate runtime, model session, executor and lifecycle for each engine.
- Do not promise Qualcomm NPU execution. Google’s published MediaPipe Audio task path documents CPU/GPU delegates; device-specific acceleration must be measured on the target phone.
- No model binaries are committed to Git.

## 2. Source audit (master)

### Existing host architecture

- `RemoteHostService` owns the Host Mode foreground service and starts `RemoteHostServer` on `RemoteProtocol.CONTROL_PORT` (8808).
- The control server is intentionally a small blocking HTTP/1.1 JSON server. It uses one worker to preserve ordering for model selection and stop requests; request bodies are capped at 64 KiB.
- The native image backend is managed by `BackendService` and listens on port 8081. Generation and upscale traffic stay on that native backend.
- Therefore the existing control server must not be reused for WAV uploads, long-running inference, or SSE/chunked audio responses.

### Existing model storage/download architecture

- `ModelStorage` currently manages `models/` and `embeddings/` and coordinates safe storage moves between internal app storage and `Download/LocalDream`.
- `ModelDownloadService` is specialized for SD/upscaler packages. Its cleanup and marker conventions are not an audio model lifecycle.
- Audio models must live in a distinct `audio_models/` directory. The storage migration code must include this directory so moving storage never strands audio models.
- Add audio-specific download/install state and integrity checks. Never recursively delete the image `models/` directory when refreshing or cancelling an audio download.

### Build, permissions and tests

- The version catalog currently has no `com.google.mediapipe:tasks-audio` dependency.
- The Android app targets SDK 37 and has a local-network permission flow for Host Mode.
- The project has JVM unit tests, including model storage and Remote Host CORS tests. Add JVM tests for storage/path safety, download validation, protocol parsing and lifecycle state; add device tests for actual MediaPipe inference.
- For remote browser microphone capture, the browser/controller supplies audio bytes to the host. The host does not need to record from its own microphone for that API path. If an in-app recorder is added later, request RECORD_AUDIO at runtime separately.

## 3. Proposed architecture

| Concern | Decision |
| --- | --- |
| Image generation | Unchanged native engine, port 8081 |
| Host control/status | Existing JSON control API, port 8808 |
| Audio HTTP API | Dedicated listener, proposed port 8082 |
| Audio model directory | `<ModelStorage.root>/audio_models/<model-id>/` |
| ASR runtime | Dedicated Parakeet MediaPipe AudioTranscriber instance and executor |
| TTS runtime | Dedicated Kokoro MediaPipe TextToSpeech instance and executor |
| Model management | Audio-specific download/verify/load/unload state; no SD downloader reuse |
| Model concurrency | Explicit per-engine load/unload; do not assume simultaneous image + ASR + TTS residency is safe |

The 8082 listener must use its own worker/executor and support binary request bodies plus streaming responses. It must not route long-running work through the single-worker 8808 control server.

### Proposed API surface

- `GET /health` — audio server health and protocol version.
- `GET /models` — ASR/TTS model install and runtime state.
- `POST /models/{id}/download` — start an audio model download.
- `POST /models/{id}/load` and `POST /models/{id}/unload` — explicit per-engine lifecycle.
- `POST /asr/transcribe` — accept a supported audio payload and return transcript/segments.
- `POST /asr/stream` — stream interim/final transcription events.
- `POST /tts/synthesize` — synthesize text and return audio.
- `POST /tts/stream` — stream generated PCM/audio chunks.

Exact wire formats, size limits, cancellation and error codes must be specified and tested before the API is considered stable. Prefer WAV/PCM first; do not claim arbitrary codec support without a decoder.

### Audio tensor and output expectations

- Parakeet input pipeline: mono Float32 PCM, target 16 kHz; implement explicit validation/resampling and bounded buffering. Support both complete clips and streaming chunks, including final flush.
- Kokoro output: mono Float32 PCM at 24 kHz; expose voice selection and stream chunks without buffering the entire output in memory.
- Keep sample-rate/channel metadata explicit in every response.
- Do not silently convert model/runtime errors into empty transcripts or silent audio.

## 4. Model and device constraints

- Parakeet TDT 0.6B v3 is a `.litertlm` model bundle; published model size is approximately 615 MB (quantization/package variant can change this).
- Kokoro is also a `.litertlm` bundle; the documented bundle is approximately 295 MB. Actual download sizes must be read from the selected official artifact rather than hard-coded.
- These models require roughly 0.9 GB combined on disk before temporary download space and runtime memory. Show required/free storage before download where possible.
- Keep model filenames and directory structure exactly as required by the MediaPipe task/model loader. Do not rename a bundle merely to fit a generic extension.
- The S25 Ultra is the first target device, but successful compilation is not proof of device inference. Verify model load, first inference, streaming, repeated load/unload, thermal behavior and memory pressure on-device.
- Do not load image + Parakeet + Kokoro simultaneously by default. Start with explicit per-engine lifecycle and a conservative policy; measure before enabling concurrent residency.

## 5. Security and networking

- Existing Host Mode APIs are unauthenticated and intended for a trusted local network. The audio API must not be exposed to the public Internet.
- Apply request body limits, read/idle timeouts, connection limits and cancellation. Do not accept unbounded audio streams.
- Preserve CORS and Android private-network preflight behavior for browser clients, but do not treat CORS as authentication.
- Consider an optional LAN access token before exposing model-management operations over the network. Never add destructive remote file operations.

## 6. PR sequence

1. **Audit/architecture (this PR):** document existing boundaries and agreed design; no runtime behavior changes.
2. **Audio model storage and downloader:** isolated `audio_models/`, safe storage migration, checksum/size validation, resumable download, tests.
3. **Parakeet ASR:** dependency/version pin, dedicated runtime wrapper, clip transcription and streaming, tests/device validation.
4. **Kokoro TTS:** dedicated runtime wrapper, voice selection, PCM playback/output and streaming, tests/device validation.
5. **Audio Host API:** dedicated port 8082 listener, bounded binary input, SSE/chunked output, lifecycle/status integration; keep 8808 and 8081 unchanged.
6. **HTML test client and docs:** microphone/WAV upload, interim/final ASR, TTS playback, model status and troubleshooting.

Each implementation PR must include changed-file scope, tests run, device-only checks still pending, and a clear statement that the image engine was not modified unless a change is strictly necessary and separately justified.

## 7. Acceptance criteria

- Existing image generation, model selection, upscale and Host Mode control routes continue to work.
- Audio model download/cancel/retry cannot delete or corrupt image models or embeddings.
- Parakeet clip and streaming transcription produce distinguishable interim/final states and flush correctly.
- Kokoro returns playable 24 kHz mono audio, supports documented voices and streams bounded chunks.
- Each runtime can load, unload, recover from failure and be used repeatedly without leaking threads/sockets.
- Audio API traffic cannot block the 8808 control worker or native 8081 image server.
- Unit tests, lint and Android build pass; S25 Ultra inference is verified separately before claiming hardware support.

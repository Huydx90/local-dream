# Local Dream Audio Model & HTTP API Specification

- **Version:** 2.1
- **Date:** 31/12/2026
- **Repository:** `Huydx90/local-dream`
- **Base implementation:** `7973bda95e273c8f092485b92439a50e7398706c`
- **Status:** Implementation specification; not a claim that every endpoint below is already implemented or device-verified.

## 1. Mục tiêu và quyết định kiến trúc

Local Dream cung cấp ASR (speech-to-text) và TTS (text-to-speech) chạy trực tiếp trên thiết bị Android, đồng thời mở HTTP API để ứng dụng khác trong cùng mạng hoặc trên cùng thiết bị có thể gọi.

### Quyết định đã chốt

1. Giữ nguyên toàn bộ image-generation pipeline, model và API hiện tại. Không thay đổi CPU/NPU/DiT.
2. Giữ hệ thống quản lý model audio hiện có của Local Dream: danh mục, tải xuống, hủy/retry, load, unload, delete, trạng thái và lưu trữ.
3. Giữ tab **Audio Model** ở cấp cao nhất, ngang hàng CPU Model, NPU Model và DiT Model. Bên trong có hai tab phụ **ASR** và **TTS**. Không đặt giao diện quản lý model trong Host Mode.
4. Dùng một Ktor CIO HTTP server cho audio, port mặc định **8082**. Không tạo server hoặc engine inference thứ hai cho API OpenAI-compatible.
5. Cung cấp hai lớp API cùng dùng chung một `AudioRuntimeRegistry`:
   - **Native Local Dream API:** quản lý model và các endpoint ASR/TTS gốc, bao gồm stream.
   - **OpenAI-compatible subset:** các route phổ biến để ứng dụng đã dùng OpenAI Audio API có thể chuyển base URL và điều chỉnh model ID/field nếu cần.
6. Chỉ tái sử dụng các lớp HTTP/audio độc lập từ edge-galery-api khi đã kiểm tra dependency và tương thích. Không port nguyên `LocalApiServer`, ViewModel, Hilt, DownloadRepository, DownloadWorker hoặc model-management UI của ứng dụng kia.
7. Giữ model runtime hiện có. Không thay engine sang MediaPipe chỉ để đạt tương thích API.

**Lưu ý về mức độ tương thích:** đây là một tập con có chủ đích của OpenAI Audio API, không phải bản triển khai đầy đủ OpenAI API. Chỉ công bố các field và response format thực sự được hỗ trợ.

## 2. Phạm vi

### Trong phạm vi

- Parakeet ASR runtime.
- Kokoro TTS runtime.
- Audio model storage và lifecycle.
- Audio Model UI (ASR/TTS).
- Ktor CIO HTTP server port 8082.
- Native REST/SSE endpoints.
- OpenAI-compatible transcription và speech endpoints.
- CORS/preflight cho web client trên LAN.
- Unit/integration tests và hướng dẫn gọi API.

### Ngoài phạm vi

- Thay đổi image-generation pipeline hoặc các API hiện tại ở port 8081/8808.
- Port hệ thống quản lý model của edge-galery-api.
- Bắt buộc MediaPipe hoặc thay thế Parakeet/Kokoro runtime đang dùng.
- Cloud inference, tài khoản người dùng, billing hoặc public Internet hosting.
- Cam kết hỗ trợ mọi codec, mọi field hay mọi response format của OpenAI.

## 3. Kiến trúc tổng thể

```text
Android UI
  └── Audio Model
       ├── ASR model controls
       └── TTS model controls

Host Mode lifecycle
  └── Ktor CIO Audio HTTP Server :8082
       ├── Native Local Dream routes
       │    ├── /health
       │    ├── /models/*
       │    ├── /asr/*
       │    └── /tts/*
       └── OpenAI-compatible routes
            ├── /v1/models
            ├── /v1/audio/transcriptions
            └── /v1/audio/speech
                    │
                    ▼
             Shared route adapters
                    │
                    ▼
             AudioRuntimeRegistry
                ├── ASR runtime (Parakeet)
                └── TTS runtime (Kokoro)
```

Hai API family không được tự tạo model instance riêng. Route adapter chỉ xác thực/chuẩn hóa request và chuyển sang runtime dùng chung.

### Các thành phần

- `AudioModelStorage`: tải, kiểm tra checksum, lưu và xóa file model audio.
- `AudioRuntimeRegistry`: registry, trạng thái, load/unload, admission/queue và gọi inference.
- `ParakeetRuntime`: ASR inference.
- `KokoroRuntime`: TTS inference.
- `PcmAudioCodec`: PCM decode/encode và WAV container.
- `AudioHostApiHandler`: native API handler.
- `KtorAudioHostServer`: lifecycle và HTTP routing.
- **OpenAI route adapter (mới):** chuyển OpenAI request/response sang native handler/runtime; không chứa engine inference.

Tên class có thể điều chỉnh theo cấu trúc code hiện tại, nhưng ranh giới trách nhiệm phải được giữ.

## 4. Model management

### ASR

- Model mặc định trong catalog: Parakeet TDT 0.6B.
- Model chỉ được inference sau khi tải hoàn tất và load thành công.
- Hiển thị rõ trạng thái: Not downloaded, Downloading, Downloaded, Loading, Loaded, Unloading, Error.
- Download không tự động Load, trừ khi người dùng chọn rõ hành động **Download & load**.
- Hỗ trợ cancel/retry và hiển thị tiến trình.

### TTS

- Model mặc định trong catalog: Kokoro 82M.
- Quy tắc lifecycle giống ASR.
- Hiển thị default voice và danh sách voice runtime hỗ trợ.

### Quy tắc chung

- Không xóa model đang loaded; phải unload trước.
- Download phải xác minh size/checksum theo catalog.
- Không báo Downloaded nếu file thiếu hoặc sai checksum.
- Model storage tách biệt với image model storage, nhưng vẫn tuân theo vị trí models directory mà ứng dụng đang cấu hình.
- Xóa model không được ảnh hưởng tới model ảnh.

## 5. Native Local Dream API

Base URL mặc định: `http://<device-ip>:8082`.

### 5.1 Health

`GET /health`

Response:

```json
{
  "status": "ok",
  "service": "local-dream-audio",
  "version": "1.0"
}
```

### 5.2 Model list và trạng thái

`GET /models`

Trả về thông tin chi tiết phục vụ UI/client quản lý model: id, type, downloaded, loaded, state, downloaded_bytes, total_bytes; TTS có thể kèm default_voice và voices.

### 5.3 Model lifecycle

- `POST /models/{id}/download`
- `POST /models/{id}/load`
- `POST /models/{id}/unload`
- `DELETE /models/{id}`

Các thao tác phải trả lỗi có cấu trúc khi model ID không hợp lệ, thiếu dung lượng, model đang bận hoặc lifecycle transition không hợp lệ.

### 5.4 Native ASR

- `POST /asr/transcribe`
- `POST /asr/stream`

Native request body là raw PCM float32 little-endian, mono, sample rate đúng theo runtime (mặc định 16 kHz). Header bắt buộc:

- `X-Audio-Format: pcm_f32le`
- `X-Sample-Rate: 16000`
- `X-Channels: 1`

Không được diễn giải WAV/MP3 bytes như raw PCM. Client gửi WAV phải dùng OpenAI-compatible route hoặc chuyển đổi PCM đúng định dạng trước khi gọi native route.

Response transcribe trả text, language và duration. Stream trả partial transcript qua SSE.

### 5.5 Native TTS

- `POST /tts/synthesize`
- `POST /tts/stream`

JSON body:

```json
{
  "text": "Hello from Local Dream.",
  "voice": "default",
  "speed": 1.0
}
```

- `text`: bắt buộc, chuỗi có nội dung có thể đọc, tối đa 4096 ký tự.
- `voice`: tùy chọn; mặc định dùng default voice runtime.
- `speed`: tùy chọn, từ 0.5 đến 2.0.

Synthesize trả WAV PCM16 mono, sample rate mặc định 24 kHz. Stream trả PCM chunks và metadata qua native streaming response. Sample rate thực tế phải lấy từ runtime, không hardcode ở client.

## 6. OpenAI-compatible API subset

Base URL: `http://<device-ip>:8082/v1`.

### 6.1 List models

`GET /v1/models`

Trả response theo shape OpenAI list models, chỉ liệt kê model audio có thể được gọi qua API. Ví dụ minh họa (ID phải khớp catalog thực tế):

```json
{
  "object": "list",
  "data": [
    {
      "id": "parakeet-tdt-0.6b",
      "object": "model",
      "owned_by": "local-dream"
    },
    {
      "id": "kokoro-82m",
      "object": "model",
      "owned_by": "local-dream"
    }
  ]
}
```

Chỉ trả model được hỗ trợ trong catalog. Nếu model chưa loaded, endpoint inference phải trả lỗi rõ ràng; không tự load model ngầm.

### 6.2 Audio transcription

`POST /v1/audio/transcriptions`

Content-Type: `multipart/form-data`.

Fields:

| Field | Required | Initial support |
|---|---:|---|
| `file` | Yes | Audio upload; WAV PCM16/PCM float supported once decoder is implemented and tested |
| `model` | Yes | Local Dream Parakeet model ID |
| `language` | No | Optional language hint; only accept values runtime actually supports |
| `prompt` | No | Optional prompt only if Parakeet/runtime path supports it; otherwise return a clear unsupported-field error or document as ignored |
| `response_format` | No | `json` and `text` in initial subset |
| `temperature` | No | Accept only if it has meaningful runtime mapping; otherwise reject/document unsupported |

**Audio container requirement:** multipart `file` is not raw PCM by default. The adapter must inspect/decode supported WAV input into the runtime's PCM format. Do not silently reinterpret compressed MP3/M4A/OGG or arbitrary bytes as PCM. If a codec is not implemented, return HTTP 415 with a structured error and list supported formats in API docs. Do not advertise MP3 support until an actual decoder is integrated and tested on-device.

Example cURL:

```bash
curl -X POST "http://192.168.1.191:8082/v1/audio/transcriptions" \
  -F "file=@speech.wav" \
  -F "model=parakeet-tdt-0.6b" \
  -F "response_format=json"
```

JSON response:

```json
{
  "text": "Hello, this is a transcription."
}
```

Text response format returns plain text with `text/plain`. Do not claim support for `verbose_json`, `srt`, `vtt` or `detailed_json` unless those serializers are implemented and tested.

### 6.3 Text-to-speech

`POST /v1/audio/speech`

Content-Type: `application/json`.

Fields:

| Field | Required | Mapping |
|---|---:|---|
| `model` | Yes | Local Dream Kokoro model ID |
| `input` | Yes | Mapped to native speech text |
| `voice` | Yes | A supported Kokoro voice ID; `default` may be accepted as Local Dream extension |
| `response_format` | No | Initial supported value: `wav`; reject unsupported values |
| `speed` | No | 0.5–2.0, mapped to native speed |

Example:

```bash
curl -X POST "http://192.168.1.191:8082/v1/audio/speech" \
  -H "Content-Type: application/json" \
  -d '{"model":"kokoro-82m","input":"Hello from Local Dream.","voice":"af_heart","response_format":"wav","speed":1.0}' \
  --output speech.wav
```

Response is binary WAV with `Content-Type: audio/wav`. Do not claim MP3/Opus/AAC output until encoder support is implemented and verified.

### 6.4 Model ID mapping

- The model ID must be stable and documented.
- `/v1/models` and inference routes must use the same IDs.
- Unknown or wrong-type model IDs return a structured 404/400 error.
- The requested model must match the route: ASR model for transcriptions, TTS model for speech.
- If the app supports only one model of each type initially, expose those exact IDs; do not pretend multiple variants are available.

## 7. Errors and HTTP status

Use a consistent JSON error shape for JSON endpoints:

```json
{
  "error": {
    "message": "The ASR model is not loaded.",
    "type": "invalid_request_error",
    "code": "MODEL_NOT_LOADED"
  }
}
```

Minimum mapping:

| HTTP | Code | Meaning |
|---:|---|---|
| 400 | INVALID_REQUEST | Missing/invalid fields or malformed request |
| 404 | MODEL_NOT_FOUND | Unknown model ID or route |
| 409 | MODEL_NOT_LOADED | Required model is not loaded |
| 409 | MODEL_BUSY | Runtime admission limit reached; include Retry-After |
| 413 | PAYLOAD_TOO_LARGE | Request exceeds configured body limit |
| 415 | UNSUPPORTED_AUDIO_FORMAT | Uploaded audio container/codec is unsupported |
| 500 | INFERENCE_ERROR | Runtime inference failed |
| 503 | MODEL_UNAVAILABLE | Model files/runtime unavailable |

Do not expose stack traces, local file paths, model secrets or raw native exceptions to HTTP clients.

## 8. Queueing, concurrency and cancellation

- ASR and TTS use separate admission/queue controls so an ASR request does not block TTS admission and vice versa.
- Current implementation has a `MAX_PENDING`/admission limit. Before documenting it as “four concurrent inferences”, inspect its exact semantics: number of active jobs, queued jobs, or total admitted jobs.
- A maximum of four admitted requests must not be interpreted as four simultaneous native model inferences. Actual inference concurrency must respect runtime thread-safety and device RAM.
- Preserve cancellation: when the client disconnects/cancels, stop work where the engine permits and release the admission slot.
- Avoid unbounded buffering. TTS streaming must apply a bounded strategy or justify the maximum in-memory audio size from request limits.
- ASR and TTS may run independently only if the actual device memory and native runtimes support it. Validate on physical devices.

## 9. CORS and network security

- Support browser preflight for required methods/headers.
- For private-network browser access, handle the browser's Private Network Access preflight header only as required for local testing.
- Do not use wildcard credentialed CORS. Do not add credentials unless a future authentication design exists.
- The server currently has no authentication and no TLS. It is for a trusted local network only.
- Never expose port 8082 directly to the public Internet or configure router port forwarding.
- CORS is not authentication and does not protect non-browser clients.
- UI must clearly show the active API address and that the endpoint is unauthenticated.

## 10. Runtime and Android compatibility

- Keep the Ktor version already declared in the target branch. The inspected WIP commit `7973bda` declares Ktor **3.4.3** in `gradle/libs.versions.toml`; do not change it just to match another project.
- The inspected WIP commit declares `minSdk = 28` (Android 9). Keep this compatibility unless a verified runtime dependency forces a change and the user approves it.
- edge-galery-api's Android 12 requirement must not be copied automatically; determine whether any reused source/API requires it.
- Do not port Hilt-dependent model management code.
- Verify JNI/native library packaging, ABI coverage and ProGuard/R8 keep rules for sherpa-onnx on actual release builds.
- Linux model tests are not a substitute for Android device tests.

## 11. Resource limits

Initial limits from the existing native API should be retained unless test evidence requires changes:

- Audio request body: 12 MiB maximum.
- JSON request body: 64 KiB maximum.
- TTS text: 4096 characters maximum.

Multipart overhead must be included in the transcription request size limit. Reject oversized requests while streaming the body, not only after fully buffering it.

Use IO dispatcher for network/file operations and runtime dispatchers for inference. PCM conversion should not run on the Android main thread. Avoid allocating multiple full-size copies of uploaded audio unnecessarily.

## 12. Testing requirements

### Unit tests

- PCM float32 decode and PCM16 encode.
- WAV header, sample rate, channel count and payload validation.
- WAV parser rejects truncated, malformed and unsupported encodings.
- Model ID mapping and wrong model type.
- OpenAI request validation and response serializers.
- Native speech field validation, speed and voice validation.
- Error mapping and payload size checks.

### HTTP integration tests

- `GET /health`, `GET /models`, `GET /v1/models`.
- Native model lifecycle routes.
- Native ASR/TTS success and model-not-loaded errors.
- OpenAI multipart transcription with valid WAV and invalid/unsupported formats.
- OpenAI speech WAV response and unsupported response_format errors.
- CORS OPTIONS/preflight and readable error responses.
- ASR/TTS separate admission behavior.
- Queue-full response and Retry-After.
- Client disconnect cancellation.
- Oversized content-length and chunked bodies.
- Server start/stop/restart and port conflict.

### Device tests

Run on at least:
- Samsung S25 Ultra (primary target).
- Android 9 device/emulator if still within supported device matrix.

Verify:
- Download, cancel, retry, load, unload and delete for each model.
- ASR and TTS sequentially and concurrently.
- Memory pressure, thermal behavior and app background/foreground lifecycle.
- API from Chrome on the same phone using loopback where supported.
- API from a second device on the same trusted Wi-Fi.
- Real WAV upload and playback of returned WAV.
- Server stop/restart when Host Mode is toggled.

### Build and static checks

Run and report actual results for:
- Relevant unit/integration tests.
- Compose UI tests.
- ktlint and detekt.
- Debug APK build.
- Release APK build (without exposing signing secrets).
- Device smoke tests.

Do not mark a check as passed if it was not run. Existing WIP notes reported that UI tests, ktlint/detekt, release build and phone testing were not completed; re-run them before declaring this feature ready.

## 13. PR plan

1. **PR A — Audio runtime/storage and model UI:** retain and complete existing implementation; no OpenAI routes.
2. **PR B — Native HTTP API:** Ktor lifecycle, native routes, limits, CORS, error mapping and integration tests.
3. **PR C — OpenAI-compatible adapters:** `/v1/models`, `/v1/audio/transcriptions`, `/v1/audio/speech`; shared runtime only; multipart WAV decoding and supported response formats explicitly tested.
4. **PR D — Documentation and device verification:** API examples, HTML test client, Android device test report, build/static checks.

Keep each PR scoped. Do not mix signing-key remediation with audio API changes.

## 14. Security follow-up — signing material

A separate repository review reported that signing material may have been committed in Git history (including `keystore.properties` and a JKS file). Treat this as a security incident requiring a separate remediation PR/operation:

1. Confirm exactly which signing files and secrets were exposed.
2. Remove signing files from tracked source and add ignore rules.
3. Rotate/revoke exposed credentials where applicable and secure the replacement key outside the repository.
4. Understand Android signing continuity: replacing the app signing key can prevent in-place updates for existing installs unless Play App Signing or a supported key-upgrade path applies.
5. Do not publish the new key or passwords in source, docs, CI logs or chat.

This specification does not authorize deleting production signing material or rotating the key. Obtain explicit approval and plan app-update impact before destructive changes.

## 15. Acceptance criteria

- Audio Model remains a top-level tab with ASR/TTS subtabs, outside Host Mode.
- Existing image generation behavior and APIs remain unchanged.
- Model management stays in Local Dream and is not duplicated from edge-galery-api.
- Native and OpenAI-compatible routes share the same ASR/TTS runtime instances.
- `/v1/models` exposes only real supported audio model IDs.
- Valid WAV transcription and WAV speech generation work through OpenAI-compatible routes.
- Unsupported codecs/response formats fail clearly rather than returning misleading output.
- Limits, errors, cancellation, CORS and admission control are covered by tests.
- Physical-device testing is completed and documented.
- Build/static-check status is reported honestly.
- No signing secrets are added to this PR.

---

**Kết luận:** Local Dream giữ nguyên pipeline tạo ảnh và hệ thống quản lý model audio riêng. Ktor server port 8082 cung cấp Native API và một tập con OpenAI-compatible API trên cùng runtime Parakeet/Kokoro. Đây là phương án ít trùng lặp, dễ tích hợp client và vẫn giữ quyền kiểm soát model lifecycle trong Local Dream.

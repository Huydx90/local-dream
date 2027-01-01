# Audio API (cổng 8082)

Nhận dạng giọng nói (ASR, Parakeet TDT 0.6B v2) và đọc văn bản (TTS, Kokoro 82M), chạy ngay trên điện thoại. **Cả hai chỉ hỗ trợ tiếng Anh.**

> API không có mật khẩu và không mã hóa. Chỉ dùng trong mạng tin cậy, không mở cổng ra Internet.

## 1. Chuẩn bị

1. Mở tab **Audio Model**, tải và nạp Parakeet (khoảng 661 MB) và Kokoro (khoảng 360 MB).
2. Bật **Device link** (Host Mode) ở cuối màn hình chính. Server âm thanh chạy cùng Host Mode ở cổng 8082.
3. Kiểm tra: `curl http://<IP>:8082/health`

| Cổng | Dùng cho |
|---|---|
| 8808 | Điều khiển (xem [API.md](API.md)) |
| 8081 | Tạo ảnh (xem [API.md](API.md)) |
| 8082 | Âm thanh |

Server có hai nhóm API. Cả hai dùng chung engine và hàng đợi, nên chọn nhóm nào cũng được.

## 2. API tương thích OpenAI

Địa chỉ gốc: `http://<IP>:8082/v1`. API key điền gì cũng được, server không kiểm tra.

```python
from openai import OpenAI

client = OpenAI(base_url="http://192.168.1.20:8082/v1", api_key="local")

speech = client.audio.speech.create(
    model="kokoro", voice="af_heart", input="Hello there.", response_format="wav")
open("hello.wav", "wb").write(speech.content)

print(client.audio.transcriptions.create(model="parakeet", file=open("hello.wav", "rb")).text)
```

### `GET /v1/models`
Các model đã tải về máy, gồm cả model chưa nạp:
`{"object":"list","data":[{"id":"parakeet","object":"model","created":0,"owned_by":"local","type":"asr"}, ...]}`

### `POST /v1/audio/transcriptions`
Gửi `multipart/form-data`:

| Trường | Ghi chú |
|---|---|
| `file` | Bắt buộc. WAV PCM 16-bit, mono hoặc stereo, 8–48 kHz, tối đa 12 MiB |
| `model` | `parakeet` (hoặc `Parakeet TDT 0.6B ASR` như Edge Gallery). Có thể bỏ trống |
| `language` | Chỉ nhận `en` |
| `response_format` | `json` (mặc định), `verbose_json`, `text` |

Các trường khác (`temperature`, `prompt`...) được bỏ qua. `verbose_json` có mốc thời gian theo đoạn (tối đa 20 giây), không theo từng từ.

**Không nhận MP3, M4A, WebM.** Chuyển trước: `ffmpeg -i in.mp3 -ar 16000 -ac 1 -c:a pcm_s16le out.wav`

### `POST /v1/audio/speech`

| Trường | Ghi chú |
|---|---|
| `input` | Bắt buộc, tối đa 4096 ký tự |
| `model` | `kokoro` (hoặc `Kokoro 82M (TTS)`). Có thể bỏ trống |
| `voice` | Một trong 28 giọng của Kokoro, xem `GET /models`. Bỏ trống là giọng mặc định. Tên giọng của OpenAI như `alloy` bị từ chối |
| `response_format` | `wav` (mặc định) hoặc `pcm` (16-bit LE, mono, 24 kHz, gửi dần khi đang đọc) |
| `speed` | 0.25–4.0 |

**Khác OpenAI:** mặc định là `wav`, không phải `mp3`. Nếu yêu cầu `mp3`, `opus`, `aac` hay `flac`, server trả lỗi 400.

### Lỗi
`{"error":{"message":"...","type":"...","param":"...","code":"..."}}`

| HTTP | `code` |
|---|---|
| 400 | `invalid_request`, `invalid_audio`, `invalid_input`, `input_too_long`, `voice_not_found`, `invalid_speed`, `invalid_language`, `unsupported_language`, `unsupported_response_format` |
| 404 | `model_not_found` |
| 413 | `file_too_large` |
| 500 | `transcription_error`, `speech_error` |
| 503 | `asr_`/`tts_` + `busy`, `model_not_loaded`, `model_not_downloaded`, `unavailable` |

## 3. API riêng của Local Dream

| Endpoint | Chức năng |
|---|---|
| `GET /health` | Kiểm tra server |
| `GET /models` | Trạng thái chi tiết: đã tải, đang nạp, tiến độ, danh sách giọng |
| `POST /models/{id}/download` | Bắt đầu tải, trả về ngay (202). Theo dõi bằng `GET /models` |
| `POST /models/{id}/load` | Nạp vào RAM |
| `POST /models/{id}/unload` | Giải phóng RAM |
| `POST /asr/transcribe` | Âm thanh thành chữ |
| `POST /asr/stream` | Như trên, trả dần qua SSE: `partial`, rồi `final` |
| `POST /tts/synthesize` | Chữ thành WAV |
| `POST /tts/stream` | Chữ thành PCM 16-bit, gửi dần |

`{id}` là `parakeet` hoặc `kokoro`.

**ASR:** thân yêu cầu là PCM float32 little-endian, kèm header `X-Audio-Format: pcm_f32le`, `X-Sample-Rate: 16000`, `X-Channels: 1`. Tối đa 12 MiB (khoảng 3 phút 16 giây).

```bash
ffmpeg -i in.mp3 -ar 16000 -ac 1 -f f32le in.pcm
curl http://<IP>:8082/asr/transcribe --data-binary @in.pcm \
  -H 'X-Audio-Format: pcm_f32le' -H 'X-Sample-Rate: 16000' -H 'X-Channels: 1'
```

**TTS:** JSON tối đa 64 KiB: `{"text":"Hello","voice":"af_heart","speed":1.0}`

```bash
curl http://<IP>:8082/tts/synthesize -d '{"text":"Hello there."}' -o out.wav
```

**Lỗi:** `{"error":"MODEL_NOT_LOADED","message":"..."}`

| HTTP | `error` |
|---|---|
| 400 | `INVALID_REQUEST` |
| 404 | `MODEL_NOT_FOUND` |
| 409 | `MODEL_NOT_DOWNLOADED`, `MODEL_NOT_LOADED`, `MODEL_BUSY` |
| 413 | `PAYLOAD_TOO_LARGE` |
| 500 | `INFERENCE_ERROR` |
| 503 | `SERVICE_UNAVAILABLE` |

## 4. Chạy song song

- ASR và TTS có engine và hàng đợi riêng, nên chạy cùng lúc được.
- **Mỗi engine chỉ xử lý một yêu cầu tại một thời điểm.** Con số 4 là tổng số yêu cầu đang chạy và đang chờ của mỗi engine, không phải 4 yêu cầu chạy cùng lúc.
- Yêu cầu thứ 5 bị từ chối ngay (`MODEL_BUSY` hoặc `*_busy`) kèm header `Retry-After`.
- Client ngắt kết nối thì yêu cầu của nó bị hủy.

## 5. NPU trên Galaxy S25 Ultra (Snapdragon 8 Elite, SM8750)

- Trên chip này app ưu tiên tải và dùng bản **Parakeet v2 cho NPU** (tải 427 MB, chiếm 602 MB sau khi giải nén). Máy khác dùng bản CPU như trước. API không đổi: tên model vẫn là `parakeet`.
- Đã có bản CPU thì app vẫn dùng được ngay; tab Audio Model có thêm nút tải bản NPU. `POST /models/parakeet/download` không tự tải thêm bản NPU trong trường hợp này.
- NPU không khởi động được thì app dùng bản CPU nếu đã tải, chưa tải thì báo để tải. Nếu driver làm app dừng đột ngột 2 lần khi nạp, app ngừng thử NPU cho tới lần cập nhật sau.
- Chỉ phần nặng nhất (encoder) chạy NPU; hai phần nhỏ chạy theo từng chữ (decoder, joiner) chạy CPU, để không phải chờ NPU nhiều lần khi đang tạo ảnh. Hai việc chạy cùng lúc vẫn có thể làm nhau chậm lại đôi chút.
- Kokoro chạy CPU: chưa có bản Kokoro cho NPU Snapdragon. App dùng bản fp32 vì bản int8 chậm hơn khoảng 3 lần.
- Xóa model sẽ xóa cả hai bản.

Muốn APK có phần NPU, chạy `tools/sherpa-onnx-qnn/build.sh` trước khi build app. Bỏ qua bước này thì app chỉ có bản CPU.

## 6. Trang thử và kiểm thử

Mở `http://<IP>:8808/` bằng trình duyệt trên máy cùng mạng (hoặc file [api_test.html](api_test.html)). Tab **Âm thanh** thử từng chức năng của cả hai nhóm API; tab **Kiểm tra tất cả** chạy lần lượt mọi API và đo tốc độ, kể cả khi tạo ảnh, nghe và đọc cùng lúc; nút **Chỉ đo tốc độ** bỏ qua phần thử API.

`AudioNativeTest` chạy model thật trên máy tính. Cần có:
- Biến môi trường `LOCALDREAM_AUDIO_MODELS` trỏ tới thư mục model (cấu trúc giống `models/audio` trong app). Không có biến này thì test tự bỏ qua.
- Thư viện JNI của sherpa-onnx cho máy tính trong `app/src/test/jniLibs`.

Các vấn đề đã gặp, cách xử lý và số đo: [AUDIO_ISSUES.md](AUDIO_ISSUES.md).

## 7. Giấy phép

Xem `app/src/main/assets/licenses/audio`. sherpa-onnx có chứa espeak-ng (GPL-3.0), cần lưu ý khi phân phối lại APK.

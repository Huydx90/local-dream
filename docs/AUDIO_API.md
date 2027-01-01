# Audio API (cổng 8082)

Nhận dạng giọng nói (ASR, Parakeet TDT 0.6B v2), đọc văn bản (TTS, Kokoro 82M) và nhận âm vị để chấm phát âm (OpenPronounce, Glosso), chạy ngay trên điện thoại. **ASR và TTS chỉ hỗ trợ tiếng Anh.**

> API không có mật khẩu và không mã hóa. Chỉ dùng trong mạng tin cậy, không mở cổng ra Internet.

## 1. Chuẩn bị

1. Mở tab **Audio Model**, tải và nạp Parakeet (khoảng 661 MB) và Kokoro (khoảng 360 MB).
2. Bật **Device link** (Host Mode) ở cuối màn hình chính. Server âm thanh chạy cùng Host Mode ở cổng 8082.
3. Kiểm tra: `curl http://<IP>:8082/health`

Không có mạng thì bấm **Import files** trên card của model rồi chọn file có sẵn trong máy, chọn được nhiều file một lần. App nhận file theo kích thước và SHA-256, không theo tên, và chỉ nhận đúng phiên bản mà app đang dùng. File lớn bị chia phần (`model.bin.part0`, `model.bin.part1`...) thì chọn hết các phần, app tự ghép. Thiếu file nào app báo tên và giữ lại các file đúng, để lần sau chọn thêm hoặc tải nốt.

Nút tải cũng nhận file chia phần: link không có `model.bin` thì app tìm `model.bin.part0`, `model.bin.part1`... cùng chỗ, tải lần lượt rồi ghép. Thiếu phần nào app báo ngay trước khi tải.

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

### `POST /v1/audio/phonemes`
Không có trong API của OpenAI. Chạy model âm vị rồi trả về số liệu thô; app gọi API tự tính điểm phát âm. Gửi `multipart/form-data`:

| Trường | Ghi chú |
|---|---|
| `file` | Bắt buộc. WAV PCM 16-bit, mono, đúng 16000 Hz, 0,25–30 giây (bản NPU: tối đa 15 giây) |
| `model` | Bắt buộc. `openpronounce-fp16` (CPU), `glosso-fp16` (CPU), hoặc bản NPU chỉ có trên Snapdragon 8 Elite: `openpronounce-fp16-npu`, `glosso-fp16-npu` |
| `outputs` | Các đầu ra, cách nhau bằng dấu phẩy. OpenPronounce có `logits` và `hidden20`; Glosso có `logits`. Mặc định `logits` |

```bash
curl -F file=@a.wav -F model=openpronounce-fp16 -F outputs=logits,hidden20 \
  http://<IP>:8082/v1/audio/phonemes -o out.safetensors
```

- Server tự chuẩn hóa âm thanh: `(x - trung bình) / sqrt(phương sai + 1e-7)`.
- Kết quả là file safetensors kiểu `F16`: `logits` cỡ `[T, 392]` (chưa qua softmax), `hidden20` cỡ `[T, 1024]`, với `T = (số mẫu - 400) / 320 + 1` (chia lấy nguyên). `__metadata__` có `model`, `backend` (`cpu` hoặc `npu`) và `inference_ms`.
- **Không cần nạp model trước:** yêu cầu đầu tiên tự nạp rồi chạy, nên lâu hơn các lần sau. Model ở lại trong bộ nhớ cho tới khi gỡ. Bản CPU của OpenPronounce cần khoảng 1,2 GB RAM trống, của Glosso khoảng 2,4 GB.
- Bản ghi chỉ nằm trong bộ nhớ khi xử lý, không ghi ra file hay log.

Lỗi có dạng `{"error":{"code":"...","message":"..."}}`, `message` là tiếng Việt để hiện thẳng cho người dùng:

| HTTP | `code` | Khi nào |
|---|---|---|
| 400 | `bad_audio` | Không phải WAV PCM 16-bit mono 16000 Hz |
| 400 | `audio_too_short` | Ngắn hơn 0,25 giây |
| 400 | `bad_output` | Model không có đầu ra đó |
| 404 | `model_not_found` | Model không có hoặc chưa tải |
| 413 | `audio_too_long` | Dài hơn 30 giây, hoặc 15 giây với bản NPU |
| 500 | `internal` | Model gặp lỗi |
| 503 | `busy` | Hàng đợi đã đủ 4, hoặc không đủ RAM để nạp |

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

- Mỗi model có engine và hàng đợi riêng, nên các model chạy cùng lúc được.
- **Mỗi engine chỉ xử lý một yêu cầu tại một thời điểm.** Con số 4 là tổng số yêu cầu đang chạy và đang chờ của mỗi engine, không phải 4 yêu cầu chạy cùng lúc.
- Yêu cầu thứ 5 bị từ chối ngay (`MODEL_BUSY` hoặc `*_busy`) kèm header `Retry-After`.
- Client ngắt kết nối thì yêu cầu của nó bị hủy.

## 5. NPU trên Galaxy S25 Ultra (Snapdragon 8 Elite, SM8750)

- Trên chip này app ưu tiên tải và dùng bản **Parakeet v2 cho NPU** (tải 427 MB, chiếm 602 MB sau khi giải nén). Máy khác dùng bản CPU như trước. API không đổi: tên model vẫn là `parakeet`.
- Đã có bản CPU thì app vẫn dùng được ngay; tab Audio Model có thêm nút tải bản NPU. `POST /models/parakeet/download` không tự tải thêm bản NPU trong trường hợp này.
- NPU không khởi động được thì app dùng bản CPU nếu đã tải, chưa tải thì báo để tải. Nếu driver làm app dừng đột ngột 2 lần khi nạp, app ngừng thử NPU cho tới lần cập nhật sau.
- Chỉ phần nặng nhất (encoder) chạy NPU; hai phần nhỏ chạy theo từng chữ (decoder, joiner) chạy CPU, để không phải chờ NPU nhiều lần khi đang tạo ảnh. Hai việc chạy cùng lúc vẫn có thể làm nhau chậm lại đôi chút.
- **OpenPronounce** cũng có bản NPU (328 MB), app tải từ [Releases của repo này](https://github.com/Huydx90/local-dream/releases/tag/openpronounce-npu-sm8750-v1). Đây là model riêng tên `openpronounce-fp16-npu`; `openpronounce-fp16` luôn là bản CPU, nên cài được cả hai để so sánh (tab **Phát âm**, nút **So sánh**). Ứng dụng muốn dùng NPU phải gọi đúng tên này. Bản này nhận tối đa 15 giây mỗi lần; dài hơn trả lỗi 413 `audio_too_long`. Âm thanh được chèn im lặng cho đủ 3, 5, 10 hoặc 15 giây rồi cắt kết quả lại, nên số khung trả về không đổi.
- File NPU đó do `tools/phoneme-npu/convert.py` tạo ra cho đúng phiên bản model và đúng chip này. Khi OpenPronounce có bản mới, hoặc cần cho chip khác, phải biên dịch lại, đăng bản mới, rồi sửa `AudioModels.kt`. App ghim đúng file đã chọn nên bản đang dùng không bị ảnh hưởng.
- **Glosso** cũng có hai model riêng: `glosso-fp16` (CPU, file fp32 vì ONNX Runtime không nạp được file fp16 trên chip tính được fp16) và `glosso-fp16-npu` (NPU, 744 MB, tải từ [Releases](https://github.com/Huydx90/local-dream/releases/tag/glosso-npu-sm8750-v1), cũng tối đa 15 giây).
- Đoạn im lặng chèn thêm cho NPU làm kết quả lệch nhẹ so với bản CPU: trên 5 đoạn mẫu, số khung trùng âm là 97,7–99,4% với OpenPronounce và 93,0–99,5% với Glosso. Ngưỡng chấm điểm đặt theo bản CPU nên được thử lại trên bản NPU.
- Kokoro chạy CPU: chưa có bản Kokoro cho NPU Snapdragon. App dùng bản fp32 vì bản int8 chậm hơn khoảng 3 lần.
- Xóa model sẽ xóa cả hai bản.

Muốn APK có phần NPU, chạy `tools/sherpa-onnx-qnn/build.sh` trước khi build app. Bỏ qua bước này thì app chỉ có bản CPU, và OpenPronounce, Glosso không chạy được vì cần đoạn mã trong bản build này.

## 6. Trang thử và kiểm thử

Mở `http://<IP>:8808/` bằng trình duyệt trên máy cùng mạng (hoặc file [api_test.html](api_test.html)). Tab **Âm thanh** thử từng chức năng của cả hai nhóm API; tab **Phát âm** chạy OpenPronounce hoặc Glosso và hiện các âm nghe được; tab **Tài liệu API** liệt kê mọi API, cho gọi thử và sao chép lệnh curl; tab **Kiểm tra API** chạy lần lượt mọi API và đo tốc độ, kể cả khi tạo ảnh, nghe và đọc cùng lúc; nút **Chỉ đo tốc độ** bỏ qua phần thử API.

`AudioNativeTest` chạy model thật trên máy tính. Cần có:
- Biến môi trường `LOCALDREAM_AUDIO_MODELS` trỏ tới thư mục model (cấu trúc giống `models/audio` trong app). Không có biến này thì test tự bỏ qua.
- Thư viện JNI của sherpa-onnx cho máy tính trong `app/src/test/jniLibs`.
- Cho OpenPronounce và Glosso: thư viện đó phải được build với `tools/sherpa-onnx-qnn/local-dream.patch`, và cần kết quả mẫu trong `reference/<id model>/` (`samples.f32`, `logits.f32`, `hidden20.f32`, số thực 32 bit) tạo bằng ONNX Runtime trên máy tính. Không có thì phần này tự bỏ qua.

Các vấn đề đã gặp, cách xử lý và số đo: [AUDIO_ISSUES.md](AUDIO_ISSUES.md).

## 7. Giấy phép

App không kèm model nào; model được tải từ nơi công bố. OpenPronounce theo AGPL-3.0, Glosso (model của Facebook) theo Apache 2.0.

Xem `app/src/main/assets/licenses/audio`. sherpa-onnx có chứa espeak-ng (GPL-3.0), cần lưu ý khi phân phối lại APK.

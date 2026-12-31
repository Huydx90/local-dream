# Hướng dẫn sử dụng API

Local Dream biến điện thoại thành máy chủ tạo ảnh: ứng dụng khác trong cùng mạng gửi
prompt qua HTTP và nhận ảnh về.

> **Cảnh báo:** API không có mật khẩu và không mã hóa. Chỉ dùng trong mạng tin cậy,
> không mở cổng ra Internet.

## 1. Chuẩn bị trên điện thoại

1. Cài ít nhất một model và kết nối Wi-Fi.
2. Mở **Device link** → **Enter host mode**. Cấp quyền mạng nội bộ nếu được hỏi.
3. Ghi lại địa chỉ IP trong app. Các ví dụ dưới dùng `192.168.1.50`.

| Cổng | Vai trò | Khi nào mở |
| --- | --- | --- |
| 8808 | Điều khiển: liệt kê, nạp, dừng model | Khi host mode bật |
| 8081 | Tạo và phóng to ảnh | Sau khi model nạp xong |
| 8082 | Parakeet ASR + Kokoro TTS (Ktor CIO) | Khi host mode bật |

App gọi API nằm trên chính điện thoại đó thì dùng `127.0.0.1`.

## 2. Chạy nhanh

Bằng giao diện: tải [`api_test.html`](api_test.html) về máy tính, mở bằng trình duyệt, nhập IP
điện thoại rồi bấm **Kết nối**. Để kiểm tra Parakeet/Kokoro, mở [`audio_api_test.html`](audio_api_test.html).

Bằng client mẫu [`api_client.py`](api_client.py), chỉ cần Python 3:

```bash
python3 api_client.py 192.168.1.50                       # liệt kê model
python3 api_client.py 192.168.1.50 MODEL_ID "a cute cat" # lưu output.png
```

Bằng `curl` (cần thêm `jq`):

```bash
IP=192.168.1.50

# 1. Lấy id model
curl -s http://$IP:8808/models | jq '.models[] | {id, name, generation_size, resolutions}'

# 2. Nạp model
curl -s http://$IP:8808/select -H 'Content-Type: application/json' \
  -d '{"model_id":"MODEL_ID","width":512,"height":512}'

# 3. Chờ: /status là "running" với đúng model, VÀ /health trả 200
curl -s http://$IP:8808/status
curl -s -o /dev/null -w '%{http_code}\n' http://$IP:8081/health

# 4. Tạo ảnh và lưu file
curl -sN http://$IP:8081/generate -H 'Content-Type: application/json' \
  -d '{"prompt":"a cute cat","steps":20,"cfg":7,"width":512,"height":512,"output_format":"png"}' \
  | sed -n 's/^data: //p' | jq -r 'select(.type=="complete").image' | base64 -d > output.png
```

Chỉ cần nạp lại model khi đổi model hoặc đổi kích thước.

## 3. Cổng điều khiển (8808)

### `GET /info`

```json
{"app": "localdream", "protocol": 1, "version": "3.0.0-alpha.10", "device": "...", "audio_port": 8082, "audio_enabled": true}
```

### `GET /models`

Trả `models`, `upscalers` và `use_img2img`. Các trường cần dùng của mỗi model:

| Trường | Ý nghĩa |
| --- | --- |
| `id` | Dùng làm `model_id` khi gọi `/select` |
| `generation_size` | Cạnh ảnh mặc định |
| `resolutions` | Các cặp `[rộng, cao]` dùng được; rỗng nếu model không giới hạn theo danh sách |
| `defaults` | `prompt`, `negative_prompt`, `steps`, `cfg`, `scheduler` khuyên dùng |
| `is_sdxl`, `is_anima`, `dit_kind` | Loại model |

`use_img2img` là cài đặt trong app; khi nó tắt, img2img và inpaint có thể không dùng được.

### `POST /select`

```json
{"model_id": "MODEL_ID", "width": 512, "height": 512}
```

Trả `{"ok": true}` ngay khi nhận lệnh, **chưa phải** khi model sẵn sàng. Nếu bỏ trống,
`width` và `height` là 512. Model DiT cần kích thước 512–2048, bước 64.

### `GET /status`

```json
{"state": "running", "serving_model_id": "MODEL_ID", "width": 512, "height": 512,
 "message": null, "error_model_id": null}
```

`state` là `idle`, `starting`, `running` hoặc `error` (lý do trong `message`). Model sẵn
sàng khi đủ ba điều kiện: `state` là `running`; `serving_model_id`, `width`, `height` khớp
yêu cầu; và `GET :8081/health` trả 200. Riêng `running` chỉ báo tiến trình đã khởi động.

### `POST /stop`

Gửi `{"model_id": "MODEL_ID"}` để dừng model đó, hoặc `{}` để dừng model bất kỳ.

## 4. Tạo ảnh: `POST :8081/generate`

| Tham số | Mặc định | Ghi chú |
| --- | --- | --- |
| `prompt` | bắt buộc | |
| `negative_prompt` | `""` | |
| `steps` | 20 | Số nguyên |
| `cfg` | 7.5 | |
| `seed` | ngẫu nhiên | Giữ nguyên seed và tham số để lặp lại ảnh |
| `scheduler` | `dpm` | Xem danh sách bên dưới |
| `width`, `height` | 512 | Dùng đúng kích thước đã `/select`; SDXL và Anima luôn chạy ở 1024 |
| `aspect_ratio` | `1:1` | Chỉ SDXL và Anima, ví dụ `"16:9"`; cần model có VAE encoder |
| `output_format` | `raw` | **Nên đặt `png` hoặc `jpeg`**; `raw` là pixel thô |
| `use_opencl` | `false` | Chạy GPU với model CPU/GPU |
| `show_diffusion_process` | `false` | Gửi kèm ảnh xem trước trong `progress` |
| `show_diffusion_stride` | 1 | Số bước giữa hai ảnh xem trước |
| `preview_format` | `raw` | `png` hoặc `jpeg` |

Scheduler: `dpm`, `dpm_karras`, `dpm_sde`, `dpm_sde_karras`, `euler`, `euler_karras`,
`euler_a`, `euler_a_karras`, `lcm`. Không phải model nào cũng dùng mọi loại; an toàn nhất là
lấy `defaults.scheduler`. Tên lạ không báo lỗi.

### Kết quả trả về

Phản hồi là luồng Server-Sent Events, mỗi sự kiện có một dòng `data:` chứa JSON:

```text
event: progress
data: {"type":"progress","step":1,"total_steps":20}

event: complete
data: {"type":"complete","image":"<base64>","format":"png","seed":123,"width":512,"height":512,...}
```

Giải mã base64 trường `image` của `complete` là được file ảnh. Nếu lỗi xảy ra giữa chừng,
mã HTTP vẫn là 200 và lỗi nằm trong sự kiện `{"type":"error","message":"..."}`.

Các yêu cầu được xử lý lần lượt. Ngắt kết nối sẽ hủy ảnh đang tạo. Hãy đặt thời gian chờ
của client đủ dài.

### Tạo từ ảnh có sẵn (img2img, inpaint)

Thêm vào cùng request:

| Tham số | Ghi chú |
| --- | --- |
| `image` | Ảnh gốc PNG/JPEG dạng base64, không có tiền tố `data:image/...` |
| `denoise_strength` | 0–1, mặc định 0.6; càng cao càng khác ảnh gốc |
| `mask` | Ảnh mask base64, cần có `image`; vùng trắng được vẽ lại, vùng đen giữ nguyên |

## 5. Phóng to 4 lần: `POST :8081/upscale`

Cần cài upscaler trong app. Lấy `path` từ `upscalers` của `/models`. Nếu chưa có model nào
chạy, hoặc gặp lỗi `QNN runtime is not initialized`, gọi `/select` với `model_id` là
`__upscaler__`.

Body là **pixel RGB thô** (rộng × cao × 3 byte), không phải file PNG/JPEG. Phản hồi là file
JPEG trực tiếp:

```python
# pip install pillow requests
import requests
from PIL import Image

IP = "192.168.1.50"
image = Image.open("output.png").convert("RGB")
upscaler = requests.get(f"http://{IP}:8808/models").json()["upscalers"][0]
response = requests.post(f"http://{IP}:8081/upscale", data=image.tobytes(), headers={
    "Content-Type": "application/octet-stream",
    "X-Image-Width": str(image.width),
    "X-Image-Height": str(image.height),
    "X-Upscaler-Path": upscaler["path"],
})
response.raise_for_status()
open("upscaled.jpg", "wb").write(response.content)
```

## 6. Ví dụ JavaScript

Chạy trên Node 18+ hoặc trình duyệt, sau khi model đã sẵn sàng:

```js
async function generate(ip, params) {
  const response = await fetch(`http://${ip}:8081/generate`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ output_format: "png", ...params }),
  });
  if (!response.ok) throw new Error(await response.text());

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  while (true) {
    const { done, value } = await reader.read();
    if (done) throw new Error("Luồng kết thúc mà không có ảnh");
    buffer += decoder.decode(value, { stream: true });
    const events = buffer.split("\n\n");
    buffer = events.pop(); // phần chưa nhận đủ
    for (const event of events) {
      const line = event.split("\n").find((l) => l.startsWith("data: "));
      if (!line) continue;
      const data = JSON.parse(line.slice(6));
      if (data.type === "error") throw new Error(data.message);
      if (data.type === "complete") return `data:image/png;base64,${data.image}`;
    }
  }
}
```

Chuỗi trả về gán thẳng được vào `img.src`. Khi gọi từ trình duyệt:

- Mở trang từ file trên máy hoặc `http://localhost`. Trang trên website thường bị chặn khi
  gọi địa chỉ `http://` trong mạng nội bộ; khi đó hãy gọi API từ backend của bạn.
- Nếu trình duyệt hỏi quyền truy cập thiết bị trong mạng nội bộ, chọn cho phép.
- `/upscale` chưa gọi được từ trình duyệt: cổng 8081 không cho phép các header `X-...` qua
  CORS. Python, `curl` và app di động không bị giới hạn này.

## 7. Audio API (8082)

Cổng audio chạy bằng embedded Ktor CIO server, độc lập với control API 8808 và native image backend 8081. Khi tắt Host Mode, Ktor server cũng dừng. Model files được lưu riêng trong audio_models. Ktor xử lý HTTP/CORS/SSE; inference được chuyển sang Dispatchers.IO và các runtime MediaPipe riêng.

### Kiểm tra và quản lý model

- GET /health: trạng thái server và runtime.
- GET /models: model đã cài, kích thước, trạng thái download/runtime và danh sách voice Kokoro
  (khi Kokoro đã load).
- POST /models/parakeet/download và POST /models/kokoro/download: tải model nền; trả HTTP 202.
  Download có thể resume khi server nguồn hỗ trợ HTTP Range và xác minh SHA-256 trước khi cài.
- POST /models/parakeet/load, POST /models/kokoro/load: nạp runtime riêng.
- POST /models/parakeet/unload, POST /models/kokoro/unload: giải phóng runtime.

Parakeet và Kokoro có session/runtime độc lập. Không tải đè hoặc chuyển kho model khi runtime
audio đang được nạp; hãy unload trước.

### ASR: Parakeet

Body là raw mono Float32 little-endian PCM, không phải WAV/MP3/WebM. Client cần giải mã audio
bằng Web Audio hoặc thư viện media, chuyển thành Float32Array và gửi bytes. Server nhận sample
rate 8–48 kHz rồi resample về 16 kHz. Chỉ hỗ trợ một kênh. Parakeet TDT 0.6B v3 hỗ trợ 25 ngôn ngữ châu Âu; không phải model nhận dạng tiếng Việt.

Headers:

~~~http
Content-Type: application/octet-stream
X-Audio-Format: f32le
X-Sample-Rate: 48000
X-Channels: 1
~~~

- POST /asr/transcribe: trả JSON gồm text và segments.
- POST /asr/stream: trả SSE với các event partial, segment, done, error.

Ví dụ dùng bytes PCM đã được client chuẩn bị:

~~~js
const response = await fetch("http://" + ip + ":8082/asr/transcribe", {
  method: "POST",
  headers: {
    "Content-Type": "application/octet-stream",
    "X-Audio-Format": "f32le",
    "X-Sample-Rate": "48000",
    "X-Channels": "1",
  },
  body: float32Array.buffer,
});
const result = await response.json();
console.log(result.text, result.segments);
~~~

Lưu ý: /asr/stream hiện stream kết quả nhận dạng qua SSE sau khi upload xong phần audio.
Nó chưa phải giao thức microphone hai chiều liên tục. Mỗi request giới hạn 12 MiB; Ktor đọc body theo stream và kiểm tra giới hạn thực tế, hỗ trợ cả Content-Length lẫn chunked upload.

### TTS: Kokoro

- POST /tts/synthesize: JSON đầu vào, WAV PCM16 mono 24 kHz đầu ra.
- POST /tts/stream: SSE; mỗi event audio mang chunk Float32LE 24 kHz dạng Base64,
  event cuối done có tổng số chunk/sample.

Request:

~~~json
{"text":"Hello from Local Dream.","voice_id":"af_heart"}
~~~

voice_id có thể bỏ qua để dùng af_heart, hoặc chọn trường id trong danh sách kokoro_voices
trả về bởi GET /models (mỗi mục có id, name, locale). Kokoro-82M có 54 voice trên 9 locale; không có tiếng Việt.

### Giới hạn và bảo mật

- Audio API không có xác thực và không mã hóa; chỉ dùng trong LAN tin cậy, tuyệt đối không
  forward port 8082 ra Internet. CORS không phải cơ chế xác thực.
- Request body tối đa 12 MiB; audio đầu vào chỉ mono Float32LE. WAV/MP3/WebM cần được giải mã
  và chuyển đổi ở client trước khi gửi.
- Các endpoint inference không chạy trên event-loop CIO: đọc request body chạy trên Dispatchers.IO, giải mã/resample PCM trên Dispatchers.Default, còn MediaPipe inference chạy trên Dispatchers.IO. Ktor CIO không chiếm worker đơn của 8808 hoặc listener native 8081.

## 8. Xử lý sự cố

| Hiện tượng | Cách xử lý |
| --- | --- |
| Không kết nối được 8808 | Kiểm tra host mode, IP và hai máy có cùng mạng; Wi-Fi khách thường chặn thiết bị thấy nhau |
| 8808 được, 8081 bị từ chối | Model chưa nạp xong: gọi `/select` rồi chờ `/health` |
| `/select` trả 404 | Sai `model_id` hoặc model chưa tải về |
| `/select` trả 400 | Kích thước model không hỗ trợ |
| `/select` trả 403 | Chưa cấp quyền mạng nội bộ |
| `/status` là `error` | Đọc `message`; thường do thiếu RAM hoặc máy không hỗ trợ model |
| `/generate` trả 400 | Sai JSON hoặc tham số; đọc `error.message` |
| File ảnh không mở được | Thiếu `"output_format": "png"` |
| Host mode tự tắt | Android 15+ giới hạn dịch vụ nền loại này khoảng 6 giờ mỗi ngày; mở app và bật lại |

# Hướng dẫn sử dụng API

Local Dream biến điện thoại thành máy chủ tạo ảnh: ứng dụng khác trong cùng mạng gửi
prompt qua HTTP và nhận ảnh về.

> **Cảnh báo:** API không có mật khẩu và không mã hóa. Chỉ dùng trong mạng tin cậy,
> không mở cổng ra Internet.

> Âm thanh (nhận dạng giọng nói, đọc văn bản) ở cổng 8082 có tài liệu riêng: [AUDIO_API.md](AUDIO_API.md).

## 1. Chuẩn bị trên điện thoại

1. Cài ít nhất một model và kết nối Wi-Fi.
2. Ở cuối màn hình chính, bật công tắc **Device link**. Cấp quyền mạng nội bộ nếu được hỏi.
   Địa chỉ (ví dụ `http://192.168.1.50:8808`) hiện ngay dưới công tắc và trên thông báo; bấm
   vào địa chỉ để sao chép. Tắt bằng công tắc hoặc bằng nút trên thông báo.
3. Ghi lại địa chỉ IP trong app. Các ví dụ dưới dùng `192.168.1.50`.

| Cổng | Vai trò | Khi nào mở |
| --- | --- | --- |
| 8808 | Điều khiển: liệt kê, nạp, dừng model | Khi host mode bật |
| 8081 | Tạo và phóng to ảnh | Sau khi model nạp xong |

App gọi API nằm trên chính điện thoại đó thì dùng `127.0.0.1`.

## 2. Chạy nhanh

Bằng giao diện: mở `http://<IP>:8808/`, hoặc tải [`api_test.html`](api_test.html) về máy tính, mở bằng trình duyệt, nhập IP
điện thoại rồi bấm **Kết nối**. Nút **Chạy tất cả** thử lần lượt mọi API (điều khiển, ảnh, video,
âm thanh), đo tốc độ khi chạy riêng và khi chạy cùng lúc, và cho báo cáo sao chép được.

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
{"app": "localdream", "protocol": 1, "version": "3.0.0-alpha.10", "device": "..."}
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

### Trang web và quản lý model

Mở `http://<IP>:8808/` bằng trình duyệt trên máy khác cùng mạng: đó là trang
[`api_test.html`](api_test.html) có sẵn trong app, tự biết địa chỉ nên không cần nhập IP. Tab
**Tổng quan** có biểu đồ RAM, nhiệt độ pin, số lượt chạy và tốc độ tạo ảnh, đọc, nghe. Tab
**Model** có mô tả, giấy phép, link GitHub/Hugging Face của từng model, và tải, hủy tải, xóa model ảnh, bộ phóng to, model âm thanh, và nạp/gỡ model âm thanh. Tab
**Tài liệu API** liệt kê mọi API của ba cổng, kèm tham số, lỗi, lệnh curl và nút gọi thử ngay. Tab
**Phát âm** cho một file hoặc câu ghi âm qua model phát âm và hiện các âm nghe được.

Trang dùng các route sau. Body là JSON `{"kind": "image" | "upscaler" | "audio", "id": "..."}`.

| Route | Việc |
|---|---|
| `GET /manage/models` | Mọi model, đã tải hay chưa, kèm dung lượng trống và nội dung của `status` |
| `GET /manage/status` | Lượt tải đang chạy, model ảnh đang chạy, trạng thái model âm thanh |
| `GET /manage/stats` | Thông tin máy, mẫu RAM/nhiệt độ 1 giờ gần nhất, 1.000 lượt chạy gần nhất (chỉ số đo, không có nội dung) |
| `POST /manage/run` | Ghi một lượt tạo ảnh vào thống kê: thêm `ms`, `steps`, `step_ms`. Ảnh do ứng dụng khác tạo qua cổng 8081 không được tự ghi |
| `POST /manage/download` | Tải. Mỗi lần một model ảnh hoặc bộ phóng to; `"upgrade": true` cho bản âm thanh tốt hơn |
| `POST /manage/cancel` | Hủy tải |
| `POST /manage/delete` | Xóa. Ảnh đã tạo được giữ, trừ khi gửi `"keep_history": false`. Model đang chạy bị từ chối (409) |
| `POST /manage/load`, `/manage/unload` | Nạp, gỡ model âm thanh |

Lỗi có dạng `{"error": "...", "code": "..."}`. Vì có thể xóa dữ liệu, các route này từ chối (403)
trang web khác: trình duyệt chỉ gọi được từ chính trang của điện thoại, qua địa chỉ IP. Ứng dụng
không phải trình duyệt (curl, script) trong cùng mạng vẫn gọi được, không có mật khẩu: chỉ bật
Device link trong mạng tin cậy.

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

## 7. Xử lý sự cố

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

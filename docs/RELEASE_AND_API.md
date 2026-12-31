# Phát hành bản cập nhật và dùng API

## Bản cập nhật cài đè

Android chỉ cho cài đè (giữ dữ liệu) khi cả ba điều kiện đúng:

1. Cùng `applicationId` (`io.github.xororz.localdream`).
2. Cùng keystore. **Mất keystore hoặc mật khẩu là không thể cập nhật app đã cài.**
3. `versionCode` trong `app/build.gradle.kts` lớn hơn bản đang cài. Tăng nó ở mỗi lần phát hành.

SHA-256 chứng chỉ phát hành (kiểm tra bằng `apksigner verify --print-certs app.apk`):
`ab80299a9bbc56af2a8c0cd9a87f9ac647f1919c7e8856f0d0b39f93f0b3f5ca`

Khóa ký khai báo trong `~/.gradle/gradle.properties`, không đặt trong repo:

```properties
RELEASE_STORE_FILE=/duong/dan/localdream-release.jks
RELEASE_STORE_PASSWORD=...
RELEASE_KEY_ALIAS=localdream
RELEASE_KEY_PASSWORD=...
```

## Build

Cần JDK 21, Android platform 37.0, NDK 29.0.14206865, CMake, Ninja, Rust target
`aarch64-linux-android`, QNN SDK 2.51.0.260929 và Hexagon SDK 6.7.0.0.

```bash
git submodule update --init --recursive
export ANDROID_HOME=... ANDROID_NDK_ROOT=... QNN_SDK_ROOT=... HEXAGON_SDK_ROOT=...
# Rust mới chặn một lint trong tokenizers-cpp; CMake xóa RUSTFLAGS nên dùng biến này.
export CARGO_ENCODED_RUSTFLAGS=$'-A\x1fdangerous_implicit_autorefs'
(cd app/src/main/cpp && bash build.sh \
  -DCMAKE_ANDROID_NDK="$ANDROID_NDK_ROOT" \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake")
bash app/src/main/cpp/dit/build.sh
./gradlew :app:assembleBasicRelease
```

Chạy lần lượt: build song song cần hơn 16 GB RAM. Nếu chỉ sửa Kotlin thì chỉ cần
lệnh `gradlew` cuối, miễn là các file `.so` đã build vẫn còn.

## API

Bật **Host mode** trong app. Cả hai cổng đều là HTTP, **không có xác thực**: chỉ dùng
trong mạng tin cậy, không mở ra Internet.

| Cổng | Endpoint | Chức năng |
| --- | --- | --- |
| 8808 | `GET /info` | Thông tin thiết bị |
| 8808 | `GET /models` | Model đã cài và tham số mặc định |
| 8808 | `POST /select` | Nạp model: `{"model_id","width","height"}` |
| 8808 | `GET /status` | `idle`, `starting`, `running`, `error` |
| 8808 | `POST /stop` | Dừng model |
| 8081 | `GET /health` | Backend đã sẵn sàng |
| 8081 | `POST /generate` | Tạo ảnh |
| 8081 | `POST /upscale` | Phóng to ảnh, trả JPEG |

Cổng 8081 chỉ mở sau khi một model đã được nạp. `/generate` trả luồng SSE
(`progress`, `complete`, `error`); sự kiện `complete` chứa ảnh base64 trong `image`.
Đặt `"output_format": "png"` hoặc `"jpeg"`, vì mặc định `raw` là pixel thô.

Tham số chính: `prompt` (bắt buộc), `negative_prompt`, `steps`, `cfg`, `seed`,
`scheduler`, `width`, `height`, `output_format`; `image` (base64) và
`denoise_strength` cho img2img; thêm `mask` cho inpaint.

Client mẫu chỉ dùng thư viện chuẩn Python: [`api_client.py`](api_client.py).

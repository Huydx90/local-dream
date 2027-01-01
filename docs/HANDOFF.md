# Bàn giao công việc

Cập nhật 01/01/2027, ở bản **v89** (`versionCode`). Máy đích: Galaxy S25 Ultra (SM-S938B, Snapdragon 8 Elite SM8750).

Tài liệu khác: [API.md](API.md) (API tạo ảnh và quản lý), [AUDIO_API.md](AUDIO_API.md) (đọc, nghe, phát âm), [AUDIO_ISSUES.md](AUDIO_ISSUES.md) (vấn đề âm thanh v77–v80 và việc tồn đọng), [RELEASE.md](RELEASE.md) (build, ký, phát hành).

## 1. Trạng thái

- `master` đang ở **v83**. v84–v89 nằm ở nhánh `claude/quirky-edison-mjg6hn`, **chưa gộp**, chờ chủ repo đồng ý.

| Bản | Nội dung | Trên điện thoại |
|---|---|---|
| v84 | Tab **Tài liệu API** và **Phát âm** trên trang web; OpenPronounce chạy NPU | Đã chạy |
| v85 | OpenPronounce tách thành hai card CPU và NPU, nút **So sánh** | Đã chạy |
| v86 | Glosso CPU đổi sang file fp32, sửa lỗi không nạp được | Chưa có kết quả |
| v87 | Glosso tách thành hai card CPU và NPU | Chưa thử |
| v88 | Nút **Import files** trên card model âm thanh, để dùng file có sẵn trong máy; tự ghép file bị chia phần | Chưa thử |
| v89 | Nút tải tự nhận, tải và ghép file chia phần trên Releases; hiện số bản cạnh tên app | Chưa thử |

Đo trên S25 Ultra, câu 2,6 giây: OpenPronounce NPU 0,11 giây, CPU 0,34 giây, cùng ra 30 âm. Lần gọi đầu tính cả nạp model: 7,16 giây (NPU), 1,53 giây (CPU).

## 2. Việc cần làm tiếp

1. **Đăng nốt Glosso NPU.** Release `glosso-npu-sm8750-v1` đã có `model.bin.part0` (đúng mã), nhưng lúc viết file này **còn thiếu `model.bin.part1`** (343.817.216 byte, SHA-256 `214d007801554137809e083ca4305a4d2272a2dd6072c6d688016b057a9932d7`). Từ v89 app tự tải và ghép các phần, không cần đăng `model.bin`. File ghép: 743.817.216 byte, SHA-256 `9c61f610fc84e488fef1e7be7c0e64cd023b5ac532955ede3fedec9f6d7830ef`. Cũng có thể dùng nút **Import files**. Mất file thì biên dịch lại (mục 4); file mới có thể khác mã, khi đó phải sửa `AudioModels.kt`.
2. **Thử trên điện thoại:** Glosso (CPU) fp32 và Glosso (NPU), bằng tab **Phát âm**, nút **So sánh**.
3. **Hỏi chủ repo** có gộp v84–v89 vào `master` không.
4. **Đề xuất chưa được trả lời, chưa làm:** cho để trống `model` ở `/v1/audio/phonemes`; thêm `max_seconds` và `outputs` vào `/v1/models`; lấy NPU làm mặc định cho phát âm; giữ WakeLock khi bật Device Link.
5. **Bảo mật:** việc thay khóa ký là việc riêng, không gộp chung với tính năng. Đổi khóa sẽ làm app đang cài không cập nhật đè được, phải hỏi chủ repo trước.
6. **Lỗi cũ:** 3 test `RemoteHostCorsTest` và 1 lỗi ktlint ở `RemoteHostServer.kt`.

Các nhánh `feature/*`, `docs/*`, `fix/*` trên GitHub là của đợt làm trước. Chưa được chủ repo xác nhận thì không xóa.

## 3. Kiến trúc cần nhớ

- Cổng 8808: trang web, điều khiển, `/manage/*`. Cổng 8081: tạo ảnh, chạy ở process riêng. Cổng 8082: âm thanh (Ktor), chạy trong process của app.
- Mọi model âm thanh chạy chung process của app; mỗi loại có hàng đợi và luồng riêng, nên chạy song song với tạo ảnh được.
- Code âm thanh: `app/src/main/java/io/github/xororz/localdream/audio/`. Danh sách model: `AudioModels.kt`. Nạp và chọn model: `AudioRuntimeRegistry.kt`. Trang web: `docs/api_test.html`, được đóng gói vào APK.
- App ghim đúng địa chỉ, kích thước và SHA-256 của từng file model. Model có bản mới thì phải sửa `AudioModels.kt` và phát hành APK mới; bản NPU còn phải biên dịch lại.

### Model phát âm

| `id` | Chạy trên | File | Tối đa |
|---|---|---|---|
| `openpronounce-fp16` | CPU | Hugging Face | 30 giây |
| `openpronounce-fp16-npu` | NPU | Release `openpronounce-npu-sm8750-v1` | 15 giây |
| `glosso-fp16` | CPU, file **fp32** | Hugging Face | 30 giây |
| `glosso-fp16-npu` | NPU | Release `glosso-npu-sm8750-v1` | 15 giây |

`glosso-fp16` giữ tên cũ để không làm hỏng ứng dụng đang gọi API, dù file bên trong là fp32.

## 4. Biên dịch model cho NPU

```bash
python tools/phoneme-npu/convert.py model.onnx out --outputs logits            # Glosso
python tools/phoneme-npu/convert.py model.onnx out --outputs logits hidden20   # OpenPronounce
```

- Gói cần cài ghi ở đầu `convert.py`. File tạo ra là `out/model.bin`, gồm 4 cỡ 3, 5, 10 và 15 giây dùng chung trọng số.
- Trên máy 4 nhân, 16 GB RAM: Glosso mất khoảng 25 phút. Chạy `./gradlew --stop` trước và không build cùng lúc, vì đã có lần hết RAM.
- QNN dùng để biên dịch (2.50) không được mới hơn QNN trong app (2.51).
- File gộp 4 cỡ **không nạp được trên bộ giả lập x86** (không hỗ trợ trọng số dùng chung), nhưng OpenPronounce cùng cách làm chạy tốt trên điện thoại. Muốn thử giả lập thì biên dịch một cỡ: `--seconds 3`.
- Glosso cỡ 3 giây trên bộ giả lập trùng âm với bản gốc ở 100% khung khi nhận cùng âm thanh.

## 5. Đã thử, không cần thử lại

- **Glosso fp16 trên CPU:** ONNX Runtime trên ARM gộp thành phép `Gelu` fp16 nhưng không có kernel cho nó, nên không nạp được. Tắt bước gộp thì nạp được nhưng phải chuyển đổi kiểu 572 lần, không có lợi. Vì vậy dùng fp32.
- **Chèn gì vào cuối câu cho NPU:** đã so im lặng, tiếng ồn nhỏ, đảo ngược và lặp lại câu. Không kiểu nào tốt hơn rõ rệt, nên giữ im lặng. So với không chèn, số khung trùng âm là 97,7–99,4% (OpenPronounce) và 93,0–99,5% (Glosso).
- **sherpa-onnx 2.x:** đã bỏ espeak-ng, Kokoro sẽ mất những từ không có trong từ điển. Giữ 1.13.8.
- **Kokoro trên NPU:** chưa có bản cho Snapdragon. Bản int8 chậm hơn fp32.

## 6. Build trong phiên mới

Các thư viện `.so` không nằm trong Git. Nếu **chỉ sửa Kotlin hoặc trang web**, lấy lại chúng từ APK gần nhất thay vì build lại:

```bash
APK=LocalDream_v89.apk
unzip -o "$APK" 'assets/qnnlibs/*' 'assets/ditlibs/*' -d app/src/main
mkdir -p app/src/main/jniLibs/arm64-v8a
for f in libQnnHtp libQnnHtpV79Skel libQnnHtpV79Stub libQnnSystem libdit_engine libsherpa-onnx-jni libstable_diffusion_core; do
  unzip -p "$APK" "lib/arm64-v8a/$f.so" > "app/src/main/jniLibs/arm64-v8a/$f.so"
done
```

**Thiếu `libsherpa-onnx-jni.so`, app vẫn build được nhưng mất NPU cho âm thanh và mất phần phát âm**, không có cảnh báo. Sửa C++ thì build đầy đủ theo [RELEASE.md](RELEASE.md) và `tools/sherpa-onnx-qnn/build.sh`.

```bash
./gradlew :app:testBasicDebugUnitTest ktlintCheck detekt --continue
./gradlew :app:assembleBasicRelease
```

Kết quả mong đợi: chỉ còn các lỗi cũ ở mục 2. `AudioNativeTest` tự bỏ qua nếu thiếu model và thư viện cho máy tính ([AUDIO_API.md](AUDIO_API.md) mục 6).

Nếu Maven Central bị chặn hoặc quá tải, thêm `-I mirror.init.gradle.kts` với nội dung:

```kotlin
val m = "https://maven-central.storage-download.googleapis.com/maven2/"
fun RepositoryHandler.swap() = withType(MavenArtifactRepository::class.java).configureEach {
    if (url.host == "repo.maven.apache.org") setUrl(m)
}
beforeSettings {
    pluginManagement.repositories.swap()
    dependencyResolutionManagement.repositories.swap()
}
allprojects {
    tasks.withType<Test>().configureEach {
        systemProperty("robolectric.dependency.repo.url", m.trimEnd('/'))
    }
}
```

Trước khi gửi APK, kiểm tra chứng chỉ (`apksigner verify --print-certs`), `zipalign -c -P 16 4`, `versionCode`, và `assets/web/index.html` giống `docs/api_test.html`.

Giới hạn đã gặp ở phiên Claude Code trên web: không tạo được Release (lỗi 403), nên chủ repo phải tự đăng; không gửi được file trên 500 MB, nên phải chia phần.

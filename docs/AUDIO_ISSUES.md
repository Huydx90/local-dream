# Âm thanh trong Local Dream: vấn đề, cách giải quyết và kết quả

Ghi lại các bản v77–v80 (versionCode), đo trên Galaxy S25 Ultra (SM-S938B, Snapdragon 8 Elite), model ảnh Illustrious v16 DMD2 ở 1024×1024. Cách dùng API: [AUDIO_API.md](AUDIO_API.md).

## Kết quả

| Việc | v78 | v80 |
|---|---|---|
| Đọc 67 từ (20 giây tiếng), máy rảnh | 34,8 và 58,1 giây | 18,2 giây |
| Nghe 20 giây tiếng, máy rảnh | 0,45 giây | 0,37–0,40 giây |
| Nghe khi đang tạo ảnh | khoảng 12 giây (1) | 1,43–1,48 giây |
| Đọc đoạn 9,5 giây tiếng khi đang tạo ảnh | 14,1 và 94,9 giây | 9,5 giây |
| Đọc đoạn đó khi vừa tạo ảnh vừa nghe | 41,7 và 89,0 giây | 30,6 giây |
| Số từ nghe đúng | 67/67 | 67/67 |

(1) Đo tay với đoạn tiếng khác, nên chỉ so được tương đối. Số 0,43–0,56 giây mà trang test cũ báo cho v78 không dùng được, xem mục 5.

Hai số ở một ô là hai lần chạy. Ở v80 mỗi mục mới chạy một lần. Tạo ảnh ở v80 mất 0,60 giây mỗi bước khi chạy một mình và 0,60–0,71 giây khi chạy cùng việc khác.

## Đã giải quyết

### 1. Nhận dạng giọng nói chỉ chạy CPU (v78)
- **Vấn đề:** sherpa-onnx phát hành sẵn không hỗ trợ NPU Snapdragon.
- **Giải quyết:** tự build sherpa-onnx 1.13.8 có QNN (`tools/sherpa-onnx-qnn/`), dùng Parakeet v2 biên dịch cho SM8750. Máy khác tự dùng bản CPU. Không dùng sherpa-onnx 2.x vì bản đó bỏ espeak-ng, Kokoro sẽ mất những từ không có trong từ điển.
- **Kết quả:** nhanh gấp khoảng 44–54 lần tốc độ nói, đúng 67/67 từ.

### 2. Lỗi NPU có thể làm app tắt hẳn (v78)
- **Vấn đề:** khi lỗi, thư viện gọi `_Exit`, cả app dừng theo.
- **Giải quyết:** bản vá đổi thành exception. NPU không khởi động được thì dùng bản CPU đã tải. Nếu driver làm app dừng đột ngột 2 lần, app ngừng thử NPU cho tới lần cập nhật sau.
- **Kết quả:** trên máy tính, thư viện hỏng và model hỏng đều chỉ báo lỗi. Chưa gặp lỗi thật trên điện thoại.

### 3. Nhận dạng chậm hẳn khi đang tạo ảnh (v79)
- **Vấn đề:** 0,5 giây thành khoảng 12 giây. Hai phần nhỏ của Parakeet (decoder, joiner) chạy theo từng chữ, nhiều khả năng mỗi lần đều phải chờ tới lượt trên NPU.
- **Giải quyết:** chỉ encoder chạy NPU, decoder và joiner chạy CPU. Máy đã có bản v78 chỉ tải bù 9 MB.
- **Kết quả:** còn khoảng 1,5 giây, chữ ra không đổi.

### 4. Kokoro đọc chậm hơn tốc độ nói (v80)
- **Vấn đề:** 34,8 giây cho 20 giây tiếng khi máy rảnh. Model int8 có 87 phép `ConvInteger`, nhiều khả năng ONNX Runtime chạy phép này chậm.
- **Giải quyết:** dùng model gốc fp32, cùng engine và cùng 4 luồng. Các file khác dùng lại, chỉ tải thêm 310 MB.
- **Kết quả:** trên máy tính nhanh gấp 3 (4,38 → 1,45 giây cho 6,2 giây tiếng); trên S25 Ultra nhanh gấp 1,9 (34,8 → 18,2 giây), vừa kịp tốc độ nói.
- **Đánh đổi:** tổng dung lượng 149 → 360 MB, cần khoảng 900 MB RAM trống.

### 5. Trang test đo sai khi chạy cùng lúc (v80)
- **Vấn đề:** bước đầu của mỗi ảnh mất khoảng 4 giây dù không có việc gì khác. Trang đo đúng lúc đó nên báo nhầm "ảnh chậm gấp 4 lần" và phần nghe nhanh hơn thực tế.
- **Giải quyết:** bỏ qua bước đầu, hiện thời gian từng lần nghe, ghi rõ đang dùng bản model nào. Một lần bấm là chạy hết.
- **Kết quả:** kết quả đo mới ở bảng trên. "Không có ảnh xem trước" với SDXL được ghi là bỏ qua, vì app chủ ý tắt khi tiết kiệm RAM.

### 6. Tải model bị ngắt phải tải lại từ đầu (v78)
- **Giải quyết:** tải tiếp từ chỗ dừng, kiểm tra SHA-256 từng file, và giữ lại file không đổi khi model có bản mới.

## Còn tồn tại

| Vấn đề | Đã biết | Hướng xử lý |
|---|---|---|
| Kokoro chỉ nhanh hơn tốc độ nói 1,1 lần, nghe trực tiếp dễ khựng | 4 luồng CPU, chưa thử số luồng khác trên điện thoại | Đo nhiều số luồng trên máy thật |
| Đọc mất 30,6 giây khi chạy cả ba việc | Chưa rõ nguyên nhân. Trang test mở trên chính điện thoại nên app chạy nền; cũng có thể do máy nóng | Mở trang test trên máy tính, để app trên màn hình rồi so lại |
| Ở v78 có một lần nghe mất khoảng 14 giây dù máy rảnh | Chưa rõ nguyên nhân; chưa gặp lại ở v80 (3 lần đo) | Theo dõi thời gian từng lần trong báo cáo |
| Server có thể ngừng khi tắt màn hình | Service chưa giữ WakeLock; chưa kiểm tra trên máy | Thêm WakeLock khi Host Mode bật |
| NPU chỉ hỗ trợ SM8750 | Mỗi chip cần file model riêng | Thêm chip khi có máy để thử |
| 3 test `RemoteHostCorsTest` lỗi | Có từ trước phần âm thanh: thiếu `Access-Control-Allow-Methods` ở cổng 8808 | Sửa riêng |
| 1 lỗi ktlint ở `RemoteHostServer.kt` | Có từ trước phần âm thanh | Sửa riêng |

## Kiểm tra tự động

100 trên 103 test đạt (3 test lỗi ở bảng trên), gồm một test chạy Kokoro và Parakeet thật bản CPU trên máy tính. Phần NPU được thử bằng bộ giả lập của Qualcomm và trên S25 Ultra.

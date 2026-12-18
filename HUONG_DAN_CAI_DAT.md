# Hướng dẫn cài đặt & sử dụng Watch6 iOS Bridge

Hệ thống gồm 2 phần:
1. **App trên Galaxy Watch 6 (`dist/Watch6iOSBridge-wear.apk`)** — Đã được biên dịch sẵn ngay trên máy Windows của bạn. Chỉ cần cài lên đồng hồ là **dùng được ngay 90% tính năng** với iPhone 13 Pro Max (100% thông báo Zalo/Messenger/SMS/Ngân hàng, nghe/từ chối cuộc gọi, điều khiển nhạc AMS, chụp ảnh từ xa cho Camera gốc iPhone).
2. **App Phụ trợ trên iPhone (`ios-companion/`)** — Mở khóa thêm **Tìm iPhone (hú còi), đồng bộ % Pin iPhone, Lịch (EventKit), Thời tiết và Sức khỏe**. Build miễn phí bằng **GitHub Cloud Mac** (không cần máy Mac) và cài vào iPhone từ Windows qua **Sideloadly**.

---

## Phần 1: Cài đặt lên Galaxy Watch 6 (Mất 2 phút)

1. Kết nối Galaxy Watch 6 và máy tính Windows vào **cùng một mạng Wi-Fi**.
2. Trên Galaxy Watch 6:
   - Vào **Cài đặt > Thông tin đồng hồ > Thông tin phần mềm** -> Chạm 7 lần vào **Số hiệu bản tạo** để mở *Tùy chọn nhà phát triển*.
   - Vào **Cài đặt > Tùy chọn nhà phát triển** -> Bật **Gỡ lỗi ADB** và **Gỡ lỗi không dây (Wireless debugging)**.
   - Bấm vào chữ **Gỡ lỗi không dây**, chọn **Ghép nối thiết bị mới** để lấy `IP:Port` và `Mã 6 số`.
3. Trên máy tính Windows, mở PowerShell tại thư mục `d:\NG\NLStudio\Watch6iOSBridge` và chạy:
   ```powershell
   .\scripts\install-watch-apk.ps1
   ```
4. Nhập `IP:Port` và `Mã 6 số` theo hướng dẫn trên màn hình. App sẽ tự cài đặt và tự mở trên Galaxy Watch 6!
5. Trên đồng hồ:
   - Bấm **Cấp quyền ngay** (cho phép Bluetooth, Thông báo, Cảm biến).
   - Bấm **Tắt tối ưu pin (Chạy 24/7)** để One UI Watch không ngắt kết nối khi tắt màn hình.

---

## Phần 2: Ghép đôi với iPhone 13 Pro Max (Dùng ngay thông báo, cuộc gọi, nhạc, chụp ảnh)

1. Trên iPhone 13 Pro Max, vào **Cài đặt > Bluetooth**.
2. Kéo xuống mục **Thiết bị khác**, chọn **Galaxy Watch 6** (hoặc tên đồng hồ của bạn) -> Bấm **Ghép đôi (Pair)** ở cả iPhone và đồng hồ -> Bấm **Cho phép (Allow)** khi iPhone hỏi chia sẻ thông báo.
3. Trên iPhone, nhấn biểu tượng chữ **(i)** bên cạnh tên đồng hồ trong mục Bluetooth -> Kiểm tra đã BẬT **Chia sẻ thông báo hệ thống (Share System Notifications)**.
4. Nếu kết nối xong mà đồng hồ chưa báo *ANCS ✓*, mở app **Watch6 iOS Bridge** trên đồng hồ > vào **Ghép đôi / Chọn iPhone** > chạm vào tên iPhone của bạn để kích hoạt ANCS ngay lập tức.

**Các tính năng hoạt động ngay lập tức:**
- **Thông báo**: Zalo, Messenger, SMS, iMessage, Vietcombank/Techcombank/MB/MoMo, Gmail... hiện đầy đủ tiếng Việt có dấu, có nút **Mở / Xóa** đồng bộ ngược về iPhone.
- **Cuộc gọi**: Tự bật màn hình cuộc gọi đến trên đồng hồ kèm nút **Nghe máy / Từ chối**.
- **Nhạc (AMS)**: Xem tên bài hát, ca sĩ và điều khiển Phát/Tạm dừng/Chuyển bài/Âm lượng cho Apple Music, Spotify, YouTube.
- **Chụp ảnh từ xa**: Mở Camera gốc trên iPhone -> mở mục **Chụp ảnh iPhone** trên đồng hồ -> bấm chụp ngay hoặc hẹn giờ 3 giây.

---

## Phần 3: Build & Cài App Phụ trợ lên iPhone (Không cần máy Mac)

1. Đưa thư mục `d:\NG\NLStudio\Watch6iOSBridge` lên một repository GitHub (Private hoặc Public đều được).
2. Vào tab **Actions** trên GitHub -> chọn workflow **Build iOS Companion IPA (Cloud Mac)** -> bấm **Run workflow** (giữ nguyên `enable_healthkit = false` nếu dùng Apple ID miễn phí).
3. Đợi khoảng 2–3 phút để Cloud Mac của GitHub build xong -> tải file artifact **`Watch6Companion-iOS-unsigned.ipa`** về máy Windows.
4. Tải công cụ miễn phí **Sideloadly** trên Windows ([sideloadly.io](https://sideloadly.io/)):
   - Cắm iPhone 13 Pro Max vào PC qua cáp Lightning.
   - Kéo file `Watch6Companion-iOS-unsigned.ipa` vào Sideloadly -> nhập Apple ID miễn phí của bạn -> bấm **Start**.
   - Trên iPhone: vào **Cài đặt > Cài đặt chung > Quản lý VPN & Thiết bị** -> Tin cậy tài khoản Apple ID vừa cài.
5. Mở app **Watch6 Bridge** trên iPhone, cấp quyền Bluetooth và Lịch. Từ lúc này:
   - Watch 6 hiển thị **% Pin iPhone, Thời tiết, Lịch họp sắp tới**.
   - Nhấn **Tìm iPhone (Hú còi)** trên đồng hồ -> iPhone sẽ phát còi báo động âm lượng tối đa (kể cả khi đang khóa màn hình).
   - Nhịp tim & bước chân từ Watch 6 tự đẩy về iPhone (và có nút đồng bộ sang Apple Health qua **Apple Shortcuts** tên `Watch6Health`).

# Legend Black 2 Cloud Save

Launcher Android (DraStic) và Windows (melonDS) lưu bản chụp `.sav` vào hàng chờ bền vững khi người chơi lưu trong game. Hàng chờ tự gửi lại khi có mạng. Bấm thẻ tài khoản trong **Cài đặt** để đăng nhập. Trong **Save → Đồng bộ tiến trình**, chọn **Đẩy save lên Cloud** để dùng file trên máy hoặc **Kéo save từ Cloud về** để phục hồi. Launcher sao lưu file cũ vào `backups/` trước khi thay. **Xuất file save** tạo bản sao từ máy hoặc Cloud, còn **Mở thư mục backup save** cho xem các file giữ lại trên máy. Phần mềm không nhập save vào phiên giả lập đang chạy.

## Máy chủ

- Tunnel `save.duongle.dev` → `http://127.0.0.1:3912`. Cho phép launcher và trình duyệt truy cập các endpoint qua HTTPS. Tránh yêu cầu thêm một bước xác thực Cloudflare Access trên hostname này.
- Trên `duong-server`, unit người dùng là `legend-cloud-save.service`. Source chạy ở `~/.local/share/legend-cloud-save/app`. SQLite trong `~/.local/share/legend-cloud-save/data` giữ phiên đăng nhập, phiên bản và mã kiểm tra. Dữ liệu save nằm trong bucket R2 riêng tư dưới `cloud-save/v1/`. Giữ SQLite khi deploy lại và sao lưu SQLite cùng dữ liệu R2. Mỗi tài khoản giữ tối đa năm phiên bản được ghi nhận.
- File môi trường `~/.config/legend-cloud-save/service.env` có quyền `600`. `PUBLIC_BASE_URL=https://save.duongle.dev`. `R2_ACCOUNT_ID`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`, `R2_BUCKET` chỉ dùng phía server. Key triển khai lâu dài cần quyền đọc, ghi và xóa đối tượng trong bucket `legendblack`.
- Trong Google Cloud Console, tạo OAuth 2.0 client **Web application**. Thêm `https://save.duongle.dev/oauth/google/callback` vào **Authorized redirect URIs**. Cả Android và Windows dùng redirect URI này. Điền `GOOGLE_CLIENT_ID` và `GOOGLE_CLIENT_SECRET` trực tiếp trên server. Nếu consent screen đang ở Testing, thêm người kiểm thử vào Test users.
- Chạy `systemctl --user restart legend-cloud-save`. `https://save.duongle.dev/health` trả `oauthConfigured: true` khi đã nạp hai biến Google. Kiểm chứng bằng tài khoản test trước khi chuyển OAuth sang dùng công khai.

## Kiểm chứng trước khi phát hành

Chạy `python -m unittest discover -s cloud-save -v`. Test API dùng tài khoản Google giả lập và bucket trong bộ nhớ. Trên Android và Windows, đăng nhập Google thật, save trong game và xác nhận cloud nhận save khi game còn mở. Tắt mạng, lưu lại, đóng app và mở lại, bật mạng rồi kiểm save mới lên cloud. Khôi phục trên thiết bị thuộc nền tảng còn lại, lưu bản mới và thử lưu tiếp từ bản cũ trên máy đầu để kiểm thông báo xung đột. Kiểm cài đè APK production giữ ROM và `.sav`, rồi kiểm game trên thiết bị ARMv7.

Android update dùng cùng `applicationId` và chứng thư ký của v1.0.3. Quy trình GitHub Actions nhận hai APK nguồn DraStic qua `DRASTIC_CORE_APK_URL` và `DRASTIC_ARM32_APK_URL` hoặc một APK chứa hai ABI. Tag GitHub Latest dùng chung với Windows, vì vậy phát hành kèm asset Windows cùng tag để hai launcher tiếp tục nhận OTA.

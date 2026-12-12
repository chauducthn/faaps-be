# Bàn giao backend cho app mobile (phạm vi: sinh viên)

Cập nhật 12/12/2026. Chạy trên BE local.

Code nằm ở nhánh **`chauducthn-mobile`** của `faaps-be`, `faaps-fe` (web) và `faaps-docker`, chưa gộp vào `main`. **Đọc mục 0 trước.**

## 0. Việc team FE làm

Team FE tự làm được tất cả các việc dưới đây.

| # | Việc | Xem |
|---|---|---|
| 1 | Dựng BE local từ nhánh `chauducthn-mobile` | 0.1 |
| 2 | Tạo dự án Firebase, bật push | 0.2 |
| 3 | Cấu hình đăng nhập Google | 0.3 |
| 4 | Làm màn hình, đăng ký scheme `faaps://` | 3 đến 6 |
| 5 | Thử trên điện thoại thật | 0.4 |

**Chỉ cần liên hệ người tạo nhánh (`chauducthn`) khi:** muốn dùng chung khóa Google hoặc tài khoản gửi mail của dự án (gửi riêng, không qua git), muốn dữ liệu demo giống bản đang chạy, hoặc muốn gộp nhánh vào `main` và deploy server.

### 0.1. Dựng BE local

Cần Git, Docker Desktop và quyền đọc các repo FAAPS.

1. Tải `install.sh` từ repo `faaps-docker`, chạy `bash install.sh --branch chauducthn-mobile`. Repo nào không có nhánh này thì script lấy nhánh mặc định.
2. Nếu đã có sẵn thư mục dự án: `git checkout chauducthn-mobile` trong `faaps-be`, `faaps-fe`, `faaps-docker`, rồi chép `faaps-docker/docker-compose.yml` ra thư mục gốc.
3. Chạy `docker compose up -d --build` ở thư mục gốc. BE ở `http://localhost:8081`, web ở `http://localhost:8080`.

- **Mail:** muốn nhận mail thử, thêm `FAAPS_MAIL_ENABLED=true` vào `.env`. Mail hiện ở `http://localhost:8025` (Mailpit), không gửi ra ngoài.
- **Dữ liệu:** database mới chưa có môn học, cố vấn hay sinh viên mẫu. Tài khoản admin xem trong `faaps-docker/README.md`; admin import môn học và tạo tài khoản trên web.

### 0.2. Tạo dự án Firebase

1. Vào console.firebase.google.com, tạo dự án.
2. Thêm app Android (và iOS nếu có), đặt `google-services.json` / `GoogleService-Info.plist` vào app.
3. Project settings, Service accounts, **Generate new private key**.
4. Lưu file thành `secrets/firebase.json` ở thư mục gốc (cạnh `docker-compose.yml`).
5. Thêm vào `.env`: `FAAPS_FCM_CREDENTIALS_FILE=/run/faaps-secrets/firebase.json`
6. `docker compose up -d backend`.

File khóa là bí mật: **không đưa lên git**, không nhúng vào app. Trên iOS còn cần khóa APNs tải lên Firebase (phải có tài khoản Apple Developer).

### 0.3. Đăng nhập Google

1. Google Cloud Console (có thể dùng chính dự án Firebase), tạo OAuth client loại **Web application**.
2. Authorized redirect URI: `http://localhost:8081/login/oauth2/code/google`
3. Nếu màn hình xin quyền đang ở chế độ Testing, thêm email người thử vào Test users.
4. Tạo file `.env.oauth` ở thư mục gốc (không đưa lên git):

```
SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_GOOGLE_CLIENT_ID=<client id>
SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_GOOGLE_CLIENT_SECRET=<client secret>
SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_GOOGLE_REDIRECT_URI=http://localhost:8081/login/oauth2/code/google
```

5. `docker compose up -d backend`.

### 0.4. Danh sách cần thử

- [ ] Đăng nhập Google trọn vòng, cả người dùng cũ và người dùng mới (onboarding)
- [ ] Đặt lại mật khẩu từ mail, app mở đúng màn hình
- [ ] Nhận push khi app đang mở, chạy nền và đã đóng
- [ ] Đặt lịch hẹn, chat realtime, trợ lý AI, nhập bảng điểm

## 1. Trạng thái

| Việc | Trạng thái |
|---|---|
| F4: đăng nhập Google cho mobile | Đã làm. Chưa thử trọn vòng với tài khoản Google thật. |
| F5: hồ sơ và ảnh đại diện | Đã làm, đã thử upload. |
| API chức năng sinh viên đang có trên web | Đã có. Các API đọc đã gọi thử bằng phiên kiểu app. |
| Push notification (mục 6) | **Mới thêm.** Đã thử với máy chủ Firebase giả. Chưa gửi tới điện thoại thật. |
| Link đặt lại mật khẩu mở app (mục 3) | **Mới thêm.** Đã thử đến trang trung gian. Chưa thử mở app thật. |

App chỉ dành cho sinh viên: sau khi đăng nhập, nếu `role` khác `STUDENT` thì gọi logout và báo không hỗ trợ. BE không tự chặn advisor hoặc admin.

## 2. Kết nối, cookie, CSRF

- Base URL: `http://localhost:8081`
- Android: `adb reverse tcp:8081 tcp:8081`. Không dùng IP LAN vì Google không nhận redirect về IP LAN. Bản debug cần cho phép HTTP cleartext tới `localhost`.
- App cần cookie jar:
  - `JSESSIONID`: phiên, hết sau 30 phút không hoạt động.
  - `FAAPS_REFRESH_TOKEN`: 14 ngày, chỉ gửi tới `/api/auth/*`.
  - `XSRF-TOKEN`: mã CSRF.
- Gọi `GET /api/auth/csrf` trước. Mọi `POST`, `PUT`, `PATCH`, `DELETE` gửi header `X-XSRF-TOKEN` bằng giá trị cookie `XSRF-TOKEN`. Thiếu thì nhận `403 ACCESS_DENIED`.
- Gặp `401`: gọi `POST /api/auth/refresh` một lần rồi gọi lại. Nếu vẫn `401` thì về màn đăng nhập.
- Lỗi có dạng `{ "success": false, "code": "...", "message": "..." }`.

## 3. Đăng nhập và tài khoản

| Request | Body |
|---|---|
| `POST /api/auth/login` | `email*, password*` |
| `POST /api/auth/register` (201) | `fullName*, email*, password*, dateOfBirth*, studentCode*, phone*, curriculumVersionId` |
| `GET /api/auth/register/curriculums` | |
| `GET /api/auth/me` | |
| `POST /api/auth/refresh`, `POST /api/auth/logout` | |
| `POST /api/auth/forgot-password` | `email*`, app gửi thêm `"client": "mobile"` |
| `GET /api/auth/reset-password/validate?token=` | |
| `POST /api/auth/reset-password` | `token*, newPassword*` |
| `POST /api/auth/change-password` | `currentPassword, newPassword*` |

- **Mã sinh viên:** 2 chữ cái, khóa 01 đến 22, 4 chữ số (ví dụ `SE190001`). Khóa trong mã phải khớp khóa của chương trình học được chọn.
- **Mật khẩu:** đăng ký, đổi và reset dùng **chung một quy tắc**: 8 đến 72 ký tự, có chữ hoa, chữ thường, số và ký tự đặc biệt; không chứa mã sinh viên, tên hoặc phần trước `@` của email; không phải mật khẩu mặc định. Sai thì BE trả `400` kèm `message`.
- **`mustChangePassword: true`:** hiện màn đổi mật khẩu trước khi cho dùng tiếp. Lúc này không cần `currentPassword`.
- Đổi hoặc reset mật khẩu sẽ đăng xuất các thiết bị khác.
- **Quên mật khẩu:** xem mục riêng bên dưới.

### Quên mật khẩu (mở lại app)

1. Gọi `POST /api/auth/forgot-password` với `{ "email": "...", "client": "mobile" }`. Không có `client` thì mail chứa link web.
2. Mail chứa link `http://localhost:8081/api/auth/reset-password/open?token=...`. Mở trên điện thoại (đã chạy `adb reverse`), trang này tự chuyển sang app, và có nút "Mở ứng dụng FAAPS" nếu trình duyệt không tự chuyển.
3. App nhận `faaps://auth/reset-password?token=<48 ký tự hex>`.
4. Có thể kiểm tra token trước: `GET /api/auth/reset-password/validate?token=`.
5. Người dùng nhập mật khẩu mới, gọi `POST /api/auth/reset-password` với `{ "token", "newPassword" }`, rồi đưa về màn đăng nhập.

Token dùng một lần, hết hạn sau 30 phút.

### Đăng nhập Google

1. Tạo `verifier` ngẫu nhiên, 43 đến 128 ký tự trong `A-Z a-z 0-9 - . _ ~`, mới cho mỗi lần.
2. `challenge = base64url(SHA-256(verifier))`, không có `=`.
3. Mở trình duyệt hệ thống (Custom Tabs hoặc ASWebAuthenticationSession, không dùng WebView):
   `http://localhost:8081/oauth2/authorization/google?client=mobile&challenge=<challenge>`
4. BE chuyển về `faaps://auth/callback?code=<mã>` hoặc `?error=<mã lỗi>`. App phải đăng ký scheme `faaps`.
5. Trong 60 giây, gọi `POST /api/auth/mobile/exchange` với `{ "code", "verifier" }` (có CSRF). Mã chỉ dùng một lần. Kết quả giống `/api/auth/login`.

| Lỗi | Ý nghĩa |
|---|---|
| `400 INVALID_REQUEST` ở exchange | Mã sai, hết hạn, đã dùng, hoặc `verifier` không khớp |
| `403 ACCOUNT_INACTIVE` ở exchange | Tài khoản bị khóa |
| `google-email-unverified` | Email Google chưa xác minh |
| `account-disabled` | Tài khoản bị khóa |
| `google-account-conflict` | Email đã gắn tài khoản Google khác, hoặc không được liên kết tự động |
| `account-store-unavailable` | BE không truy cập được dữ liệu |
| `google-sign-in-failed` | Người dùng hủy hoặc Google từ chối |

### Người dùng mới (chưa có hồ sơ sinh viên)

Người đăng nhập Google lần đầu có thể chưa có hồ sơ: `GET /api/student/profile` trả `studentCode: null`. Khi đó hiện màn onboarding:

- `GET /api/student/onboarding/curriculums`
- `PUT /api/student/onboarding`: `studentCode*, dateOfBirth*, curriculumVersionId, phone`

## 4. API chức năng

`*` là bắt buộc. Đường dẫn bên dưới đều bắt đầu bằng `/api`.

**Hai điều dễ làm app lỗi:**
- `GET /student/advisor`, `GET /student/ai/roadmap` và `GET /student/curriculum` có thể trả `200` với **body rỗng** khi chưa có dữ liệu.
- Danh sách môn học: dùng `/student/courses/paged`, đừng tải toàn bộ `/student/courses`.

### Hồ sơ
| Request | Ghi chú |
|---|---|
| `GET /profile` | Có `avatarUrl`, `authProvider` |
| `PUT /profile` | `fullName*, phone, email, dateOfBirth` |
| `POST /profile/avatar` | multipart, field `file`; PNG, JPEG, WebP, GIF; tối đa 5 MB |
| `DELETE /profile/avatar` | |
| `GET /student/profile` | |
| `PUT /student/profile` | `fullName*, phone, email, studentCode, currentSemester` |
| `PUT /student/profile/curriculum` | `curriculumVersionId*` |
| `POST /student/profile/onboarding/complete` | |
| `GET, PUT /student/profile/flm-preferences` | `comboCode, englishPrep, musicalInstrument, physicalEducation` |
| `GET /major-groups` | |

`avatarUrl` là data URL base64, không phải link ảnh. Nên thu nhỏ ảnh trước khi upload. Nếu `authProvider` là `GOOGLE` thì ẩn ô đổi mật khẩu.

### Kết quả học tập, chương trình học
| Request | Ghi chú |
|---|---|
| `GET /student/transcript`, `/student/progress`, `/student/warnings` | |
| `GET /student/courses/paged?search&page&size`, `/student/courses/{id}` | |
| `GET /student/curriculum`, `/student/curriculum/courses` | |
| `GET /student/curriculum/block-plan` | |
| `GET /student/curriculum/block-plan/prerequisites`, `/equivalents` | |
| `PUT /student/curriculum/block-plan` | `courseCode, semesterNumber, blockCode, planMode, note` |
| `PUT /student/curriculum/block-plan/batch` | `upserts[], removeCodes[]` |
| `DELETE /student/curriculum/block-plan`, `.../{courseCode}` | |
| `GET /student/academic-blocks`, `/student/semesters` | |
| `GET, PUT /student/course-grades/{courseId}` | PUT: `scores, term, block` |
| `GET, PUT /student/study-journey` | `expectedGraduationTerm, expectedGraduationSemesterId, careerOrientation, targetJobRole, targetGpa` |

### Nhập bảng điểm
| Request | Ghi chú |
|---|---|
| `GET /student/transcript/imports/template.xlsx` | File mẫu |
| `POST /student/transcript/imports/preview` | multipart, field `file` |
| `POST /student/transcript/imports/ocr-preview` | multipart, ảnh hoặc PDF |
| `POST /student/transcript/imports/{id}/confirm?skipErrors=` | |
| `POST /student/transcript/imports/{id}/activate` | |
| `GET /student/transcript/imports`, `/{id}`, `/{id}/errors.xlsx` | |
| `DELETE /student/transcript/imports/{id}` | |

### Kế hoạch học tập
| Request | Ghi chú |
|---|---|
| `GET /student/study-plans`, `/{id}`, `/{id}/versions`, `/{id}/validate` | |
| `POST /student/study-plans` | `semesterId*, courseIds*[], planType` |
| `POST /student/study-plans/{id}/submit` | |
| `POST /student/study-plans/submit-roadmap` | `semesterCode, planType, courseIds[], terms[], comment` |
| `GET /student/course-learning-plans`, `/{id}`, `/{id}/versions` | |
| `POST /student/course-learning-plans` | `courseId*, tasks*[], learningGoal` |
| `PATCH /student/course-learning-plans/{planId}/tasks/{taskId}` | `completed` |

### Cố vấn và lịch hẹn
| Request | Ghi chú |
|---|---|
| `GET /student/advisor`, `/student/advisor-assignment` | |
| `POST /student/advisor-assignment-requests` | Xin phân công cố vấn |
| `GET, POST /student/advising-requests` | POST: `title*, description*`. Phải có cố vấn trước. |
| `GET /student/advising-requests/{id}` | |
| `POST /student/advising-requests/{id}/messages` | `content` |
| `PATCH /student/advising-requests/{id}/cancel` | |
| `GET /student/appointments/advisors` | |
| `GET /appointments/available-slots?date*&advisorId` | `date` là `yyyy-MM-dd` |
| `GET /student/appointments`, `/{id}` | |
| `POST /student/appointments` | `startTime*, reason*, consultationMode*, advisorId, endTime, advisingRequestId, preferredLocation` |
| `PUT /appointments/{id}/cancel` | `reason` |
| `PUT /appointments/{id}/reschedule` | `startTime*, endTime, reason` |
| `POST /student/appointments/history/delete` | `ids*[]` |
| `GET /student/appointments/{id}/report`, `/ratings` | |
| `POST /student/appointments/{id}/rating` | `overall, criterion1, criterion2, criterion3, comment` |
| `GET, POST /student/appointments/{id}/messages` | POST: `content` |
| `GET /student/appointments/{id}/messages/status` | |
| `POST /student/appointments/{id}/messages/typing` | `typing` |

### Thông báo
| Request | Ghi chú |
|---|---|
| `GET /student/notifications?unreadOnly&page&size` | |
| `GET /student/notifications/unread-count` | Gọi định kỳ để cập nhật số chưa đọc |
| `PATCH /student/notifications/{id}/read`, `/read-all` | |
| `DELETE /student/notifications` | |

### Trợ lý AI
| Request | Ghi chú |
|---|---|
| `GET, POST /student/ai/conversations` | POST: `title` |
| `DELETE /student/ai/conversations/{id}` | |
| `GET, POST /student/ai/conversations/{id}/messages` | POST: `content*, currentPage` |
| `POST /student/ai/conversations/{id}/messages/stream` | SSE, cùng body |
| `POST /student/ai/conversations/{id}/messages/upload?content&currentPage` | multipart, field `file` |
| `PATCH /student/ai/messages/{id}/feedback` | `wasHelpful, feedback` |
| `POST /student/ai/proposals/{id}/apply`, `/dismiss` | |
| `GET, POST /student/ai/roadmap` | |
| `POST /student/ai/roadmap/ai` | `goal, maxCreditsPerSemester, expectedGraduationSemesterId, orientation, targetGpa` |
| `GET /student/ai/roadmap/versions` | |
| `PUT /student/ai/roadmap/custom` | `basedOn, terms[], targetGpa, courseTargetScores` |
| `PUT /student/ai/roadmap/active` | `kind` |

**Stream:** mỗi sự kiện cách nhau một dòng trống, gồm `event:` và `data:` (JSON). `delta` nối thêm `text`; `reset` xóa phần đã hiện; `done` là kết quả cuối; `error` có `message`. Nếu thư viện HTTP không đọc được stream thì dùng API không stream.

## 5. Chat realtime (STOMP qua WebSocket)

- Kết nối `ws://localhost:8081/ws`, gửi kèm cookie `JSESSIONID`.
- Subscribe `/user/queue/appointments`. Client chỉ nhận, không `SEND`; gửi tin nhắn bằng REST.
- Lọc theo `appointmentId`. Các `type`: `typing`, `ai_typing`, `ai_delta` (`delta`, `messageId`), `ai_reset`, `session_ended` (`status`). Sự kiện có `message` là tin nhắn mới.
- Header `Origin`: để trống hoặc `http://localhost:8081` thì được. `Origin` kiểu scheme riêng (`faaps://...`) bị trả `403`.

## 6. Push notification (Firebase Cloud Messaging)

BE gửi push qua FCM, nên app dùng Firebase SDK để lấy **FCM token** (trên iOS cũng là token FCM, không phải token APNs).

| Request | Body | Khi nào gọi |
|---|---|---|
| `POST /api/student/devices` | `{ "token": "...", "platform": "ANDROID" }` hoặc `"IOS"` | Sau mỗi lần đăng nhập, và khi Firebase đổi token |
| `POST /api/student/devices/unregister` | `{ "token": "..." }` | **Trước** khi gọi logout |

- Đổi mật khẩu hoặc reset mật khẩu sẽ xóa mọi thiết bị đã đăng ký. App phải gọi lại `POST /api/student/devices` sau khi đổi mật khẩu.
- Một token chỉ thuộc tài khoản đăng ký sau cùng.
- BE đẩy các thông báo **mới** trong `GET /api/student/notifications`, trong vòng khoảng 15 giây. Thông báo tạo trước khi đăng ký thiết bị, đã đọc, hoặc cũ hơn 1 giờ thì không đẩy.
- **Tin nhắn chat trong lịch hẹn không có push**, vì chúng không nằm trong danh sách thông báo.

Nội dung push:

```json
{ "notification": { "title": "...", "body": "..." },
  "data": { "notificationId": "...", "type": "WARNING", "actionUrl": "/student/..." } }
```

`actionUrl` là đường dẫn của web (có thể rỗng), app tự ánh xạ sang màn hình tương ứng. Khi người dùng mở thông báo, gọi `PATCH /api/student/notifications/{notificationId}/read`.

## 7. Cấu hình BE

Cách bật push, Google và mail nằm ở mục 0.

**Database đã có từ trước** (không phải tạo mới): chạy một lần `faaps-be/sql/2026-12-12_mobile_push.sql` và `faaps-be/sql/2026-12-12_users_avatar_url_mediumtext.sql`.

| Biến | Mặc định | Ý nghĩa |
|---|---|---|
| `FAAPS_PUBLIC_URL` | `http://localhost:8081` | Địa chỉ BE mà điện thoại mở được, dùng trong mail |
| `FAAPS_FCM_CREDENTIALS_FILE` | trống | File khóa Firebase, trống thì push tắt |
| `FAAPS_MOBILE_REDIRECT_URI` | `faaps://auth/callback` | Nơi đăng nhập Google trả về app |
| `FAAPS_MOBILE_RESET_URI` | `faaps://auth/reset-password` | Nơi link đặt lại mật khẩu mở app |

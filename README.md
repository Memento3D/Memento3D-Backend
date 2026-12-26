# Memento3D Backend

API trung tâm của Memento3D: tài khoản, scan và dựng 3D, tùy chỉnh mô hình, đơn hàng, thanh toán, kho vật liệu, máy in và quy trình in resin. Web và app chỉ gọi backend này; backend gọi tiếp dịch vụ AI, kho lưu trữ file và cổng thanh toán.

Tài liệu chung của dự án (kiến trúc, nghiệp vụ, API, bảo mật, triển khai) nằm ở repo [Memento3D-Doc](https://github.com/Memento3D/Memento3D-Doc), thư mục `tai-lieu/`. README này chỉ ghi phần riêng của backend.

## Công nghệ

- Java 17 trở lên (`pom.xml` đặt 17; image Docker build và chạy bằng Temurin 25), Spring Boot 4.1.1.
- PostgreSQL + Flyway (migration V1 đến V32), Hibernate `ddl-auto: validate`.
- Redis (giới hạn tần suất, cache, danh sách chặn token), Kafka (tùy chọn, tắt bằng `KAFKA_ENABLED=false`), SSE cho realtime.
- Spring Security, JWT, OAuth2 Google. Spring Mail + Thymeleaf cho email.
- Cloudinary và Backblaze B2 (qua AWS S3 SDK) để lưu ảnh và mô hình.
- Cổng thanh toán VNPAY, MoMo, ZaloPay (sandbox) và tiền mặt khi nhận hàng.

## Cấu trúc

```text
Memento3D-Backend/
├── .env.example                Mẫu biến môi trường
└── memeto3D/                   Dự án Maven (tên thư mục giữ nguyên chính tả cũ)
    ├── Dockerfile              Build Maven + chạy JRE, user không phải root
    ├── docker-compose.yml      Postgres (cổng 5431), Redis (6379), backend
    ├── doc/                    Tài liệu chuyên sâu theo tính năng (xem bên dưới)
    ├── scripts/                Script PowerShell bảo trì (migration custom print, B2, catalog)
    └── src/
        ├── main/java/com/memento3d/<module>/{api,application,domain,infrastructure}
        ├── main/resources/application.yml
        ├── main/resources/db/migration/V*.sql
        ├── main/resources/templates/        Template email
        └── test/java/com/memento3d/...      Test, chia theo module
```

Các module: `identity`, `address`, `scans`, `quality`, `reconstruction`, `models`, `modelreview`, `customization`, `assets`, `products`, `cart`, `pricing`, `quotation`, `orders`, `payment`, `entitlement`, `printjob`, `printers`, `material`, `warehouse`, `inventory`, `notification`, `analytics`, `admin`, `operations`, `shared`. Trách nhiệm từng module xem tài liệu Kiến trúc.

## Chạy ở máy dev

Yêu cầu: JDK 17+, Docker. Không cần cài Maven.

```powershell
cd memeto3D
Copy-Item .env.example .env         # đặt POSTGRES_PASSWORD và JWT_SECRET trước, rồi sửa theo hướng dẫn bên dưới
docker compose up -d postgres redis
.\mvnw.cmd spring-boot:run          # macOS/Linux: ./mvnw spring-boot:run
```

Tối thiểu trong `.env` khi dev:

```properties
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5431/<POSTGRES_DB>?sslmode=disable
SPRING_DATASOURCE_USERNAME=<POSTGRES_USER>
SPRING_DATASOURCE_PASSWORD=<POSTGRES_PASSWORD>
JWT_SECRET=<openssl rand -hex 32>
KAFKA_ENABLED=false
APP_FRONTEND_URL=http://localhost:5173
```

- Swagger: `http://localhost:8080/swagger-ui.html`.
- Backend tự đọc `./.env` và `./memeto3D/.env`. **Không** để file này trỏ vào database production khi chạy ở máy: Flyway sẽ chạy migration lên database đó.
- Chưa cấu hình `MAIL_HOST` thì link xác thực email và đặt lại mật khẩu được in ra log.
- `SEED_DEMO_DATA=true` tạo dữ liệu và tài khoản demo cho từng vai trò (xem `shared/config/InventoryDataSeeder.java`). Chỉ dùng với database local.
- Không có GPU: bật `AI_MOCK_ENABLED=true` và `AI_MOCK_OUTPUT_ID=<id một model_outputs có sẵn>` để giả lập dựng 3D.

- Muốn chạy cả backend trong Docker: `docker compose up -d --build`. Backend khi đó dùng Postgres và Redis trong compose, không dùng `DB_*`.

Hướng dẫn đầy đủ (web, app, AI, lỗi thường gặp): tài liệu `06-cai-dat-moi-truong-dev.md`. Danh sách biến: `07-bien-moi-truong.md`.

## Kiểm thử

```powershell
cd memeto3D
.\mvnw.cmd test        # unit + integration test trên H2, không cần Postgres
.\mvnw.cmd verify      # thêm báo cáo JaCoCo tại target/site/jacoco/index.html
```

Test dùng H2 và tắt Flyway, nên migration mới phải được thử trên Postgres thật trước khi merge.

## Quy tắc nghiệp vụ quan trọng

Tóm tắt, chi tiết trong tài liệu `03-nghiep-vu-don-hang-thanh-toan.md`:

- Ba loại đơn: giỏ hàng, custom print (từ mô hình của khách, xưởng báo giá), chế tác từ scan (cần `quoteId`).
- Sản phẩm có `requires_personal_model = true` (mặc định từ V32) không mua được qua giỏ hàng.
- Đơn chỉ được xác nhận khi đã thanh toán, hoặc là đơn COD còn giao dịch tiền mặt mở; đơn COD phải xác nhận thu tiền trước khi chuyển `DELIVERED`/`COMPLETED`; không hủy riêng giao dịch tiền mặt.
- Đơn chưa thanh toán quá 24 giờ bị hủy tự động.

## Triển khai

- Hiện tại: Render build từ `memeto3D/Dockerfile`, database Neon, Redis Upstash.
- Phương án một VPS bằng Docker Compose: repo `Memento3D-Devops`, thư mục `vps/`.
- Biến bắt buộc ở môi trường thật: `JWT_SECRET`, thông tin database, `MAIL_*`, `APP_FRONTEND_URL`, `CORS_ALLOWED_ORIGINS`, `OAUTH2_REDIRECT_URI`. Luôn để `SEED_DEMO_DATA=false`.

Chi tiết: tài liệu `10-trien-khai.md` và `09-bao-mat.md`.

## Tài liệu chuyên sâu trong repo

`memeto3D/doc/` giữ các ghi chú kỹ thuật theo tính năng, viết lúc làm tính năng đó (xem [memeto3D/doc/README.md](memeto3D/doc/README.md)). Khi có mâu thuẫn với code, code và tài liệu chung là nguồn đúng.

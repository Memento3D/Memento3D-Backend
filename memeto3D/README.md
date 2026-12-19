# memeto3D

Dự án Maven của Memento3D Backend. Hướng dẫn chạy, kiểm thử và cấu trúc nằm ở [README của repo](../README.md). Tài liệu chung của dự án nằm ở repo `Memento3D-Doc`, thư mục `tai-lieu/`.

```powershell
docker compose up -d postgres redis
.\mvnw.cmd spring-boot:run
.\mvnw.cmd test
```

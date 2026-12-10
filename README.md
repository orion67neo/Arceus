# AutoFlowBot

Ứng dụng Android (Kotlin + Jetpack Compose Material 3 + AccessibilityService) tự động hóa quy trình tải cấu hình từ server, tải/cài đặt APK hoặc mở CH Play, tự bấm xác nhận cài đặt, mở ứng dụng đích và chạy tuần tự chuỗi thao tác UI không cần root.

## Cấu trúc chính

- [DefaultConfig.kt](app/src/main/java/com/autoflowbot/config/DefaultConfig.kt): Chứa toàn bộ giá trị mặc định đóng gói sẵn trong APK (`DEFAULT_REMOTE_CONFIG_URL`, `DEFAULT_DOWNLOAD_URL`, `DEFAULT_TARGET_PACKAGE`, `DEFAULT_STEP_DELAY_MS`, `DEFAULT_STEPS_JSON`).
- [BotStep.kt](app/src/main/java/com/autoflowbot/model/BotStep.kt): Schema JSON và `BotSchemaParser` kiểm tra cú pháp cho 9 action (`wait`, `click_text`, `click_id`, `input_text`, `swipe`, `click_coord`, `back`, `home`, `launch_app`).
- [BotRepository.kt](app/src/main/java/com/autoflowbot/data/BotRepository.kt): Lưu cấu hình bằng Jetpack `DataStore` (tự nạp `DefaultConfig` ở lần chạy đầu) và đồng bộ trạng thái/log qua `StateFlow`.
- [RemoteConfigClient.kt](app/src/main/java/com/autoflowbot/data/RemoteConfigClient.kt): Tải Remote Config JSON bằng `OkHttp`, tự nhận diện link `.apk` trực tiếp hay link CH Play/web, và tải file `.apk` có theo dõi tiến độ.
- [ApkInstallerHelper.kt](app/src/main/java/com/autoflowbot/installer/ApkInstallerHelper.kt): Gọi trình cài đặt APK qua `FileProvider` (`application/vnd.android.package-archive`), mở link ngoài, và mở ứng dụng đích.
- [BotEngine.kt](app/src/main/java/com/autoflowbot/engine/BotEngine.kt): Bộ máy chạy quy trình tự động trên luồng nền Coroutines, hỗ trợ dừng khẩn cấp (`emergencyStop()`).
- [BotAccessibilityService.kt](app/src/main/java/com/autoflowbot/service/BotAccessibilityService.kt): Dịch vụ Trợ năng kết nối với `BotEngine`.
- [MainActivity.kt](app/src/main/java/com/autoflowbot/ui/MainActivity.kt) & [MainViewModel.kt](app/src/main/java/com/autoflowbot/ui/MainViewModel.kt): Giao diện Material 3 một màn hình cuộn tiếng Việt.

## Cách build APK

1. Mở thư mục dự án trong **Android Studio** (JDK 17, Android SDK Platform 35).
2. Chỉnh giá trị mặc định tại `app/src/main/java/com/autoflowbot/config/DefaultConfig.kt` nếu muốn đóng gói sẵn link/kịch bản vào APK.
3. Chạy **Build > Build Bundle(s) / APK(s) > Build APK(s)** hoặc `./gradlew assembleDebug` (nếu đã sinh Gradle Wrapper).

## Lưu ý khi cài APK ngoài trên Android 13+

Khi cài đặt APK ngoài cửa hàng Play Store, Android 13+ có thể khóa công tắc bật **Trợ năng (Accessibility)**. Vào **Cài đặt → Ứng dụng → AutoFlowBot → biểu tượng 3 chấm (góc trên phải) → Cho phép cài đặt bị hạn chế (Allow restricted settings)**, sau đó quay lại bật Quyền Trợ năng.

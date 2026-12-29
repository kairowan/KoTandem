# @name@ iOS

在 Apple Silicon Mac 上安装完整 Xcode、iOS 模拟器运行时和 JDK 17 或更高版本。首次使用请先打开 Xcode 完成组件安装，并在 **Window → Devices and Simulators** 中创建一台 iPhone。

1. 按[根目录说明](../README.md)在第一终端启动后端。
2. 在工程根目录执行 `./build.sh run-ios`。脚本优先选择已启动的 iPhone，也可用 `IOS_SIMULATOR_UDID` 指定设备。只编译应用用 `./build.sh ios`。
3. 也可直接打开 [@AppPrefix@.xcodeproj](@AppPrefix@.xcodeproj)，选中 **@AppPrefix@** 和 iPhone 模拟器，按 **⌘R**。Xcode 构建阶段会调用 Gradle 编译共享 UI。
4. 输入同一演示令牌，点击 **Call backend**。模拟器通过 `http://127.0.0.1:@port@` 访问 Mac 上的后端。

共享界面位于 `mobile/src/commonMain`，`mobile/src/iosMain` 将它挂载到 UIKit。真机需要配置签名和可访问的 HTTPS 服务地址。单独导出客户端 SDK 才需使用 `./build.sh xcframework`。

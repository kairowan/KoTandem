# @name@ iOS Shell

本目录提供与 `:client` KMP 共享模块对接的最小 SwiftUI 应用骨架。

## 1. 导出 XCFramework

在工程根目录执行：

```sh
./build.sh xcframework
```

产物位于：`../client/build/XCFrameworks/release/@Framework@.xcframework`。

## 2. 在 Xcode 中接入

1. 在 Xcode 中新建 iOS App（SwiftUI 生命周期），将 `Sources/` 下的三个 `.swift` 文件加入目标。
2. 将 `@Framework@.xcframework` 拖入目标的 **Frameworks, Libraries, and Embedded Content**（静态库选 **Do Not Embed**）。
3. 启动本地原生后端（默认监听 `http://127.0.0.1:8080`），在 iOS Simulator 中运行即可直接联调。

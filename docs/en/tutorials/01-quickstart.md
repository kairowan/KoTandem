# Tutorial 01: Build a Full-Stack App in 5 Minutes

In this chapter, you will scaffold a complete KoTandem full-stack project from scratch: a **zero-JVM Kotlin/Native backend** on one side, and a **KMP client sharing contracts and offline logic (plus an Android App and an iOS SwiftUI shell)** on the other — all with two CLI commands.

> [!TIP]
> **Prerequisites**: JDK 17+ (only required on the build machine for Gradle and codegen; the production server needs no JVM) and Python 3. Building Native/iOS on macOS requires Xcode; building the Android APK requires an installed Android SDK.

## Step 1: Scaffold the Full-Stack Workspace in One Command

From the root of the KoTandem repository, run `kotandem init` with `--preset fullstack` to generate all 5 modules together:

```sh
./kotandem init ../my-shop --package dev.example.shop --preset fullstack
cd ../my-shop
```

The generated layout maps every layer cleanly to a dedicated module:

```text
my-shop/
├── contract/   # Shared contract: @RpcMethod / @Get interfaces, DTOs, constraints & contract.json baseline
├── server/     # Kotlin/Native backend: Services, typed repositories, SQL migrations & Main.kt
├── client/     # KMP shared library: JVM / Native / iOS / XCFramework + offline cache & write queue
├── android/    # Android Application host: RoomLocalStore + Keystore + WorkManager + MainActivity
├── ios/        # iOS SwiftUI shell wired to the exported MyShopClient.xcframework
├── config/     # application.yaml server configuration
├── kotandem.yaml
└── build.sh
```

> [!NOTE]
> Need a backend-only or library-only workspace? Replace `--preset fullstack` with `--preset kmp-mobile`, `--preset backend --db postgres`, or the default `minimal` layout. You can also preview combinations visually in the [Online Project Initializer](../../../initializer/?lang=en).

## Step 2: Understand the Minimal End-to-End Call Path

Open the generated `contract/src/commonMain/kotlin/dev/example/shop/contract/api/GreetingApi.kt` — the entire shared contract is just a few lines of plain Kotlin:

```kotlin title="contract/src/commonMain/kotlin/dev/example/shop/contract/api/GreetingApi.kt"
package dev.example.shop.contract.api

import io.kotandem.contract.codec.ReadOnly
import io.kotandem.contract.codec.RpcMethod

interface GreetingApi {
    @RpcMethod("v1.greeting.hello") // @tip: Stable route name written into `contract.json`; both client and server share `POST /rpc/v1.greeting.hello`
    @ReadOnly // @tip: Marks the operation as side-effect-free for contract metadata, OpenAPI export, and client retry policies
    suspend fun hello(name: String): String // @tip: Generates `RemoteGreetingApi` suspend client proxy and `bindGreetingApi` server router at compile time with zero reflection
}
```

During compilation, KoTandem's code generator scans this interface and produces glue code for both sides **without runtime reflection**:

1. **Client proxy `RemoteGreetingApi`**: generated into `:client` so mobile/desktop code simply calls `greetings.hello("Android")`.
2. **Server route binder `bindGreetingApi`**: generated into `:server` to deserialize requests, run boundary validation, and invoke your `GreetingService`.
3. **Contract manifest `contract.json`**: drives compatibility gating, OpenAPI 3.1 export, and TypeScript / Swift SDK generation.

Now look at the native server entry point `server/src/nativeMain/kotlin/dev/example/shop/server/bootstrap/Main.kt` — zero framework boilerplate:

```kotlin title="server/src/nativeMain/kotlin/dev/example/shop/server/bootstrap/Main.kt"
fun main(args: Array<String>) = kotandemApplication(args) { // @tip: Native application entry: loads `config/application.yaml`, runs startup preflight, and manages graceful shutdown
    val token = configuration.demoToken(server) // @tip: Reads demo bearer token from `KOTANDEM_TOKEN` environment variable and never logs it
    install { installGeneratedModules() } // @tip: Compile-time static DI module wiring with zero runtime classpath scanning
    routes(authenticate = { if (it == token) Principal("demo") else null }) { services -> // @tip: Deny-by-default authentication boundary; unauthenticated calls are rejected automatically
        bindGreetingApi { services[greetingKey] }
    }
}
```

## Step 3: Generate Your First Vertical Feature Slice

Real applications need more than `Greeting`. Run `generate feature --full` to scaffold **contract, server service, entity/repository, SQL migration, KMP offline client facade, dual-end tests, and `Main.kt` route wiring** in one shot:

```sh
../KoTandem/kotandem generate feature product --full
```

This creates and wires 9 ready-to-build files:

- `contract/.../ProductApi.kt` & `ProductDto.kt`: shared API interface and DTO
- `server/.../ProductService.kt`: server implementation with boundary validation
- `server/.../ProductEntity.kt` & `ProductRepository.kt`: declarative entity and typed repository
- `server/sql/002_create_products.sql`: transactional `BEGIN; ... COMMIT;` schema migration
- `client/.../ProductClient.kt`: KMP facade pre-wired with `OfflineRepository` and `OfflineWriteQueue`
- `client/.../ProductClientTest.kt` & `server/.../ProductServiceTest.kt`: unit tests for both ends

## Step 4: Build Native Backend and Mobile Artifacts

Run the generated `./build.sh` inside `my-shop/`:

:::tabs
=== Build Native Backend + Tests
```sh title="macOS / Linux Workstation"
./build.sh # @tip: Links standalone zero-JVM `server.kexe`, checks contract compatibility, and runs KMP client unit tests
```
=== Package Android APK
```sh title="Requires Android SDK"
./build.sh android # @tip: Loads AGP only when `-PkoAndroid=true` is passed, producing `android/build/outputs/apk/debug/android-debug.apk`
```
=== Export iOS XCFramework
```sh title="macOS + Xcode"
./build.sh xcframework # @tip: Compiles `iosArm64` + `iosSimulatorArm64` and packages static `MyShopClient.xcframework`
```
:::

## Step 5: Launch the Native Server & Send a Request

Export a temporary demo token and launch the freshly linked native binary (on Linux, replace `macosArm64` with `linuxX64`):

```sh
export KOTANDEM_TOKEN="$(openssl rand -hex 32)"
./server/build/bin/macosArm64/debugExecutable/server.kexe 8080 &
```

Once the JSON log prints `server.ready`, call your new `product` endpoint with `curl` (or open the [Online Debugger](../../../debugger/?lang=en)):

```sh
curl -sS -X POST "http://127.0.0.1:8080/rpc/v1.product.get" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $KOTANDEM_TOKEN" \
  -d '{"id":"sku-001"}'
```

Response:

```json
{"id":"sku-001","name":"sku-001"}
```

You can also install `android-debug.apk` onto an Android emulator — it points to `http://10.0.2.2:8080` by default and demonstrates Room offline-first reads plus WorkManager background sync out of the box.

---

**Next Chapter**: [Tutorial 02: Write One Contract — RPC, HTTP Groups, Validation & Business Errors](02-shared-contract.md) →

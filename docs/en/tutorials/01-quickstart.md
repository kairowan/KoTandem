# Tutorial 01: Build a Full-Stack App in 5 Minutes

Generate a Kotlin/Native backend and two mobile apps that share a Compose Multiplatform UI. Use JDK 17 or later on the development machine. The local server command uses the JVM to shorten the edit cycle.

## Step 1. Generate and run the project

Download the SDK archive and its checksum from [GitHub Releases](https://github.com/kairowan/KoTandem/releases). Verify and extract it, then run these commands from the SDK directory.

```sh
./kotandem init ../my-shop --package dev.example.shop --preset fullstack
cd ../my-shop
export KOTANDEM_TOKEN="$(openssl rand -hex 16)"
printf '%s' "$KOTANDEM_TOKEN" | pbcopy  # macOS
./build.sh run
```

Leave the server running. In a second terminal, change into the same `my-shop` directory. Both apps render the Compose screen in `mobile/src/commonMain`.

- **Android** Open the project root containing `settings.gradle.kts` in Android Studio. Install SDK Platform 37 and Platform-Tools, let Gradle sync, and start an emulator in Device Manager. Run `./build.sh run-android` to forward the port, install, and launch. For the IDE Run button, first run `adb reverse tcp:18080 tcp:18080` and select the `android` app.
- **iOS** Install full Xcode and create an iPhone simulator on an Apple Silicon Mac. Run `./build.sh run-ios` or open `ios/MyShop.xcodeproj`, select the simulator and press **⌘R**.

Paste the same temporary token into the app and tap **Call backend**. Check the server with `curl http://127.0.0.1:18080/healthz`. On Linux, use `wl-copy` in place of `pbcopy`.

```text
my-shop/
├── contract/   # GreetingApi, contract.json
├── server/     # GreetingService, SQL, JVM + Kotlin/Native
├── client/     # GreetingClient, offline cache, XCFramework
├── mobile/     # commonMain → GreetingApp, GreetingScreen, GreetingState
├── android/    # MainActivity, Room, Keystore, WorkManager
├── ios/        # MyShop.xcodeproj
├── config/
├── kotandem.yaml
└── build.sh
```

## Step 2: Understand the Minimal End-to-End Call Path

Open the generated `contract/src/commonMain/kotlin/dev/example/shop/contract/api/GreetingApi.kt` — the entire shared contract is just a few lines of plain Kotlin:

```kotlin title="contract/src/commonMain/kotlin/dev/example/shop/contract/api/GreetingApi.kt"
package dev.example.shop.contract.api

import io.kotandem.contract.codec.RpcMethod

interface GreetingApi {
    @RpcMethod("v1.greeting.hello") // @tip: Stable route name written into `contract.json`; both client and server share `POST /rpc/v1.greeting.hello`
    suspend fun hello(name: String): String // @tip: Generates `RemoteGreetingApi` suspend client proxy and `bindGreetingApi` server router at compile time with zero reflection
}
```

During compilation, KoTandem's code generator scans this interface and produces glue code for both sides **without runtime reflection**:

1. **Client proxy `RemoteGreetingApi`**: generated into `:client` so mobile/desktop code simply calls `greetings.hello("Android")`.
2. **Server route binder `bindGreetingApi`**: generated into `:server` to deserialize requests, run boundary validation, and invoke your `GreetingService`.
3. **Contract manifest `contract.json`**: drives compatibility gating, OpenAPI 3.1 export, and TypeScript / Swift SDK generation.

Now look at the native server entry point `server/src/commonMain/kotlin/dev/example/shop/server/bootstrap/Main.kt` — zero framework boilerplate:

```kotlin title="server/src/commonMain/kotlin/dev/example/shop/server/bootstrap/Main.kt"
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

The nine files cover the contract, server, storage, client and tests.

- `contract/.../ProductApi.kt` & `ProductDto.kt`: shared API interface and DTO
- `server/.../ProductService.kt`: server implementation with boundary validation
- `server/.../ProductEntity.kt` & `ProductRepository.kt`: declarative entity and typed repository
- `server/sql/002_create_products.sql`: transactional `BEGIN; ... COMMIT;` schema migration
- `client/.../ProductClient.kt`: KMP facade pre-wired with `OfflineRepository` and `OfflineWriteQueue`
- `client/.../ProductClientTest.kt` & `server/.../ProductServiceTest.kt`: unit tests for both ends

Repeat the command to reuse matching files and the existing migration number. Adding `--full` to a basic feature upgrades untouched service and test stubs. The CLI stops before writing if it finds a conflicting edit.

Only `getProduct` is exposed. The in-memory repository starts empty, so a lookup returns `NOT_FOUND` until you add a record. See `ProductServiceTest.kt` for examples of saving and deleting records. To use a database, review and apply the migration and inject `GeneratedProductRepository(database)` into the service.

By default, `cachedProduct` falls back to a valid entry for the same account only on transient failures such as timeouts. Authentication failures and missing records propagate to the caller.

## Step 4. Build and test

Run these commands from the generated project root. Android and iOS build commands leave the apps uninstalled. Use the launch commands in Step 1 to run them.

```sh
./build.sh fast          # JVM tests
./build.sh               # Native server + client tests
./build.sh android       # Android debug APK
./gradlew :mobile:testAndroidHostTest  # shared UI state tests
./build.sh ios           # iOS Simulator .app
./build.sh xcframework   # standalone client SDK
```

---

**Next Chapter**: [Tutorial 02: Write One Contract — RPC, HTTP Groups, Validation & Business Errors](02-shared-contract.md) →

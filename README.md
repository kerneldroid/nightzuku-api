# Nightzuku API

Kotlin-first privileged IPC protocol, client SDK, dual-wire `ContentProvider`, Rust PTY/process-group bridge (`rish`), and standalone server runtime for [Nightzuku](https://github.com/kerneldroid/Nightzuku).

**Latest release:** [`13.2.2`](https://github.com/kerneldroid/nightzuku-api/releases/tag/v13.2.2) · [Maven Central](https://central.sonatype.com/artifact/io.github.kerneldroid/api/13.2.2) · [GitHub Packages](https://github.com/kerneldroid?tab=packages&repo_name=nightzuku-api) · [Developer Wiki](https://github.com/kerneldroid/nightzuku-api/wiki)

## Modules

| Module | Artifact | Purpose |
| :--- | :--- | :--- |
| `:api` | `io.github.kerneldroid:api` | `NightClient`, `NightSession`, `NightDiagnostics`, `NightBinderWrapper`, `NightSystemProperties`, and `rikka.shizuku.*` compatibility layer. |
| `:provider` | `io.github.kerneldroid:provider` | Dual-wire `NightProvider` / `ShizukuProvider` with kernel `callingUid` checks and multi-process signaling. |
| `:rish` | `io.github.kerneldroid:rish` | Interactive PTY shell and `setsid` process-group spawner (`librish.so`, Rust Edition 2024). |
| `:shared` | `io.github.kerneldroid:shared` | `NightProtocol` v2 constants, `LargeExecCodec` (FD-pipe transport up to 4 MiB), and `LegacyParcelCodec`. |
| `:aidl` | `io.github.kerneldroid:aidl` | AIDL definitions (`IShizukuService`, `IShizukuApplication`, `IShizukuServiceConnection`, `IRemoteProcess`). |
| `:server-shared` | — | Embeddable privileged server core (`Service`, `NightServiceEndpoint`, `UserServiceManager`, `TransactGuard`). |
| `:server` | — | Concrete standalone `app_process` runtime (`NightzukuServerService`, `ServerStarter`, `ProviderBinderClient`). |

## Installation

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.kerneldroid:api:13.2.2")
    implementation("io.github.kerneldroid:provider:13.2.2")
    implementation("io.github.kerneldroid:rish:13.2.2") // optional: PTY / setsid spawner
}
```

`:aidl` and `:shared` are transitive dependencies of `:api`. For GitHub Packages or local `mavenLocal()` setup, see [Getting Started](https://github.com/kerneldroid/nightzuku-api/wiki/Getting-Started).

## Quick Start

**1. `AndroidManifest.xml`**

```xml
<uses-permission android:name="kerneldroid.nightzuku.permission.API" />

<application>
    <provider
        android:name="kerneldroid.nightzuku.api.NightProvider"
        android:authorities="${applicationId}.nightzuku;${applicationId}.shizuku"
        android:enabled="true"
        android:exported="true"
        android:multiprocess="false"
        android:permission="android.permission.INTERACT_ACROSS_USERS_FULL" />
</application>
```

**2. Connect & Execute**

```kotlin
NightClient.connectFast(context)
NightClient.addBinderReceivedListenerSticky {
    if (NightClient.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
        val res = NightClient.execFast(arrayOf("id"))
        println(res.outputText)
    } else {
        NightClient.requestPermission(1001)
    }
}
```

## Documentation

Full developer reference is maintained in the [Wiki](https://github.com/kerneldroid/nightzuku-api/wiki):

- [Getting Started](https://github.com/kerneldroid/nightzuku-api/wiki/Getting-Started) — Maven setup, manifest, multi-process, R8 rules
- [Client API](https://github.com/kerneldroid/nightzuku-api/wiki/Client-API) — `NightClient`, `execFast`, `execAsync`, `newProcess`, `NightBinderWrapper`, `NightSystemProperties`
- [UserService](https://github.com/kerneldroid/nightzuku-api/wiki/UserService) — Binding, peeking, unbinding, lifecycle & security
- [Protocol & Wire Format](https://github.com/kerneldroid/nightzuku-api/wiki/Protocol-and-Wire-Format) — `NightProtocol` v2, `LargeExecCodec`, `LegacyParcelCodec`, provider contract
- [Server & Rish](https://github.com/kerneldroid/nightzuku-api/wiki/Server-and-Rish) — `:server-shared`, `:server`, `:rish`, building & testing

## Building

Requires JDK 21, Android SDK 37 (`build-tools 37.0.0`, NDK `29.0.14206865`), Rust 1.85+ with Android targets, and `cargo-ndk`.

```bash
cp local.properties.example local.properties
./gradlew testDebugUnitTest build
cargo test --manifest-path rust/Cargo.toml --locked
```

## Credits & License

- Original Shizuku API architecture by [RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API).
- Selected PTY relay, `HostProcess`, `UserServiceManager`, and death-handling refinements adapted from [d4rken-org/porter-api](https://github.com/d4rken-org/porter-api) (Apache-2.0 / MIT).

Licensed under the [MIT License](LICENSE).

# lean-pq Java bindings

Java bindings for JDK 8 and later, providing [leanVM](https://github.com/leanEthereum/leanVM)'s post-quantum signatures
and their zkVM-backed aggregation:

- **leanXMSS**: stateful. A key signs at unsigned 32-bit leaf indices; never sign two different
  messages at the same leaf index.
- **leanSPHINCS**: stateless. A key is its 32-byte seed, signs at most 2^30 messages, and signs
  deterministically.

Both schemes use 32-byte public keys and sign 32-byte messages. Signatures are plain `byte[]`
values: 2404 bytes for leanXMSS and 7740 bytes for leanSPHINCS. An `Aggregate` proves that each
listed public key signed its message, across both schemes, and can absorb earlier aggregates
recursively.

The library uses JNA to call the Rust native ABI. The JAR runs on the class path on JDK 8 and
later, and exposes the named module `org.ethereum.leanpq` on JDK 9 and later. Use
try-with-resources for `XmssSecretKey`, `SphincsSecretKey`, and `Aggregate`.

## Install from JitPack

In java-tron's `crypto/build.gradle`, use the fork's JitPack coordinates. Pin `<tag-or-commit>`
to a revision containing the JDK 8/17 build.

```groovy
repositories {
    mavenCentral()
    maven { url 'https://jitpack.io' }
}
dependencies {
    implementation 'com.github.Federico2014:lean-pq-bindings:<tag-or-commit>'
}
```

JitPack builds from the selected Git revision and bundles Linux x86_64, Linux ARM64 and a
universal macOS library in one JAR. Use a revision that includes the macOS packaging change
to run on macOS 13 or later with the same JitPack dependency. The older `657a29c` build
bundles the two Linux architectures.

## Install from Maven Central

The Central coordinates are `io.github.crate-crypto:lean-pq`. The version matches the release
tag (`vX.Y.Z` is `X.Y.Z`). Version 0.11.1 requires JDK 25. For JDK 8 or 17, use a release that
includes the JNA binding.

Gradle (Kotlin DSL):

<!-- x-release-please-start-version -->
```kotlin
dependencies {
    implementation("io.github.crate-crypto:lean-pq:0.11.1")
}
```
<!-- x-release-please-end -->

Maven:

<!-- x-release-please-start-version -->
```xml
<dependency>
  <groupId>io.github.crate-crypto</groupId>
  <artifactId>lean-pq</artifactId>
  <version>0.11.1</version>
</dependency>
```
<!-- x-release-please-end -->

## Native-access permission

JDK 8 and JDK 17 can load the bindings without JVM flags. On JDK 24 and later, pass
`--enable-native-access=ALL-UNNAMED` for a class-path application, or grant access to
`com.sun.jna,org.ethereum.leanpq` for a modular application.

## Native library

The full-platform release bundles all four entries. JitPack bundles the Linux and macOS entries.

| Platform | Resource in the jar |
| --- | --- |
| Linux x86_64, glibc 2.17 or newer (CPU with AVX2 and PCLMULQDQ) | `org/ethereum/leanpq/native/linux-x86_64/liblean_pq_native.so` |
| Linux aarch64, glibc 2.17 or newer | `org/ethereum/leanpq/native/linux-aarch64/liblean_pq_native.so` |
| macOS arm64 and x86_64 (one universal library; x86_64 needs AVX2 and PCLMULQDQ) | `org/ethereum/leanpq/native/macos-universal/liblean_pq_native.dylib` |
| Windows x86_64 (Windows 10 or newer; CPU with AVX2 and PCLMULQDQ) | `org/ethereum/leanpq/native/windows-x86_64/lean_pq_native.dll` |

On Linux and macOS, first use copies the library into a new owner-only directory under
`java.io.tmpdir`, loads it, and deletes the copy; that directory must allow executable mappings.
Windows cannot delete a loaded DLL, so there the library is installed once per build as
`%LOCALAPPDATA%\lean-pq\native\<SHA-256 of the DLL>\lean_pq_native.dll` and reused by later JVMs
only while its bytes match the jar's copy; a missing or different file is rewritten atomically.
Each release adds one directory there, which can be deleted while no JVM uses it. The DLL is built
for `x86_64-pc-windows-gnu` and imports only DLLs that ship with Windows, so it needs no Visual C++
or MinGW runtime. Other platforms, including musl-based Linux and Windows on arm64, fail with an
error naming the platform.

To load a different build instead, set `-Dlean.pq.native.path=/path/to/liblean_pq_native.so`
(or `.dylib`, or `lean_pq_native.dll`) before first use; the bundled libraries are then ignored. Build one with
`cargo build --locked --release -p lean-pq-native` from the repository root.

## Build and test

Build with JDK 17, Rust stable and the bundled Gradle wrapper. Install JDK 8 alongside JDK 17
to run the suite on both JVMs.

```sh
bindings/java/gradlew -p bindings/java test
bindings/java/gradlew -p bindings/java test -PleanPqTestJavaVersion=8
```

The test task builds the shared `lean_pq_native` library in release mode (debug builds of leanVM
prove roughly 30x slower) and supplies its path through `-Dlean.pq.native.path`. One aggregation
takes seconds and roughly 1.6 GB of memory.

`bindings/java/gradlew -p bindings/java jar` bundles the freshly built host library only. To bundle prebuilt
libraries instead, pass `-PleanPqNativeDir=DIR`, where `DIR/<platform>/` holds the library for each
platform in the table above; `scripts/build-native.sh <platform> DIR` builds one (the Linux builds
need [Zig 0.15.2](https://ziglang.org/download/) and
`cargo install --locked --version 0.23.2 cargo-zigbuild`. The macOS build uses native tools
on a Mac or Zig on Linux. The Windows build needs Windows with Git Bash, the
`x86_64-pc-windows-gnu` Rust target and MinGW-w64's `gcc` and `objdump` on `PATH`). Local builds have version `0.0.0-SNAPSHOT`; `-Pversion=X.Y.Z` overrides it.

`scripts/consumer-smoke.sh [GRADLE_ARGS...]` installs the JAR in a throwaway Maven repository
and runs an independent consumer using its bundled native library. It signs, verifies and
aggregates with both schemes. Set `LEAN_PQ_SMOKE_JAVA_HOME` to choose the JVM and
`LEAN_PQ_SMOKE_MODULE=true` to test the module path. Set `LEAN_PQ_SMOKE_MAVEN_REPO`
to consume an already published artifact from an isolated Maven repository. On Windows (under
Git Bash), the script also checks DLL cache reuse.

## Releasing

`.github/workflows/release.yml` publishes on every `vX.Y.Z` tag: `java-native` builds and checks
each platform's library, and `java-publish` bundles all four in the jar, runs the consumer smoke
against it, then signs and uploads it to the Central Portal, releasing it once the Portal validates
the deployment. A version can be published only once.

One-time setup, with the `io.github.crate-crypto` namespace verified on
[central.sonatype.com](https://central.sonatype.com/publishing/namespaces):

1. Generate a Portal user token: sign in to the Central Portal, open
   <https://central.sonatype.com/usertoken>, press **Generate User Token**, and copy the username
   and password it shows once.
2. Generate a signing key and publish its public half:

   ```sh
   gpg --quick-generate-key "lean-pq release signing <maintainer@example.org>" rsa4096 sign 2y
   gpg --list-secret-keys --keyid-format long    # note the 40-hex-digit fingerprint
   gpg --armor --export FINGERPRINT > lean-pq-signing.asc
   ```

   Upload `lean-pq-signing.asc` at <https://keys.openpgp.org/upload> and confirm the verification
   e-mail so the key is published with its identity (or
   `gpg --keyserver keys.openpgp.org --send-keys FINGERPRINT`, then request verification on that
   site). Central looks the key up there to check signatures.
3. Export the private key, ASCII-armored:

   ```sh
   gpg --armor --export-secret-keys FINGERPRINT
   ```

4. Add the repository secrets (Settings → Secrets and variables → Actions):

   | Secret | Value |
   | --- | --- |
   | `MAVEN_CENTRAL_USERNAME` | the user token's username |
   | `MAVEN_CENTRAL_PASSWORD` | the user token's password |
   | `SIGNING_KEY` | the whole exported private key, including the `BEGIN`/`END` lines |
   | `SIGNING_PASSWORD` | the key's passphrase |

The workflow passes them to the [`com.vanniktech.maven.publish`](https://vanniktech.github.io/gradle-maven-publish-plugin/central/)
Gradle plugin as `ORG_GRADLE_PROJECT_mavenCentralUsername`, `ORG_GRADLE_PROJECT_mavenCentralPassword`,
`ORG_GRADLE_PROJECT_signingInMemoryKey` and `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword`.
Builds without `signingInMemoryKey` skip signing. Before the key expires, extend it with
`gpg --quick-set-expire FINGERPRINT 2y`, upload the public key again, and update `SIGNING_KEY`.

## Sign and verify

```java
import org.ethereum.leanpq.*;

try (XmssSecretKey xmss = XmssSecretKey.fromSeed(seed32);
     SphincsSecretKey sphincs = SphincsSecretKey.fromSeed(otherSeed32)) {
    byte[] xmssSignature = xmss.sign(message32, 7);
    boolean xmssValid = LeanPq.xmssVerify(xmss.publicKey(), message32, xmssSignature);

    byte[] sphincsSignature = sphincs.sign(message32);
    boolean sphincsValid = LeanPq.sphincsVerify(sphincs.publicKey(), message32, sphincsSignature);
}
```

leanXMSS keys are stateful: persist your own durable high-water leaf index alongside
`XmssSecretKey.toBytes()` and advance it before publishing a signature. `prepare(leafIndex)`
precomputes signing state ahead of time. Secret-key bytes are secret material: the 32-byte
leanXMSS seed or the 32-byte leanSPHINCS seed.

## Aggregation

`LeanPq.aggregate(children, xmss, sphincs)` verifies every raw signature before proving, accepts
at most 16 children, and runs one proof at a time per process. `toBytes()` encodes the proof
alone, as leanVM encodes it: send the claims alongside it, or let the receiver rebuild them, as
Ethereum does from its validator bitfields. `Aggregate.fromBytes(bytes, xmssClaims, sphincsClaims)`
verifies the proof against exactly the claims you pass, in any order (a repeated claim counts
once), and throws `LeanPqException` for any other set of claims or bytes that are not a proof, so
every `Aggregate` is proven. `LeanPq.setup()` moves the one-time guest build ahead of the first
proof; calling it is optional and idempotent.

```java
import java.util.Collections;
import java.util.List;
import org.ethereum.leanpq.*;

try (Aggregate leaf = LeanPq.aggregate(
         Collections.emptyList(),
         Collections.singletonList(new SignedMessage(xmss.publicKey(), message32, xmss.sign(message32, 7))),
         Collections.singletonList(new SignedMessage(sphincs.publicKey(), message32, sphincs.sign(message32))));
     Aggregate root = LeanPq.aggregate(Collections.singletonList(leaf), Collections.emptyList(), Collections.emptyList());
     // The bytes are the proof alone: the receiver supplies the claims it expects.
     Aggregate received = Aggregate.fromBytes(
         root.toBytes(),
         Collections.singletonList(new SignatureClaim(xmss.publicKey(), message32)),
         Collections.singletonList(new SignatureClaim(sphincs.publicKey(), message32)))) {
    List<SignatureClaim> xmssClaims = received.xmssClaims();
    List<SignatureClaim> sphincsClaims = received.sphincsClaims();
}
```

The native ABI in [`../native`](../native) is an internal implementation detail shared by
managed-language bindings, not a stable C API.

#!/bin/sh
# Install to a throwaway Maven repository and run a fresh consumer against the jar's bundled native.
# Arguments go to the publishing build (for example -Pversion or -PleanPqNativeDir).
# JAVA_HOME selects the Gradle JVM, LEAN_PQ_SMOKE_JAVA_HOME the consumer JVM.
# Set LEAN_PQ_SMOKE_MODULE=true to run on the module path with a Java 9+ consumer.
# LEAN_PQ_SMOKE_MAVEN_REPO selects an existing Maven repository containing the artifact to test.
set -eu

script_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
gradle=${GRADLE:-gradle}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
runtime_home=${LEAN_PQ_SMOKE_JAVA_HOME:-${JAVA_HOME:-}}
jdk_bin=${JAVA_HOME:+$JAVA_HOME/bin/}
runtime_bin=${runtime_home:+$runtime_home/bin/}
modular=${LEAN_PQ_SMOKE_MODULE:-false}
windows=false
if command -v cygpath >/dev/null 2>&1; then
    windows=true
    # Gradle and the JVM are Windows programs: hand them C:/... paths, which Git Bash accepts too.
    work=$(cygpath -m "$work")
    jdk_bin=${JAVA_HOME:+$(cygpath -u "$JAVA_HOME")/bin/}
    runtime_bin=${runtime_home:+$(cygpath -u "$runtime_home")/bin/}
fi
repo="${LEAN_PQ_SMOKE_MAVEN_REPO:-$work/repo}"
consumer="$work/consumer"
group=io.github.crate-crypto
artifact=lean-pq
for arg in "$@"; do
    case "$arg" in
        -PjitpackGroup=*) group=${arg#*=} ;;
        -PjitpackArtifact=*) artifact=${arg#*=} ;;
    esac
done
if [ -z "${LEAN_PQ_SMOKE_MAVEN_REPO:-}" ]; then
    "$gradle" -p "$script_dir/.." publishToMavenLocal -Dmaven.repo.local="$repo" "$@"
fi
artifact_dir="$repo/$(printf '%s' "$group" | tr '.' '/')/$artifact"
version=$(find "$artifact_dir" -mindepth 1 -maxdepth 1 -type d -exec basename {} \;)
published="$artifact_dir/$version/$artifact-$version.jar"
echo "published $group:$artifact:$version; bundled natives:"
"${jdk_bin}jar" tf "$published" | grep -E '^org/ethereum/leanpq/native/[^/]+/(lib)?lean_pq_native\.'

mkdir -p "$consumer/src/main/java/consumer"
cat > "$consumer/settings.gradle.kts" <<EOF
rootProject.name = "consumer"
dependencyResolutionManagement {
    repositories {
        maven { url = uri("$repo") }
        mavenCentral { content { includeModule("net.java.dev.jna", "jna") } }
    }
}
EOF
cat > "$consumer/build.gradle.kts" <<EOF
plugins { application }
dependencies { implementation("$group:$artifact:$version") }
tasks.compileJava { options.release.set(8) }
application { mainClass = "consumer.Main" }
EOF
if [ "$modular" = true ]; then
    cat >> "$consumer/build.gradle.kts" <<'EOF'
tasks.compileJava { options.release.set(9) }
application { mainModule = "consumer" }
EOF
    cat > "$consumer/src/main/java/module-info.java" <<'EOF'
module consumer {
    requires org.ethereum.leanpq;
}
EOF
fi
cat > "$consumer/src/main/java/consumer/Main.java" <<'EOF'
package consumer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.ethereum.leanpq.Aggregate;
import org.ethereum.leanpq.LeanPq;
import org.ethereum.leanpq.SignatureClaim;
import org.ethereum.leanpq.SignedMessage;
import org.ethereum.leanpq.SphincsSecretKey;
import org.ethereum.leanpq.XmssSecretKey;

public final class Main {
    public static void main(String[] args) throws Exception {
        check(System.getProperty("lean.pq.native.path") == null, "lean.pq.native.path must not be set");

        byte[] message = filled(0x42);
        byte[] other = filled(0x43);
        try (XmssSecretKey xmss = XmssSecretKey.fromSeed(filled(1));
             SphincsSecretKey sphincs = SphincsSecretKey.fromSeed(filled(2))) {
            byte[] xmssSignature = xmss.sign(message, 0);
            check(LeanPq.xmssVerify(xmss.publicKey(), message, xmssSignature), "leanXMSS signature must verify");
            check(!LeanPq.xmssVerify(xmss.publicKey(), other, xmssSignature), "leanXMSS signature must not verify another message");
            byte[] sphincsSignature = sphincs.sign(message);
            check(LeanPq.sphincsVerify(sphincs.publicKey(), message, sphincsSignature), "leanSPHINCS signature must verify");
            check(!LeanPq.sphincsVerify(sphincs.publicKey(), other, sphincsSignature), "leanSPHINCS signature must not verify another message");

            List<SignatureClaim> xmssClaims = Collections.singletonList(new SignatureClaim(xmss.publicKey(), message));
            List<SignatureClaim> sphincsClaims = Collections.singletonList(new SignatureClaim(sphincs.publicKey(), message));
            try (Aggregate aggregate = LeanPq.aggregate(
                     Collections.emptyList(),
                     Collections.singletonList(new SignedMessage(xmss.publicKey(), message, xmssSignature)),
                     Collections.singletonList(new SignedMessage(sphincs.publicKey(), message, sphincsSignature)));
                 Aggregate received = Aggregate.fromBytes(aggregate.toBytes(), xmssClaims, sphincsClaims)) {
                check(received.xmssClaims().equals(xmssClaims), "aggregate must attest the leanXMSS claim");
                check(received.sphincsClaims().equals(sphincsClaims), "aggregate must attest the leanSPHINCS claim");
            }
        }

        System.out.println("Java " + System.getProperty("java.version") + " loaded "
            + LeanPq.class.getProtectionDomain().getCodeSource().getLocation());
        Path maps = Paths.get("/proc/self/maps");
        if (Files.exists(maps)) {
            String mapped = Files.readAllLines(maps).stream()
                .filter(line -> line.contains("liblean_pq_native"))
                .map(line -> line.substring(line.indexOf('/')))
                .findFirst()
                .orElseThrow(() -> new AssertionError("liblean_pq_native is not mapped"));
            System.out.println("native library mapped from " + mapped);
        }
        System.out.println("signed and verified with leanXMSS and leanSPHINCS, aggregated both");
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
EOF

"$gradle" -p "$consumer" installDist
lib="$consumer/build/install/consumer/lib"
cmp "$published" "$lib/$artifact-$version.jar"
run_consumer() {
    set --
    java_version=$("${runtime_bin}java" -version 2>&1 | sed -n '1s/.*version "\([0-9][0-9]*\).*/\1/p')
    if [ "${java_version:-1}" -ge 24 ]; then
        if [ "$modular" = true ]; then
            set -- --enable-native-access=com.sun.jna,org.ethereum.leanpq --illegal-native-access=deny
        else
            set -- --enable-native-access=ALL-UNNAMED --illegal-native-access=deny
        fi
    fi
    if [ "$modular" = true ]; then
        "${runtime_bin}java" "$@" --module-path "$lib" -m consumer/consumer.Main
    else
        "${runtime_bin}java" "$@" -cp "$lib/*" consumer.Main
    fi
}
run_consumer
if [ "$windows" = true ]; then
    # Windows cannot delete a loaded DLL, so Native.java installs it once per build under
    # %LOCALAPPDATA%\lean-pq\native\<sha256>\; a second JVM must reuse that copy, not add another.
    dll=org/ethereum/leanpq/native/windows-x86_64/lean_pq_native.dll
    (cd "$work" && "${jdk_bin}jar" xf "$published" "$dll")
    digest=$(sha256sum "$work/$dll" | cut -d ' ' -f 1)
    cache="$(cygpath -u "$LOCALAPPDATA")/lean-pq/native/$digest"
    test "$(ls -A "$cache")" = lean_pq_native.dll
    cmp "$work/$dll" "$cache/lean_pq_native.dll"
    installed=$(stat -c '%i %Y' "$cache/lean_pq_native.dll")
    run_consumer
    test "$(ls -A "$cache")" = lean_pq_native.dll
    test "$(stat -c '%i %Y' "$cache/lean_pq_native.dll")" = "$installed"
    echo "both runs loaded the cached $(cygpath -w "$cache/lean_pq_native.dll")"
fi
echo "consumer ran against $group:$artifact:$version"

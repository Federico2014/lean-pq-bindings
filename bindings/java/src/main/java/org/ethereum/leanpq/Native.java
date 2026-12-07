package org.ethereum.leanpq;

import com.sun.jna.Memory;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;

/** Maps the native ABI through JNA without exposing native addresses in the public API. */
final class Native {
    static final int PUBLIC_KEY_LENGTH = 32;
    static final int MESSAGE_LENGTH = 32;
    static final int SEED_LENGTH = 32;
    static final int XMSS_SIGNATURE_LENGTH = 2404;
    static final int SPHINCS_SIGNATURE_LENGTH = 7740;

    static final int CLAIM_LENGTH = PUBLIC_KEY_LENGTH + MESSAGE_LENGTH;

    private static final int OK = 0;
    private static final int CHECKED_ERROR = 1;
    private static final long U32_MAX = 0xffff_ffffL;
    private static final String NATIVE_PATH_PROPERTY = "lean.pq.native.path";
    private static final String DEFAULT_ERROR = "native lean-pq operation failed";

    private Native() {}

    static void setup() {
        check(Abi.lpq_setup());
    }

    /** Returns {@code bytes} after checking it is non-null and exactly {@code length} bytes long. */
    static byte[] requireLength(byte[] bytes, int length, String name) {
        Objects.requireNonNull(bytes, name);
        if (bytes.length != length) {
            throw new IllegalArgumentException(name + " must be exactly " + length + " bytes, got " + bytes.length);
        }
        return bytes;
    }

    static Pointer xmssGenerate() {
        return handle(Abi::lpq_xmss_secret_key_generate);
    }

    static Pointer xmssFromBytes(byte[] bytes) {
        try (Memory input = copy(bytes)) {
            return handle(out -> Abi.lpq_xmss_secret_key_from_bytes(input, bytes.length, out));
        }
    }

    static byte[] xmssToBytes(Pointer key) {
        return buffer(out -> Abi.lpq_xmss_secret_key_to_bytes(key, out));
    }

    static byte[] xmssPublicKey(Pointer key) {
        return buffer(out -> Abi.lpq_xmss_secret_key_public_key(key, out));
    }

    static void xmssPrepare(Pointer key, long leafIndex) {
        check(Abi.lpq_xmss_secret_key_prepare(key, u32(leafIndex, "leafIndex")));
    }

    static byte[] xmssSign(Pointer key, byte[] message, long leafIndex) {
        int leaf = u32(leafIndex, "leafIndex");
        try (Memory input = copy(message)) {
            return buffer(out -> Abi.lpq_xmss_secret_key_sign(key, input, message.length, leaf, out));
        }
    }

    static boolean xmssVerify(byte[] publicKey, byte[] message, byte[] signature) {
        return verify(Abi::lpq_xmss_verify, publicKey, message, signature);
    }

    static void destroyXmss(Pointer pointer) {
        Abi.lpq_xmss_secret_key_destroy(pointer);
    }

    static Pointer sphincsGenerate() {
        return handle(Abi::lpq_sphincs_secret_key_generate);
    }

    static Pointer sphincsFromSeed(byte[] seed) {
        try (Memory input = copy(seed)) {
            return handle(out -> Abi.lpq_sphincs_secret_key_from_seed(input, seed.length, out));
        }
    }

    static Pointer sphincsFromBytes(byte[] bytes) {
        try (Memory input = copy(bytes)) {
            return handle(out -> Abi.lpq_sphincs_secret_key_from_bytes(input, bytes.length, out));
        }
    }

    static byte[] sphincsToBytes(Pointer key) {
        return buffer(out -> Abi.lpq_sphincs_secret_key_to_bytes(key, out));
    }

    static byte[] sphincsPublicKey(Pointer key) {
        return buffer(out -> Abi.lpq_sphincs_secret_key_public_key(key, out));
    }

    static byte[] sphincsSign(Pointer key, byte[] message) {
        try (Memory input = copy(message)) {
            return buffer(out -> Abi.lpq_sphincs_secret_key_sign(key, input, message.length, out));
        }
    }

    static boolean sphincsVerify(byte[] publicKey, byte[] message, byte[] signature) {
        return verify(Abi::lpq_sphincs_verify, publicKey, message, signature);
    }

    static void destroySphincs(Pointer pointer) {
        Abi.lpq_sphincs_secret_key_destroy(pointer);
    }

    /** Records are concatenated {@code pk|msg|sig} entries of the scheme's fixed record width. */
    static Pointer aggregate(List<Pointer> children, byte[] xmss, byte[] sphincs) {
        long xmssCount = xmss.length / (CLAIM_LENGTH + XMSS_SIGNATURE_LENGTH);
        long sphincsCount = sphincs.length / (CLAIM_LENGTH + SPHINCS_SIGNATURE_LENGTH);
        try (Memory childPointers = pointerArray(children);
             Memory xmssRecords = copy(xmss);
             Memory sphincsRecords = copy(sphincs)) {
            return handle(out -> Abi.lpq_aggregate_create(childPointers, children.size(),
                xmssRecords, xmssCount, sphincsRecords, sphincsCount, out));
        }
    }

    /** Claims are concatenated 64-byte {@code pk|msg} records. */
    static Pointer aggregateFromBytes(byte[] bytes, byte[] xmssClaims, byte[] sphincsClaims) {
        try (Memory proof = copy(bytes);
             Memory xmssRecords = copy(xmssClaims);
             Memory sphincsRecords = copy(sphincsClaims)) {
            return handle(out -> Abi.lpq_aggregate_from_bytes(proof, bytes.length,
                xmssRecords, xmssClaims.length / CLAIM_LENGTH, sphincsRecords, sphincsClaims.length / CLAIM_LENGTH, out));
        }
    }

    static byte[] aggregateToBytes(Pointer aggregate) {
        return buffer(out -> Abi.lpq_aggregate_to_bytes(aggregate, out));
    }

    /** Returns concatenated 64-byte {@code pk|msg} records. */
    static byte[] xmssClaims(Pointer aggregate) {
        return buffer(out -> Abi.lpq_aggregate_xmss_claims(aggregate, out));
    }

    /** Returns concatenated 64-byte {@code pk|msg} records. */
    static byte[] sphincsClaims(Pointer aggregate) {
        return buffer(out -> Abi.lpq_aggregate_sphincs_claims(aggregate, out));
    }

    static void destroyAggregate(Pointer pointer) {
        Abi.lpq_aggregate_destroy(pointer);
    }

    /**
     * Loads {@code -Dlean.pq.native.path} when set; otherwise extracts the library bundled in this jar
     * for the current platform and loads it: from a private temporary directory on Linux and macOS,
     * from a per-user cache on Windows.
     */
    private static NativeLibrary loadLibrary() {
        String override = System.getProperty(NATIVE_PATH_PROPERTY);
        if (override != null && !override.trim().isEmpty()) {
            return NativeLibrary.getInstance(Paths.get(override).toAbsolutePath().toString());
        }
        String platform = bundledPlatform();
        String library;
        switch (platform) {
            case "macos-universal":
                library = "liblean_pq_native.dylib";
                break;
            case "windows-x86_64":
                library = "lean_pq_native.dll";
                break;
            default:
                library = "liblean_pq_native.so";
        }
        try (InputStream bundled = Native.class.getResourceAsStream("native/" + platform + "/" + library)) {
            if (bundled == null) {
                throw new IllegalStateException("this lean-pq jar bundles no native library for " + platform
                    + "; set -D" + NATIVE_PATH_PROPERTY + " to a lean-pq native library built for this platform");
            }
            if (platform.equals("windows-x86_64")) {
                return lookupBundled(cachedLibrary(readBytes(bundled), library), platform);
            }
            // createTempDirectory makes an owner-only directory on POSIX file systems.
            Path directory = Files.createTempDirectory("lean-pq-");
            Path file = directory.resolve(library);
            try {
                Files.copy(bundled, file);
                return lookupBundled(file, platform);
            } finally {
                // The loaded library stays mapped after its file is removed, so nothing is left behind.
                Files.deleteIfExists(file);
                Files.deleteIfExists(directory);
            }
        } catch (IOException error) {
            throw new UncheckedIOException("could not extract the bundled lean-pq native library", error);
        }
    }

    private static NativeLibrary lookupBundled(Path file, String platform) {
        try {
            return NativeLibrary.getInstance(file.toAbsolutePath().toString());
        } catch (UnsatisfiedLinkError error) {
            throw new IllegalStateException("could not load the bundled lean-pq native library for " + platform
                + " (Linux builds need glibc 2.17 or newer); set -D" + NATIVE_PATH_PROPERTY
                + " to a lean-pq native library built for this system", error);
        }
    }

    /**
     * Windows cannot delete a loaded DLL, so the library is installed once per distinct build as
     * {@code %LOCALAPPDATA%\lean-pq\native\<SHA-256 of the library>\<library>} and reused by every
     * later JVM. An existing copy is used only if its bytes equal the bundled library; otherwise a
     * fresh copy is written beside it and moved into place atomically.
     */
    private static Path cachedLibrary(byte[] bytes, String library) throws IOException {
        String digest;
        try {
            digest = hex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        Path root = localAppData != null && !localAppData.trim().isEmpty()
            ? Paths.get(localAppData)
            : Paths.get(System.getProperty("user.home"), "AppData", "Local");
        Path directory = root.resolve("lean-pq").resolve("native").resolve(digest);
        Path file = directory.resolve(library);
        if (hasContent(file, bytes)) {
            return file;
        }
        Files.createDirectories(directory);
        Path partial = Files.createTempFile(directory, library, ".partial");
        try {
            Files.write(partial, bytes);
            try {
                Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException error) {
                // Another JVM may have installed the same library meanwhile and now holds it loaded.
                if (!hasContent(file, bytes)) {
                    throw error;
                }
            }
        } finally {
            Files.deleteIfExists(partial);
        }
        return file;
    }

    private static boolean hasContent(Path file, byte[] bytes) throws IOException {
        return Files.isRegularFile(file) && Files.size(file) == bytes.length && Arrays.equals(Files.readAllBytes(file), bytes);
    }

    /** Names the jar's native resource directory for this JVM's platform. */
    private static String bundledPlatform() {
        String os = System.getProperty("os.name", "");
        String arch = System.getProperty("os.arch", "");
        boolean x86_64 = arch.equals("amd64") || arch.equals("x86_64");
        if (os.startsWith("Mac OS X")) {
            // One universal library carries both the x86_64 and arm64 slices.
            return "macos-universal";
        }
        if (os.equals("Linux") && x86_64) {
            return "linux-x86_64";
        }
        if (os.equals("Linux") && arch.equals("aarch64")) {
            return "linux-aarch64";
        }
        if (os.startsWith("Windows") && x86_64) {
            return "windows-x86_64";
        }
        throw new IllegalStateException("lean-pq bundles native libraries for Linux x86_64 and aarch64 (glibc), macOS"
            + " (x86_64 and arm64) and Windows x86_64, not " + os + " " + arch + "; set -D" + NATIVE_PATH_PROPERTY
            + " to a lean-pq native library built for this platform");
    }

    private static byte[] readBytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    static String hex(byte[] bytes) {
        String digits = "0123456789abcdef";
        char[] result = new char[bytes.length * 2];
        for (int index = 0; index < bytes.length; index++) {
            int value = bytes[index] & 0xff;
            result[index * 2] = digits.charAt(value >>> 4);
            result[index * 2 + 1] = digits.charAt(value & 0xf);
        }
        return new String(result);
    }

    private interface Verify {
        int call(Pointer publicKey, long publicKeyLength, Pointer message, long messageLength,
                 Pointer signature, long signatureLength);
    }

    private static boolean verify(Verify function, byte[] publicKey, byte[] message, byte[] signature) {
        try (Memory key = copy(publicKey); Memory msg = copy(message); Memory sig = copy(signature)) {
            int status = function.call(key, publicKey.length, msg, message.length, sig, signature.length);
            if (status == CHECKED_ERROR) {
                return false;
            }
            check(status);
            return true;
        }
    }

    private static Pointer handle(ToIntFunction<Pointer> function) {
        try (Memory out = new Memory(com.sun.jna.Native.POINTER_SIZE)) {
            check(function.applyAsInt(out));
            Pointer result = out.getPointer(0);
            if (result == null) {
                throw new LeanPqException("native operation returned a null handle");
            }
            return result;
        }
    }

    private static byte[] buffer(ToIntFunction<Pointer> function) {
        try (Memory out = allocateBuffer()) {
            check(function.applyAsInt(out));
            return readBuffer(out);
        }
    }

    private static Memory allocateBuffer() {
        return new Memory(com.sun.jna.Native.POINTER_SIZE + com.sun.jna.Native.SIZE_T_SIZE);
    }

    private static byte[] readBuffer(Pointer out) {
        Pointer data = out.getPointer(0);
        long length = out.getLong(com.sun.jna.Native.POINTER_SIZE);
        try {
            if (length < 0 || length > Integer.MAX_VALUE || (length != 0 && data == null)) {
                throw new LeanPqException("native buffer is invalid (length: " + length + ")");
            }
            return length == 0 ? new byte[0] : data.getByteArray(0, (int) length);
        } finally {
            Abi.lpq_buffer_free(data, length);
        }
    }

    private static void check(int status) {
        if (status != OK) {
            // Rust stores its diagnostic in thread-local storage. Read it on the failing call's thread.
            try (Memory out = allocateBuffer()) {
                if (Abi.lpq_last_error(out) == OK) {
                    String message = new String(readBuffer(out), StandardCharsets.UTF_8);
                    if (!message.trim().isEmpty()) {
                        throw new LeanPqException(message);
                    }
                }
            }
            throw new LeanPqException(DEFAULT_ERROR);
        }
    }

    private static Memory copy(byte[] bytes) {
        if (bytes.length == 0) {
            return null;
        }
        Memory copy = new Memory(bytes.length);
        copy.write(0, bytes, 0, bytes.length);
        return copy;
    }

    private static Memory pointerArray(List<Pointer> pointers) {
        if (pointers.isEmpty()) {
            return null;
        }
        int pointerSize = com.sun.jna.Native.POINTER_SIZE;
        Memory result = new Memory((long) pointerSize * pointers.size());
        for (int index = 0; index < pointers.size(); index++) {
            result.setPointer((long) index * pointerSize, pointers.get(index));
        }
        return result;
    }

    private static int u32(long value, String name) {
        if (value < 0 || value > U32_MAX) {
            throw new IllegalArgumentException(name + " must fit an unsigned 32-bit integer");
        }
        return (int) value;
    }

    /** Direct-mapped declarations from lean_pq_native.h. All supported targets have 64-bit size_t. */
    private static final class Abi {
        static {
            if (com.sun.jna.Native.SIZE_T_SIZE != Long.BYTES) {
                throw new UnsupportedOperationException("lean-pq requires a 64-bit native ABI");
            }
            com.sun.jna.Native.register(Abi.class, loadLibrary());
        }

        static native int lpq_setup();
        static native int lpq_last_error(Pointer out);
        static native void lpq_buffer_free(Pointer data, long length);

        static native int lpq_xmss_secret_key_generate(Pointer out);
        static native int lpq_xmss_secret_key_from_bytes(Pointer data, long length, Pointer out);
        static native int lpq_xmss_secret_key_to_bytes(Pointer key, Pointer out);
        static native int lpq_xmss_secret_key_public_key(Pointer key, Pointer out);
        static native int lpq_xmss_secret_key_prepare(Pointer key, int leaf);
        static native int lpq_xmss_secret_key_sign(Pointer key, Pointer message, long length, int leaf, Pointer out);
        static native void lpq_xmss_secret_key_destroy(Pointer key);
        static native int lpq_xmss_verify(Pointer publicKey, long publicKeyLength, Pointer message, long messageLength,
                                          Pointer signature, long signatureLength);

        static native int lpq_sphincs_secret_key_generate(Pointer out);
        static native int lpq_sphincs_secret_key_from_seed(Pointer seed, long length, Pointer out);
        static native int lpq_sphincs_secret_key_from_bytes(Pointer data, long length, Pointer out);
        static native int lpq_sphincs_secret_key_to_bytes(Pointer key, Pointer out);
        static native int lpq_sphincs_secret_key_public_key(Pointer key, Pointer out);
        static native int lpq_sphincs_secret_key_sign(Pointer key, Pointer message, long length, Pointer out);
        static native void lpq_sphincs_secret_key_destroy(Pointer key);
        static native int lpq_sphincs_verify(Pointer publicKey, long publicKeyLength, Pointer message, long messageLength,
                                             Pointer signature, long signatureLength);

        static native int lpq_aggregate_create(Pointer children, long childCount, Pointer xmss, long xmssCount,
                                               Pointer sphincs, long sphincsCount, Pointer out);
        static native int lpq_aggregate_from_bytes(Pointer data, long length, Pointer xmssClaims, long xmssCount,
                                                   Pointer sphincsClaims, long sphincsCount, Pointer out);
        static native int lpq_aggregate_to_bytes(Pointer aggregate, Pointer out);
        static native int lpq_aggregate_xmss_claims(Pointer aggregate, Pointer out);
        static native int lpq_aggregate_sphincs_claims(Pointer aggregate, Pointer out);
        static native void lpq_aggregate_destroy(Pointer aggregate);
    }
}

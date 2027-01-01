#include <jni.h>
#include <stddef.h>
#include <stdint.h>
#include <fcntl.h>
#include <unistd.h>

namespace {

const uint32_t kSha256K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u,
    0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
    0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu,
    0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
    0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
    0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u,
    0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u,
    0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
    0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
};

const uint32_t kSha256InitialState[8] = {
    0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
    0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
};

inline uint32_t RotateRight(uint32_t value, uint32_t bits) {
    return (value >> bits) | (value << (32 - bits));
}

void Sha256Transform(uint32_t state[8], const uint8_t block[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
        w[i] = (static_cast<uint32_t>(block[i * 4]) << 24) |
               (static_cast<uint32_t>(block[i * 4 + 1]) << 16) |
               (static_cast<uint32_t>(block[i * 4 + 2]) << 8) |
               static_cast<uint32_t>(block[i * 4 + 3]);
    }
    for (int i = 16; i < 64; ++i) {
        const uint32_t s0 = RotateRight(w[i - 15], 7) ^ RotateRight(w[i - 15], 18) ^ (w[i - 15] >> 3);
        const uint32_t s1 = RotateRight(w[i - 2], 17) ^ RotateRight(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    uint32_t a = state[0], b = state[1], c = state[2], d = state[3];
    uint32_t e = state[4], f = state[5], g = state[6], h = state[7];
    for (int i = 0; i < 64; ++i) {
        const uint32_t s1 = RotateRight(e, 6) ^ RotateRight(e, 11) ^ RotateRight(e, 25);
        const uint32_t ch = (e & f) ^ (~e & g);
        const uint32_t temp1 = h + s1 + ch + kSha256K[i] + w[i];
        const uint32_t s0 = RotateRight(a, 2) ^ RotateRight(a, 13) ^ RotateRight(a, 22);
        const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        const uint32_t temp2 = s0 + maj;

        h = g;
        g = f;
        f = e;
        e = d + temp1;
        d = c;
        c = b;
        b = a;
        a = temp1 + temp2;
    }
    state[0] += a;
    state[1] += b;
    state[2] += c;
    state[3] += d;
    state[4] += e;
    state[5] += f;
    state[6] += g;
    state[7] += h;
}

void ToHex(const uint8_t digest[32], char hex[65]) {
    static const char kHexDigits[] = "0123456789abcdef";
    for (int i = 0; i < 32; ++i) {
        hex[i * 2] = kHexDigits[digest[i] >> 4];
        hex[i * 2 + 1] = kHexDigits[digest[i] & 0x0F];
    }
    hex[64] = '\0';
}

// Computes SHA-256 over the file at |path|. Returns false on I/O failure.
bool Sha256File(const char* path, char hex[65], uint64_t* sizeOut) {
    const int fd = open(path, O_RDONLY);
    if (fd < 0) return false;

    uint32_t state[8];
    for (int i = 0; i < 8; ++i) state[i] = kSha256InitialState[i];

    uint8_t buffer[4096];
    uint8_t block[64];
    size_t blockLen = 0;
    uint64_t total = 0;
    bool ok = true;

    for (;;) {
        const long n = read(fd, buffer, sizeof(buffer));
        if (n < 0) {
            ok = false;
            break;
        }
        if (n == 0) break;

        total += static_cast<uint64_t>(n);
        size_t offset = 0;
        const size_t len = static_cast<size_t>(n);

        if (blockLen > 0) {
            size_t take = 64 - blockLen;
            if (take > len) take = len;
            for (size_t i = 0; i < take; ++i) block[blockLen + i] = buffer[i];
            blockLen += take;
            offset += take;
            if (blockLen == 64) {
                Sha256Transform(state, block);
                blockLen = 0;
            }
        }
        while (offset + 64 <= len) {
            Sha256Transform(state, buffer + offset);
            offset += 64;
        }
        if (offset < len) {
            for (size_t i = 0; i < len - offset; ++i) block[blockLen + i] = buffer[offset + i];
            blockLen += len - offset;
        }
    }
    close(fd);
    if (!ok) return false;

    // Padding: append 0x80, zeros, then the 64-bit big-endian message length in bits.
    const uint64_t bitLen = total * 8;
    block[blockLen++] = 0x80;
    if (blockLen > 56) {
        while (blockLen < 64) block[blockLen++] = 0;
        Sha256Transform(state, block);
        blockLen = 0;
    }
    while (blockLen < 56) block[blockLen++] = 0;
    for (int i = 0; i < 8; ++i) {
        block[56 + i] = static_cast<uint8_t>((bitLen >> (56 - i * 8)) & 0xFF);
    }
    Sha256Transform(state, block);

    uint8_t digest[32];
    for (int i = 0; i < 8; ++i) {
        digest[i * 4] = static_cast<uint8_t>((state[i] >> 24) & 0xFF);
        digest[i * 4 + 1] = static_cast<uint8_t>((state[i] >> 16) & 0xFF);
        digest[i * 4 + 2] = static_cast<uint8_t>((state[i] >> 8) & 0xFF);
        digest[i * 4 + 3] = static_cast<uint8_t>(state[i] & 0xFF);
    }
    ToHex(digest, hex);
    if (sizeOut != nullptr) *sizeOut = total;
    return true;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_lab_permsandbox_NativeLib_sha256OfFile(JNIEnv* env, jobject /* thiz */, jstring path) {
    if (path == nullptr) return env->NewStringUTF("");
    const char* cpath = env->GetStringUTFChars(path, nullptr);
    if (cpath == nullptr) return env->NewStringUTF("");

    char hex[65];
    uint64_t size = 0;
    const bool ok = Sha256File(cpath, hex, &size);
    env->ReleaseStringUTFChars(path, cpath);
    if (!ok) return env->NewStringUTF("");
    return env->NewStringUTF(hex);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_lab_permsandbox_NativeLib_fileSize(JNIEnv* env, jobject /* thiz */, jstring path) {
    if (path == nullptr) return -1;
    const char* cpath = env->GetStringUTFChars(path, nullptr);
    if (cpath == nullptr) return -1;

    const int fd = open(cpath, O_RDONLY);
    env->ReleaseStringUTFChars(path, cpath);
    if (fd < 0) return -1;

    uint8_t buffer[4096];
    uint64_t total = 0;
    for (;;) {
        const long n = read(fd, buffer, sizeof(buffer));
        if (n < 0) {
            close(fd);
            return -1;
        }
        if (n == 0) break;
        total += static_cast<uint64_t>(n);
    }
    close(fd);
    return static_cast<jlong>(total);
}

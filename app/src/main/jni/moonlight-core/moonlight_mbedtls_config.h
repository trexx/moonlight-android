/*
 * Minimal TF-PSA-Crypto (Mbed TLS 4.1) configuration for Moonlight.
 *
 * moonlight-common-c only uses it for the streams' symmetric crypto (see
 * PlatformCrypto.c): AES-CBC, AES-GCM, and random data, all through the PSA
 * API. No TLS, X.509, or public-key code is required - HTTPS
 * to the host is handled on the Java side by OkHttp and BouncyCastle.
 *
 * Everything not listed here stays disabled, which is what keeps this build
 * substantially smaller than the OpenSSL static libraries it replaces.
 */

#ifndef MOONLIGHT_MBEDTLS_CONFIG_H
#define MOONLIGHT_MBEDTLS_CONFIG_H

/*
 * tf-psa-crypto-generated/ is copied from a release and has to match the submodule. A
 * mismatch could compile and misbehave, so a submodule bump on its own stops here.
 */
#if TF_PSA_CRYPTO_VERSION_NUMBER != 0x01010200
#error "Refresh tf-psa-crypto-generated/ from this release, then update this check. See Build.txt."
#endif

/*
 * Ciphers used by PltEncryptMessage()/PltDecryptMessage(). Dropping one does not fail
 * to build - the algorithm just stops being supported at runtime.
 *
 * PSA_WANT_ALG_CBC_NO_PADDING is left out on purpose. PltEncryptMessage() still has a
 * branch for it, but only input to hosts older than 7.1.431 used that, and common-c
 * dropped those hosts in cd0f2f6.
 */
#define PSA_WANT_KEY_TYPE_AES 1
#define PSA_WANT_ALG_GCM 1

/*
 * Required for AES-CBC, which carries the audio stream. The GameStream protocol
 * pads CBC with PKCS7, so PltDecryptMessage() asks for PSA_ALG_CBC_PKCS7; without
 * this define that algorithm is not compiled in and every audio packet fails to
 * decrypt, giving perfect video and total silence. Video, control and RTSP are all
 * AES-GCM and would keep working, which is what made this hard to spot the first
 * time it happened (see HARDWARE_TESTING.md section 5).
 */
#define PSA_WANT_ALG_CBC_PKCS7 1

/*
 * The PSA implementation itself. Without this the headers still resolve, so the build
 * compiles and then fails at link with a dozen undefined psa_* symbols.
 */
#define MBEDTLS_PSA_CRYPTO_C

/*
 * Without this, every PSA entry point defensively copies its caller's buffers: it
 * mbedtls_calloc()s a zeroed block, memcpy()s the argument in, runs, copies the result
 * back and frees. That is five heap allocations per video packet (set_nonce 1, aead_update
 * 2, aead_verify 2) and four per audio packet (set_iv 1, cipher_update 2, cipher_finish 1),
 * on the receive threads, plus a full payload copy in and out - which is more copying than
 * the USE_MBEDTLS_CRYPTO_EXT memmove that moving to PSA was supposed to remove. Measured on
 * the Shield, it is 1.6 us of the 2.1 us that PSA adds to a 1392-byte video packet, and
 * 0.9 us of the 1.7 us it adds to an audio packet.
 *
 * The copying exists to protect against a caller mutating a buffer mid-call across a trust
 * boundary - PSA-as-a-service, where arguments live in shared memory. Nothing here is such a
 * caller: every buffer PlatformCrypto.c passes is ordinary process-local heap or stack.
 *
 * The one constraint it imposes is that input and output buffers must not overlap. They do
 * not at any call site: VideoStream decrypts the receive buffer into a separate one,
 * AudioStream into a stack buffer, ControlStream encrypts a stack tempBuffer into the enet
 * packet, InputStream and RtspConnection likewise. Check this again before adding a call
 * site that decrypts in place.
 */
#define MBEDTLS_PSA_ASSUME_EXCLUSIVE_BUFFERS

/*
 * PSA keeps its key slots and init state in file-scope globals, and every guard
 * around them in psa_crypto.c and psa_crypto_slot_management.c is compiled out
 * unless MBEDTLS_THREADING_C is set. moonlight-common-c first touches crypto from
 * whichever stream thread gets there first - AudioStream, VideoStream, ControlStream,
 * InputStream and RtspConnection each create their own context and import their key
 * lazily on their own thread - so the psa_crypto_init() and psa_import_key() calls at
 * stream start genuinely can race. The legacy code this replaced had one unsynchronised
 * global, the CTR-DRBG, which upstream had marked "FIXME: This is not thread safe";
 * PSA has more of them, so the mutexes stop being optional.
 *
 * Costs two uncontended pthread mutex operations per packet on the audio and video
 * receive threads, because both re-enter setup for every packet and setup takes the
 * key slot lock. Neither thread is the decode or render path.
 */
#define MBEDTLS_THREADING_C
#define MBEDTLS_THREADING_PTHREAD

/*
 * Entropy source: the OS. The library asks the getrandom() system call, which draws on
 * the same pool as /dev/urandom, and reads MBEDTLS_PLATFORM_DEV_RANDOM only if the
 * kernel does not know that call. Both boxes' kernels do, so the path below is a
 * fallback - but its default is "/dev/random", and that one must never be reached.
 *
 * On the Shield's 4.9 kernel /dev/random is the *blocking* pool: a read waits until
 * the kernel's entropy estimate covers it. Mbed TLS 3.6 asked for 128 bytes (1024
 * bits) per poll, and the box idles at a few hundred bits, so the read blocked for
 * as long as it took the pool to refill.
 *
 * That is invisible until something seeds a DRBG on a latency-critical path, and PSA
 * does exactly that: psa_crypto_init() seeds the CTR-DRBG, PltEncryptMessage() calls
 * psa_crypto_init() lazily, and the first caller is sealRtspMessage() encrypting the
 * OPTIONS request that opens the RTSP handshake. The connection thread then sat in
 * read() and the client showed a spinner until the pool refilled. The pre-PSA code never
 * hit this: it seeded the CTR-DRBG only inside PltGenerateRandomData(), which the RTSP
 * path does not call. Captured stack in psa-freeze-investigation/.
 *
 * /dev/urandom is the correct source: on Android the CRNG is seeded during early boot,
 * long before an app runs, and it never blocks. It is not weaker - the blocking pool
 * buys nothing here.
 */
#define MBEDTLS_PSA_BUILTIN_GET_ENTROPY
#define MBEDTLS_PLATFORM_DEV_RANDOM "/dev/urandom"

/* Random data for PltGenerateRandomData(), via psa_generate_random() */
#define MBEDTLS_CTR_DRBG_C

/*
 * The entropy accumulator needs one hash. Naming SHA-256 rather than leaving the choice
 * to the library keeps it the only hash implementation in the build.
 */
#define PSA_WANT_ALG_SHA_256 1
#define MBEDTLS_PSA_CRYPTO_RNG_HASH PSA_ALG_SHA_256

/* Hardware AES, runtime-detected. Only the ARM extensions: the x86 AES-NI module compiled to an
 * empty object on every ABI this app builds. */
#define MBEDTLS_HAVE_ASM
#define MBEDTLS_AESCE_C     /* armv8-a crypto extensions */

#endif /* MOONLIGHT_MBEDTLS_CONFIG_H */

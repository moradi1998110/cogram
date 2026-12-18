"""Makes SQLCipher's OpenSSL provider build against BoringSSL, which the app links.

SQLCipher 4.22 computes its HMAC with OpenSSL 3's EVP_MAC, which BoringSSL does not have. Under BoringSSL the same HMAC
is computed with HMAC_CTX instead; nothing else changes. The text replaced must stand exactly once, so that a new
SQLCipher release that moved it fails here rather than build something else.

Usage: python3 boringssl.py sqlite3.c
"""
import sys

START = "static int sqlcipher_openssl_hmac(\n"
END = "  if(mac) EVP_MAC_free(mac);\n\n  return rc;\n}\n"

BORINGSSL = r'''#else /* OPENSSL_IS_BORINGSSL: no EVP_MAC, so the same HMAC through HMAC_CTX (Phogram) */
static int sqlcipher_openssl_hmac(
  void *ctx, int algorithm,
  const unsigned char *hmac_key, int key_sz,
  const unsigned char *in, int in_sz,
  const unsigned char *in2, int in2_sz,
  unsigned char *out
) {
  const EVP_MD *md;
  HMAC_CTX hctx;
  unsigned int outlen = 0;
  int rc = SQLITE_ERROR;

  if(in == NULL) return SQLITE_ERROR;
  switch(algorithm) {
    case SQLCIPHER_HMAC_SHA1: md = EVP_sha1(); break;
    case SQLCIPHER_HMAC_SHA256: md = EVP_sha256(); break;
    case SQLCIPHER_HMAC_SHA512: md = EVP_sha512(); break;
    default:
      sqlcipher_log(SQLCIPHER_LOG_ERROR, SQLCIPHER_LOG_PROVIDER, "sqlcipher_openssl_hmac: invalid algorithm %d", algorithm);
      return SQLITE_ERROR;
  }
  HMAC_CTX_init(&hctx);
  if(HMAC_Init_ex(&hctx, hmac_key, (size_t) key_sz, md, NULL)
      && HMAC_Update(&hctx, in, (size_t) in_sz)
      && (in2 == NULL || HMAC_Update(&hctx, in2, (size_t) in2_sz))
      && HMAC_Final(&hctx, out, &outlen)) {
    rc = SQLITE_OK;
  } else {
    sqlcipher_log(SQLCIPHER_LOG_ERROR, SQLCIPHER_LOG_PROVIDER, "sqlcipher_openssl_hmac: HMAC with algorithm %d failed", algorithm);
    sqlcipher_openssl_log_errors();
  }
  HMAC_CTX_cleanup(&hctx);
  return rc;
}
#endif
'''


def main(path):
    with open(path, encoding="utf-8", newline="") as source:
        text = source.read()
    if text.count(START) != 1 or text.count(END) != 1:
        sys.exit("the HMAC function is not where it was: %d starts, %d ends" % (text.count(START), text.count(END)))
    start = text.index(START)
    end = text.index(END) + len(END)
    if start > end:
        sys.exit("the HMAC function's end comes before its start")
    text = text[:start] + "#ifndef OPENSSL_IS_BORINGSSL\n" + text[start:end] + BORINGSSL + text[end:]
    with open(path, "w", encoding="utf-8", newline="") as target:
        target.write(text)


if __name__ == "__main__":
    main(sys.argv[1])

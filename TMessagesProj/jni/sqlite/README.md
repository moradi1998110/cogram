# SQLCipher for Telegram's database

`sqlite3.c` and `sqlite3.h` are SQLCipher 4.22.0 (SQLite 3.55.0), commit
`9c847bda1c2a24f1fdec634399529253163766fc`, the same release as the `net.zetetic:sqlcipher-android` library the app's
own databases use. They replace the SQLite 3.39.3 Telegram shipped, so that `cache4.db` can be encrypted.

They are made by `.github/workflows/sqlcipher-source.yml` (tag `sqlcipher-src*`), which also applies
`Tools/sqlcipher/boringssl.py`: SQLCipher computes its HMAC with OpenSSL 3's `EVP_MAC`, which BoringSSL, linked here,
does not have; under BoringSSL the same HMAC is computed with `HMAC_CTX`. `SHA256SUMS` is that run's output. To update,
change the tag and commit in the workflow, run it, and replace these files with its artifact.

SQLCipher is under the BSD-style licence in `LICENSE-sqlcipher.md`; SQLite is in the public domain.
